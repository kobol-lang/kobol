import * as path from 'path';
import * as fs from 'fs';
import * as os from 'os';
import * as https from 'https';
import * as vscode from 'vscode';
import {
    LanguageClient,
    LanguageClientOptions,
    ServerOptions,
    TransportKind,
} from 'vscode-languageclient/node';
import { KOBOL_VERSION } from './version';   // single-sourced from gradle.properties


const GITHUB_RELEASE_BASE =
    `https://github.com/kobol-lang/kobol/releases/download/v${KOBOL_VERSION}`;
const COMPACT_GITHUB_RELEASE_BASE =
    'https://github.com/kobol-lang/kobol-compact/releases/download';

type KobolTarget = '21' | '8' | '17';

let client: LanguageClient | undefined;
let statusBarItem: vscode.StatusBarItem | undefined;

export async function activate(context: vscode.ExtensionContext) {
    // Status bar — shows error count for the active .kbl file
    statusBarItem = vscode.window.createStatusBarItem(vscode.StatusBarAlignment.Left, 10);
    statusBarItem.command = 'workbench.action.problems.focus';
    statusBarItem.text = '$(check) Kobol';
    statusBarItem.tooltip = 'Kobol — click to open Problems panel';
    statusBarItem.show();
    context.subscriptions.push(statusBarItem);

    // Update status bar whenever diagnostics change
    context.subscriptions.push(
        vscode.languages.onDidChangeDiagnostics(() => updateStatusBar()),
        vscode.window.onDidChangeActiveTextEditor(() => updateStatusBar()),
    );

    // Register all commands
    registerCommands(context);

    // Start the language server
    const target = getKobolTarget();
    const nativeBin = target === '21' ? await resolveNativeBinary(context) : undefined;
    if (nativeBin) {
        startLspWithNative(context, nativeBin);
        return;
    }

    const jarPath = await resolveKobolcJar(context, target);
    if (!jarPath) {
        vscode.window.showWarningMessage(
            `Kobol ${target}: compiler not found. ` +
            'Build the matching compiler or set kobol.kobolcJar in settings.',
        );
        return;
    }

    const config = vscode.workspace.getConfiguration('kobol');
    const java   = config.get<string>('javaExecutable') || 'java';

    const serverOptions: ServerOptions = {
        command: java,
        args: ['-jar', jarPath, '--lsp'],
        transport: TransportKind.stdio,
    };
    startLspClient(context, serverOptions);
}

export function deactivate(): Thenable<void> | undefined {
    return client?.stop();
}

// ─────────────────────────────────────────────────────────────────────────────
//  Status bar
// ─────────────────────────────────────────────────────────────────────────────

function updateStatusBar() {
    const editor = vscode.window.activeTextEditor;
    if (!editor || editor.document.languageId !== 'kobol') {
        statusBarItem?.hide();
        return;
    }
    statusBarItem?.show();
    const diags = vscode.languages.getDiagnostics(editor.document.uri);
    const errors   = diags.filter(d => d.severity === vscode.DiagnosticSeverity.Error).length;
    const warnings = diags.filter(d => d.severity === vscode.DiagnosticSeverity.Warning).length;

    if (errors > 0) {
        statusBarItem!.text = `$(error) Kobol ${errors} error${errors > 1 ? 's' : ''}`;
        statusBarItem!.backgroundColor = new vscode.ThemeColor('statusBarItem.errorBackground');
    } else if (warnings > 0) {
        statusBarItem!.text = `$(warning) Kobol ${warnings} warning${warnings > 1 ? 's' : ''}`;
        statusBarItem!.backgroundColor = new vscode.ThemeColor('statusBarItem.warningBackground');
    } else {
        statusBarItem!.text = '$(check) Kobol';
        statusBarItem!.backgroundColor = undefined;
    }
}

// ─────────────────────────────────────────────────────────────────────────────
//  Command registration
// ─────────────────────────────────────────────────────────────────────────────

function registerCommands(context: vscode.ExtensionContext) {
    context.subscriptions.push(
        vscode.commands.registerCommand('kobol.restartServer', async () => {
            await client?.stop();
            await client?.start();
            vscode.window.showInformationMessage('Kobol: language server restarted');
        }),

        vscode.commands.registerCommand('kobol.showVersion', () => {
            vscode.window.showInformationMessage(`Kobol Language Support v${KOBOL_VERSION}`);
        }),

        vscode.commands.registerCommand('kobol.build', () => runTask('build')),
        vscode.commands.registerCommand('kobol.run',   () => runTask('run')),
        vscode.commands.registerCommand('kobol.test',  () => runTask('test')),
        vscode.commands.registerCommand('kobol.check', () => runTask('check')),
        vscode.commands.registerCommand('kobol.clean', () => runTask('clean')),

        // File-level commands backed directly by the kobolc CLI
        vscode.commands.registerCommand('kobol.runFile',      () => runKobolcOnActiveFile(context, 'run')),
        vscode.commands.registerCommand('kobol.transpileJava', () => runKobolcOnActiveFile(context, 'transpile')),
        vscode.commands.registerCommand('kobol.checkFile',    () => runKobolcOnActiveFile(context, 'check')),
        vscode.commands.registerCommand('kobol.newFile',      () => createNewKobolFile()),
    );
}

// ─────────────────────────────────────────────────────────────────────────────
//  File-level kobolc commands (run / transpile / check the active .kbl file)
// ─────────────────────────────────────────────────────────────────────────────

type FileAction = 'run' | 'transpile' | 'check';

async function runKobolcOnActiveFile(context: vscode.ExtensionContext, action: FileAction) {
    const editor = vscode.window.activeTextEditor;
    if (!editor || editor.document.languageId !== 'kobol') {
        vscode.window.showErrorMessage('Kobol: open a .kbl file first');
        return;
    }
    if (editor.document.isDirty) { await editor.document.save(); }

    const filePath = editor.document.uri.fsPath;
    const invocation = await resolveKobolcInvocation(context);
    if (!invocation) {
        vscode.window.showWarningMessage(
            'Kobol: no kobolc binary or jar found. Build the compiler with ' +
            '`./gradlew :compiler:jar`, or set kobol.nativeBinaryPath / kobol.kobolcJar.',
        );
        return;
    }

    // Map the UI action onto the verified kobolc CLI surface.
    const fileArgs: Record<FileAction, string[]> = {
        run:       ['run', filePath],
        transpile: [filePath, '--java-source', '-o', path.join(path.dirname(filePath), 'out')],
        check:     ['--check', filePath],
    };
    const label: Record<FileAction, string> = {
        run: 'run', transpile: 'transpile to Java', check: 'check',
    };

    const folder = vscode.workspace.getWorkspaceFolder(editor.document.uri);
    const scope  = folder ?? vscode.TaskScope.Workspace;
    const task = new vscode.Task(
        { type: 'kobol', task: action },
        scope,
        `Kobol: ${label[action]} ${path.basename(filePath)}`,
        'kobol',
        new vscode.ShellExecution(invocation.cmd, [...invocation.baseArgs, ...fileArgs[action]], {
            cwd: folder?.uri.fsPath ?? path.dirname(filePath),
        }),
        ['$kobolc'],
    );
    task.presentationOptions = {
        reveal: vscode.TaskRevealKind.Always,
        panel:  vscode.TaskPanelKind.Shared,
        clear:  true,
    };
    vscode.tasks.executeTask(task);
}

/**
 * Resolve how to invoke the target compiler. Prefers a native binary, then a
 * local or cached fat jar.
 */
async function resolveKobolcInvocation(
    context: vscode.ExtensionContext,
): Promise<{ cmd: string; baseArgs: string[] } | undefined> {
    const config = vscode.workspace.getConfiguration('kobol');
    const target = getKobolTarget();

    if (target === '21') {
        const exeSuffix = process.platform === 'win32' ? '.exe' : '';
        const nativeCandidates = [
            config.get<string>('nativeBinaryPath') || '',
            path.join(context.extensionPath, 'bin', `kobol${exeSuffix}`),
            path.join(context.globalStorageUri.fsPath, 'bin', `kobol${exeSuffix}`),
        ];
        for (const bin of nativeCandidates) {
            if (bin && fs.existsSync(bin)) return { cmd: bin, baseArgs: [] };
        }
    }

    const jar = await resolveKobolcJar(context, target);
    if (jar) {
        const java = config.get<string>('javaExecutable') || 'java';
        return { cmd: java, baseArgs: ['-jar', jar] };
    }
    return undefined;
}

/** Scaffold a fresh untitled .kbl document with a minimal program skeleton. */
async function createNewKobolFile() {
    const skeleton =
        'PROGRAM NewProgram VERSION "1.0"\n\n' +
        'DATA:\n  -- add data items here\n\n' +
        'PROCEDURE Main:\n  DISPLAY "Hello from Kobol"\n  STOP RUN\n' +
        'END-PROCEDURE\n';
    const doc = await vscode.workspace.openTextDocument({ language: 'kobol', content: skeleton });
    await vscode.window.showTextDocument(doc);
}

// ─────────────────────────────────────────────────────────────────────────────
//  Build/Run/Test/Check/Clean tasks
// ─────────────────────────────────────────────────────────────────────────────

function runTask(taskName: string) {
    const folder = vscode.workspace.workspaceFolders?.[0];
    if (!folder) {
        vscode.window.showErrorMessage('Kobol: no workspace folder open');
        return;
    }

    const config = vscode.workspace.getConfiguration('kobol');
    const buildTool = config.get<string>('buildTool') || 'auto';
    const { cmd, args } = resolveCommand(folder.uri.fsPath, taskName, buildTool, getKobolTarget());

    const task = new vscode.Task(
        { type: 'kobol', task: taskName },
        folder,
        `Kobol: ${taskName}`,
        'kobol',
        new vscode.ShellExecution(cmd, args, { cwd: folder.uri.fsPath }),
        ['$kobolc'],
    );
    task.group = taskName === 'build' ? vscode.TaskGroup.Build : undefined;
    task.presentationOptions = {
        reveal: vscode.TaskRevealKind.Always,
        panel:  vscode.TaskPanelKind.Shared,
        clear:  true,
    };

    vscode.tasks.executeTask(task);
}

function resolveCommand(
    cwd: string,
    taskName: string,
    buildTool: string,
    target: KobolTarget,
): { cmd: string; args: string[] } {
    const useGradle = buildTool === 'gradle' ||
        (buildTool === 'auto' && (
            fs.existsSync(path.join(cwd, 'build.gradle.kts')) ||
            fs.existsSync(path.join(cwd, 'build.gradle'))
        ));

    if (useGradle) {
        const wrapper = process.platform === 'win32' ? 'gradlew.bat' : './gradlew';
        const gradleTask = target === '21' ? {
            build: [':compiler:jar'],
            run:   ['run'],
            test:  ['test'],
            check: [':compiler:compileKotlin'],
            clean: ['clean'],
        }[taskName] ?? [taskName] : {
            build: [`:targets:j${target}:facade-${target}:jar`],
            run:   [`:targets:j${target}:facade-${target}:run`],
            test:  ['test'],
            check: [`:targets:j${target}:compiler-${target}:compileKotlin`],
            clean: ['clean'],
        }[taskName] ?? [taskName];
        return { cmd: wrapper, args: [...gradleTask, '--no-daemon'] };
    }

    return { cmd: target === '21' ? 'kobol' : `kobol-${target}`, args: [taskName] };
}

// ─────────────────────────────────────────────────────────────────────────────
//  LSP startup helpers
// ─────────────────────────────────────────────────────────────────────────────

function startLspWithNative(context: vscode.ExtensionContext, binaryPath: string) {
    const serverOptions: ServerOptions = {
        command: binaryPath,
        args: ['--lsp'],
        transport: TransportKind.stdio,
    };
    startLspClient(context, serverOptions);
}

function startLspClient(context: vscode.ExtensionContext, serverOptions: ServerOptions) {
    const config = vscode.workspace.getConfiguration('kobol');
    const clientOptions: LanguageClientOptions = {
        documentSelector: [{ scheme: 'file', language: 'kobol' }],
        synchronize: {
            fileEvents: vscode.workspace.createFileSystemWatcher('**/*.kbl'),
        },
        traceOutputChannel: config.get('trace.server') !== 'off'
            ? vscode.window.createOutputChannel('Kobol LSP Trace')
            : undefined,
    };

    client = new LanguageClient(
        'kobol',
        'Kobol Language Server',
        serverOptions,
        clientOptions,
    );
    client.start();
    context.subscriptions.push(client);
}

// ─────────────────────────────────────────────────────────────────────────────
//  Native binary resolution + auto-download
// ─────────────────────────────────────────────────────────────────────────────

async function resolveNativeBinary(
    context: vscode.ExtensionContext,
): Promise<string | undefined> {
    if (vscode.workspace.getConfiguration('kobol').get<string>('lspMode') === 'jar') {
        return undefined;
    }
    const setting = vscode.workspace.getConfiguration('kobol').get<string>('nativeBinaryPath');
    if (setting && fs.existsSync(setting)) return setting;

    const exeSuffix = process.platform === 'win32' ? '.exe' : '';
    const binName   = `kobol${exeSuffix}`;

    const bundled = path.join(context.extensionPath, 'bin', binName);
    if (fs.existsSync(bundled)) return bundled;

    const cacheDir  = path.join(context.globalStorageUri.fsPath, 'bin');
    const cachedBin = path.join(cacheDir, binName);
    if (fs.existsSync(cachedBin)) return cachedBin;

    const assetName = platformAssetName();
    if (!assetName) return undefined;

    const downloaded = await vscode.window.withProgress(
        {
            location: vscode.ProgressLocation.Notification,
            title: `Kobol: downloading native binary for ${process.platform}/${process.arch}…`,
            cancellable: false,
        },
        async () => {
            try {
                const archiveSuffix = process.platform === 'win32' ? '.zip' : '.tar.gz';
                const url = `${GITHUB_RELEASE_BASE}/${assetName}${archiveSuffix}`;
                const archivePath = path.join(cacheDir, `${assetName}${archiveSuffix}`);
                fs.mkdirSync(cacheDir, { recursive: true });
                await downloadFile(url, archivePath);
                await extractBinary(archivePath, cacheDir, binName);
                if (process.platform !== 'win32') fs.chmodSync(cachedBin, 0o755);
                return cachedBin;
            } catch (err) {
                vscode.window.showWarningMessage(
                    `Kobol: failed to download native binary: ${err}. Falling back to JVM mode.`,
                );
                return undefined;
            }
        },
    );
    return downloaded as string | undefined;
}

function platformAssetName(): string | undefined {
    const p = process.platform, a = process.arch;
    if (p === 'darwin' && a === 'arm64') return 'kobol-macos-arm64';
    if (p === 'darwin' && a === 'x64')   return 'kobol-macos-x86_64';
    if (p === 'linux'  && a === 'x64')   return 'kobol-linux-x86_64';
    if (p === 'linux'  && a === 'arm64') return 'kobol-linux-aarch64';
    if (p === 'win32'  && a === 'x64')   return 'kobol-windows-x86_64';
    return undefined;
}

function downloadFile(url: string, dest: string): Promise<void> {
    return new Promise((resolve, reject) => {
        const file = fs.createWriteStream(dest);
        const request = (targetUrl: string) =>
            https.get(targetUrl, (res) => {
                if (res.statusCode === 301 || res.statusCode === 302) {
                    request(res.headers.location!); return;
                }
                if (res.statusCode !== 200) {
                    reject(new Error(`HTTP ${res.statusCode} for ${targetUrl}`)); return;
                }
                res.pipe(file);
                file.on('finish', () => file.close(() => resolve()));
            });
        request(url);
        file.on('error', (err) => { fs.unlink(dest, () => reject(err)); });
    });
}

async function extractBinary(archivePath: string, destDir: string, binName: string): Promise<void> {
    const { execFile } = await import('child_process');
    const { promisify } = await import('util');
    const execAsync = promisify(execFile);

    if (archivePath.endsWith('.tar.gz')) {
        await execAsync('tar', ['-xzf', archivePath, '-C', destDir, binName]);
    } else if (archivePath.endsWith('.zip')) {
        await execAsync('powershell', [
            '-NoProfile', '-Command',
            `Expand-Archive -Force -Path "${archivePath}" -DestinationPath "${destDir}"`,
        ]);
    } else {
        throw new Error(`Unknown archive format: ${archivePath}`);
    }
}

// ─────────────────────────────────────────────────────────────────────────────
//  Fat-jar fallback
// ─────────────────────────────────────────────────────────────────────────────

async function resolveKobolcJar(
    context: vscode.ExtensionContext,
    target: KobolTarget,
): Promise<string | undefined> {
    const setting = vscode.workspace.getConfiguration('kobol').get<string>('kobolcJar');
    if (setting && fs.existsSync(setting)) return setting;

    const jarName = target === '21' ? 'kobolc.jar' : `kobolc-${target}.jar`;
    const bundled = path.join(context.extensionPath, jarName);
    if (fs.existsSync(bundled)) return bundled;

    for (const folder of vscode.workspace.workspaceFolders ?? []) {
        const candidates = target === '21'
            ? [path.join(folder.uri.fsPath, 'compiler', 'build', 'libs', jarName)]
            : [
                path.join(
                    folder.uri.fsPath,
                    'targets',
                    `j${target}`,
                    'facade',
                    'build',
                    'libs',
                    jarName,
                ),
                path.join(folder.uri.fsPath, 'lib', jarName),
            ];
        for (const candidate of candidates) {
            if (fs.existsSync(candidate)) return candidate;
        }
    }

    if (target !== '21') {
        return downloadCompactJar(context, target);
    }
    return undefined;
}

function getKobolTarget(): KobolTarget {
    const configured = vscode.workspace
        .getConfiguration('kobol')
        .get<string>('runtimeTarget', '21');
    return configured === '8' || configured === '17' ? configured : '21';
}

async function downloadCompactJar(
    context: vscode.ExtensionContext,
    target: Exclude<KobolTarget, '21'>,
): Promise<string | undefined> {
    const config = vscode.workspace.getConfiguration('kobol');
    const version = config.get<string>('compactVersion')?.trim() || KOBOL_VERSION;
    const releaseBase = `${COMPACT_GITHUB_RELEASE_BASE}/v${version}`;
    const archiveName = `kobol-${target}-${version}.zip`;
    const cacheDir = path.join(
        context.globalStorageUri.fsPath,
        'compact',
        version,
        target,
    );
    const cachedJar = path.join(cacheDir, `kobolc-${target}.jar`);
    if (fs.existsSync(cachedJar)) return cachedJar;

    const archivePath = path.join(cacheDir, archiveName);
    fs.mkdirSync(cacheDir, { recursive: true });
    return vscode.window.withProgress(
        {
            location: vscode.ProgressLocation.Notification,
            title: `Kobol ${target}: downloading compiler ${version}…`,
            cancellable: false,
        },
        async () => {
            try {
                await downloadFile(`${releaseBase}/${archiveName}`, archivePath);
                await extractCompactJar(archivePath, cachedJar, target);
                return cachedJar;
            } catch (err) {
                fs.unlink(archivePath, () => undefined);
                vscode.window.showWarningMessage(
                    `Kobol ${target}: failed to download compiler ${version}: ${err}. ` +
                    'Install kobol-8 or kobol-17, or set kobol.kobolcJar.',
                );
                return undefined;
            }
        },
    );
}

async function extractCompactJar(
    archivePath: string,
    jarPath: string,
    target: Exclude<KobolTarget, '21'>,
): Promise<void> {
    const { execFile } = await import('child_process');
    const { promisify } = await import('util');
    const execAsync = promisify(execFile);
    const extractDir = path.join(path.dirname(jarPath), 'extract');
    fs.mkdirSync(extractDir, { recursive: true });

    if (process.platform === 'win32') {
        await execAsync('powershell', [
            '-NoProfile',
            '-Command',
            `Expand-Archive -Force -Path "${archivePath}" -DestinationPath "${extractDir}"`,
        ]);
    } else {
        await execAsync('unzip', ['-q', '-o', archivePath, '-d', extractDir]);
    }

    const extractedJar = path.join(extractDir, 'lib', `kobolc-${target}.jar`);
    if (!fs.existsSync(extractedJar)) {
        throw new Error(`missing lib/kobolc-${target}.jar in ${archivePath}`);
    }
    fs.copyFileSync(extractedJar, jarPath);
    fs.rmSync(extractDir, { recursive: true, force: true });
}
