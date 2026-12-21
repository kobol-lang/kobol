# Maven Central Publishing

Public Maven group IDs use the verified namespace for
[`kobol-lang.org`](https://kobol-lang.org/):

```text
org.kobol-lang
org.kobol-lang.compact
org.kobol-lang.flow
org.kobol-lang.data
org.kobol-lang.observe
org.kobol-lang.rules
org.kobol-lang.api
org.kobol-lang.resilience
```

JVM packages use `org.kobol_lang` because a Java package cannot contain a
hyphen. The package and group intentionally differ only at the domain label.

`kobolVersion` in each standalone repository's `gradle.properties` is its
single version source. The release tag must match it exactly. Snapshot tags
publish to Central Snapshots; stable tags publish to Central releases.

The VS Code extension is published independently from
`kobol-vscode-extension`. Its `kobol.coreVersion` and `kobol.compactVersion`
settings select compatible compiler releases without coupling extension
versioning to `kobolVersion`.

## Prerequisites

1. Register `org.kobol-lang` in the Central Portal.
2. Prove ownership of `kobol-lang.org` with the Portal DNS TXT verification.
3. Create a Central Portal user token.
4. Create or import a GPG signing key and publish its public key.

## GitHub Actions secrets

Create a GitHub Actions environment named `maven-central`. Add these environment
secrets:

| Secret | Value |
|---|---|
| `CENTRAL_USERNAME` | Central Portal token username |
| `CENTRAL_PASSWORD` | Central Portal token password |
| `GPG_PRIVATE_KEY` | Full ASCII-armored private signing key |
| `GPG_PASSPHRASE` | Signing key passphrase, if any |

Do not place these values in source control, Gradle properties, workflow YAML,
or local log files.

## Release

Push a tag whose version exactly matches `kobolVersion` in `gradle.properties`,
for example `v0.1.6-SNAPSHOT` during snapshot development or `v0.1.6` for a
stable release. The workflow rejects a mismatched tag.

`publish-central.yml` then:

1. selects the tag version;
2. runs the repository tests and bytecode gates;
3. generates source and Javadoc artifacts;
4. signs every published artifact;
5. uploads `-SNAPSHOT` versions to the Central snapshot repository;
6. uploads stable versions through the Central Portal release path.

Every publishing workflow also supports manual `workflow_dispatch` with
`dry_run=true`. Set `test_version` to an isolated value ending in `-SNAPSHOT`,
for example `0.1.6-publish-test-SNAPSHOT`. That path builds, signs, and writes
the aggregation to Maven Local without contacting Maven Central. Use the
smallest repository first, `kobol-resilience`, before publishing any real
snapshot.

Maven Central does not accept `-SNAPSHOT` as a stable release. A
`v0.1.6-SNAPSHOT` tag publishes a snapshot only.

The Gradle Plugin Portal is the publication target for the Gradle plugin.
Gradle Plugin Portal publication is outside the `0.1.6` release scope.
The Java 21 plugin remains in `kobol`; Compact plugins remain in `kobol-compact`.
It is not included in the Kobol Maven Central aggregation.

## Kobol versus Kobol Compact

Maven Central publishes the embeddable Java 21 Kobol artifacts:

```text
org.kobol-lang:compiler
org.kobol-lang:runtime
org.kobol-lang:stdlib
```

These Maven artifacts support tool integrations and Java/Kotlin embedding. Most
language users install the CLI instead through GitHub releases, Homebrew,
Chocolatey, winget, or the local installer.

The shared `kobol-lang.kobol-language-support` extension targets all three
compiler lines. It publishes from the independent extension repository after
the matching Kobol and Kobol Compact release assets exist.

Kobol Compact publishes target-specific embeddable artifacts under
`org.kobol-lang.compact`:

```text
org.kobol-lang.compact:runtime-8
org.kobol-lang.compact:stdlib-8
org.kobol-lang.compact:compiler-8
org.kobol-lang.compact:kobolc-8

org.kobol-lang.compact:runtime-17
org.kobol-lang.compact:stdlib-17
org.kobol-lang.compact:compiler-17
org.kobol-lang.compact:kobolc-17
```

Its Java 8 and Java 17 CLI archives also publish through the `kobol-compact`
GitHub release workflow. Gradle plugin marker artifacts remain separate and do
not enter the Compact Central aggregation.

API and resilience artifacts publish from their own repositories:

```text
kobol-api
  org.kobol-lang.api:kobol-api-security
  org.kobol-lang.api:kobol-api-openapi

kobol-resilience
  org.kobol-lang.resilience:kobol-resilience-core
  org.kobol-lang.resilience:kobol-resilience4j
```

## Local bundle proof

```powershell
.\gradlew.bat nmcpPublishAggregationToMavenLocal `
  -P "kobolVersion=0.2.0-check" `
  --no-daemon
```

This proves POM metadata and bundle contents without contacting Maven Central.
