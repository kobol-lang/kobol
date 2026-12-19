package org.kobol_lang.project

import java.io.File
import java.io.InputStream
import java.net.HttpURLConnection
import java.net.URI
import java.security.MessageDigest
import java.util.ArrayDeque
import java.util.jar.JarFile
import javax.xml.XMLConstants
import javax.xml.parsers.DocumentBuilderFactory
import org.w3c.dom.Element
import org.w3c.dom.Node

internal class DependencyResolver(
    private val descriptor: ProjectDescriptor,
    private val projectDir: File = File("."),
    private val cacheDir: File = File(System.getProperty("user.home"), ".kobol/repository"),
) {
    data class Artifact(
        val group: String,
        val name: String,
        val version: String,
        val file: File,
        val sha256: String,
    ) {
        val coordinate: String get() = "$group:$name"
    }

    private data class Request(
        val group: String,
        val name: String,
        val version: String,
        val depth: Int,
    ) {
        val coordinate: String get() = "$group:$name"
    }

    private data class Model(
        val dependencies: List<Request>,
        val managed: Map<String, String>,
        val packaging: String,
        val fileName: String?,
        val fileSha256: String?,
        val targetJvm: Int?,
        val module: Boolean,
    )

    private val repositories = (descriptor.repositories.values + "https://repo1.maven.org/maven2")
        .map { it.trimEnd('/') }
        .distinct()
    private val selected = LinkedHashMap<String, Request>()
    private val queue = ArrayDeque<Request>()
    private val managedVersions = LinkedHashMap<String, String>()
    private val targetMajor = javaMajor(descriptor.javaTarget)

    fun resolve(): List<Artifact> {
        if (descriptor.dependencies.isEmpty()) return emptyList()

        for ((coordinate, version) in descriptor.dependencies) {
            val request = parseCoordinate(coordinate, version, 0)
            selected[request.coordinate] = request
            queue.addLast(request)
        }

        val artifacts = mutableListOf<Artifact>()
        val metadataCache = mutableMapOf<Request, Model>()
        while (queue.isNotEmpty()) {
            val request = queue.removeFirst()
            val model = metadataCache.getOrPut(request) { loadModel(request) }

            for ((coordinate, version) in model.managed) {
                managedVersions.putIfAbsent(coordinate, version)
            }
            for (dependency in model.dependencies) {
                val resolvedVersion = dependency.version.ifBlank {
                    managedVersions[dependency.coordinate]
                        ?: throw DependencyResolutionException(
                            "No version for transitive dependency ${dependency.coordinate} required by " +
                                "${request.coordinate}:${request.version}"
                        )
                }
                val resolved = dependency.copy(version = resolvedVersion)
                val previous = selected[resolved.coordinate]
                if (previous != null) continue
                selected[resolved.coordinate] = resolved
                queue.addLast(resolved)
            }

            if (model.packaging == "pom") continue
            val artifact = resolveArtifact(request, model)
            verifyBytecodeCompatibility(artifact.file, targetMajor, request, model.targetJvm)
            artifacts += artifact
        }

        artifacts.sortBy { it.coordinate }
        copyToProject(artifacts)
        return artifacts
    }

    private fun loadModel(request: Request): Model =
        findMetadata(request, ".module", ::parseModule)
            ?: findMetadata(request, ".pom", ::parsePom)
            ?: throw DependencyResolutionException(
                "Cannot resolve ${request.coordinate}:${request.version}; no module or POM found in " +
                    repositories.joinToString()
            )

    private fun <T> findMetadata(request: Request, extension: String, parser: (ByteArray) -> T): T? {
        val relative = request.relativePath()
        val localMetadata = File(
            System.getProperty("user.home"),
            ".m2/repository/$relative/${request.version}/${request.name}-${request.version}$extension"
        )
        if (localMetadata.isFile) return parser(localMetadata.readBytes())
        for (repository in repositories) {
            val url = "$repository/$relative/${request.version}/${request.name}-${request.version}$extension"
            val bytes = downloadOptional(url) ?: continue
            return parser(bytes)
        }
        return null
    }

    private fun parseModule(bytes: ByteArray): Model {
        val root = JsonParser(bytes.toString(Charsets.UTF_8)).parse().asObject()
        val variants = root.value("variants").asArray()
        val runtime = variants
            .map { it.asObject() }
            .firstOrNull {
                val attributes = it.value("attributes").asObject()
                attributes.value("org.gradle.usage").asStringOrNull() == "java-runtime" &&
                    attributes.value("org.gradle.category").asStringOrNull() != "documentation"
            }
            ?: throw DependencyResolutionException("Gradle module metadata has no java-runtime variant")
        val attrs = runtime.value("attributes").asObject()
        val dependencies = runtime.value("dependencies").asArrayOrNull().orEmpty()
            .map { parseModuleDependency(it.asObject()) }
        val files = runtime.value("files").asArrayOrNull().orEmpty().map { it.asObject() }
        val file = files.firstOrNull()
        return Model(
            dependencies = dependencies,
            managed = emptyMap(),
            packaging = if (attrs.value("org.gradle.category").asStringOrNull() == "platform") "pom" else "jar",
            fileName = file?.value("url")?.asStringOrNull() ?: file?.value("name")?.asStringOrNull(),
            fileSha256 = file?.value("sha256")?.asStringOrNull(),
            targetJvm = attrs.value("org.gradle.jvm.version").asIntegerOrNull(),
            module = true,
        )
    }

    private fun parseModuleDependency(value: Map<String, JsonValue>): Request {
        val versionValue = value.value("version").asObjectOrNull()
        val version = normalizeVersion(
            versionValue?.value("strictly")?.asStringOrNull()
                ?: versionValue?.value("requires")?.asStringOrNull()
                ?: versionValue?.value("prefers")?.asStringOrNull()
                ?: "",
        )
        return Request(
            value.value("group").asString(),
            value.value("module").asString(),
            version,
            1,
        )
    }

    private fun parsePom(bytes: ByteArray): Model {
        val factory = DocumentBuilderFactory.newInstance()
        factory.isNamespaceAware = false
        factory.setFeature("http://apache.org/xml/features/disallow-doctype-decl", true)
        factory.setFeature("http://xml.org/sax/features/external-general-entities", false)
        factory.setFeature("http://xml.org/sax/features/external-parameter-entities", false)
        factory.setAttribute(XMLConstants.ACCESS_EXTERNAL_DTD, "")
        factory.setAttribute(XMLConstants.ACCESS_EXTERNAL_SCHEMA, "")
        val document = factory.newDocumentBuilder()
            .parse(bytes.inputStream())
        val project = document.documentElement
        val properties = linkedMapOf<String, String>()
        val childProperties = firstChild(project, "properties")
        if (childProperties != null) {
            childElements(childProperties).forEach { properties[it.localNameOrTag()] = it.textContent.trim() }
        }
        val group = childText(project, "groupId").orEmpty()
        val artifact = childText(project, "artifactId").orEmpty()
        val version = childText(project, "version").orEmpty()
        properties.putIfAbsent("project.groupId", group)
        properties.putIfAbsent("pom.groupId", group)
        properties.putIfAbsent("project.artifactId", artifact)
        properties.putIfAbsent("pom.artifactId", artifact)
        properties.putIfAbsent("project.version", version)
        properties.putIfAbsent("pom.version", version)

        val managed = linkedMapOf<String, String>()
        val dependencies = firstChild(project, "dependencies")
            ?.let { dependencyElements(it) }
            .orEmpty()
            .mapNotNull { parsePomDependency(it, properties, managed) }

        return Model(
            dependencies = dependencies,
            managed = managed,
            packaging = childText(project, "packaging") ?: "jar",
            fileName = null,
            fileSha256 = null,
            targetJvm = null,
            module = false,
        )
    }

    private fun parsePomDependency(
        dependency: Element,
        properties: Map<String, String>,
        managed: MutableMap<String, String>,
    ): Request? {
        val scope = interpolate(childText(dependency, "scope") ?: "compile", properties)
        val optional = interpolate(childText(dependency, "optional") ?: "false", properties)
            .equals("true", ignoreCase = true)
        if (optional || scope !in setOf("compile", "runtime")) return null
        val type = interpolate(childText(dependency, "type") ?: "jar", properties)
        if (type != "jar" && type != "bundle") return null
        val group = interpolate(childText(dependency, "groupId").orEmpty(), properties)
        val name = interpolate(childText(dependency, "artifactId").orEmpty(), properties)
        val version = interpolate(childText(dependency, "version").orEmpty(), properties)
        if (group.isBlank() || name.isBlank()) {
            throw DependencyResolutionException("Invalid dependency in Maven POM")
        }
        if (version.isNotBlank()) managed.putIfAbsent("$group:$name", normalizeVersion(version))
        if (version.contains("\${")) {
            throw DependencyResolutionException(
                "Unresolved property in version '$version' for $group:$name"
            )
        }
        return Request(group, name, normalizeVersion(version), 1)
    }

    private fun dependencyElements(parent: Element): List<Element> =
        childElements(parent).filter { it.localNameOrTag() == "dependency" }

    private fun resolveArtifact(request: Request, model: Model): Artifact {
        val fileName = model.fileName?.substringAfterLast('/')
            ?: "${request.name}-${request.version}.jar"
        val destination = File(cacheDir, "${request.relativePath()}/${request.version}/$fileName")
        if (!destination.isFile) {
            val localRepo = File(System.getProperty("user.home"), ".m2/repository")
            val local = File(localRepo, "${request.relativePath()}/${request.version}/$fileName")
            if (local.isFile) {
                destination.parentFile.mkdirs()
                local.copyTo(destination, overwrite = true)
            } else {
                var downloaded = false
                for (repository in repositories) {
                    val bytes = downloadOptional(
                        "$repository/${request.relativePath()}/${request.version}/$fileName"
                    ) ?: continue
                    destination.parentFile.mkdirs()
                    destination.writeBytes(bytes)
                    downloaded = true
                    break
                }
                if (!downloaded) {
                    throw DependencyResolutionException(
                        "Cannot download ${request.coordinate}:${request.version} ($fileName)"
                    )
                }
            }
        }
        val sha256 = sha256(destination)
        if (model.fileSha256 != null && !sha256.equals(model.fileSha256, ignoreCase = true)) {
            throw DependencyResolutionException(
                "Checksum mismatch for ${request.coordinate}:${request.version}"
            )
        }
        return Artifact(request.group, request.name, request.version, destination, sha256)
    }

    private fun copyToProject(artifacts: List<Artifact>) {
        val libDir = File(projectDir, "lib")
        libDir.mkdirs()
        val marker = File(libDir, ".kobol-dependencies")
        val previous = if (marker.isFile) marker.readLines().filter { it.isNotBlank() }.toSet()
            else emptySet()
        val current = artifacts.map { it.file.name }.toSet()
        for (fileName in previous - current) {
            val stale = File(libDir, fileName)
            if (stale.isFile && !stale.delete()) {
                throw DependencyResolutionException("Cannot remove stale managed jar ${stale.name}")
            }
        }
        for (artifact in artifacts) {
            val destination = File(libDir, artifact.file.name)
            if (destination.isFile && !sha256(destination).equals(artifact.sha256, ignoreCase = true)) {
                throw DependencyResolutionException(
                    "Conflicting jar ${destination.name} in lib/. Remove it before resolving dependencies."
                )
            }
            if (!destination.isFile) artifact.file.copyTo(destination)
            println(
                "kobol: resolved ${artifact.coordinate}:${artifact.version} → lib/${destination.name}"
            )
        }
        marker.writeText(current.sorted().joinToString("\n", postfix = if (current.isEmpty()) "" else "\n"))
    }

    private fun verifyBytecodeCompatibility(
        file: File,
        target: Int,
        request: Request,
        declaredJvm: Int?,
    ) {
        if (declaredJvm != null) {
            val requiredMajor = declaredJvm + 44
            if (requiredMajor > target) {
                throw DependencyResolutionException(
                    "${request.coordinate}:${request.version} needs Java $declaredJvm, " +
                        "but project java-target is ${descriptor.javaTarget}"
                )
            }
            return
        }
        var highest = 0
        JarFile(file).use { jar ->
            for (entry in jar.entries()) {
                if (entry.name.startsWith("META-INF/versions/")) continue
                if (entry.name == "module-info.class") continue
                if (!entry.name.endsWith(".class")) continue
                jar.getInputStream(entry).use { stream ->
                    val header = ByteArray(8)
                    if (stream.read(header) == 8) {
                        val major = (header[6].toInt() and 0xff shl 8) or
                            (header[7].toInt() and 0xff)
                        if (major > highest) highest = major
                    }
                }
            }
        }
        if (highest > target) {
            throw DependencyResolutionException(
                "${request.coordinate}:${request.version} needs Java ${highest - 44}, " +
                    "but project java-target is ${descriptor.javaTarget}"
            )
        }
    }

    private fun parseCoordinate(coordinate: String, version: String, depth: Int): Request {
        val parts = coordinate.split(':')
        if (parts.size != 2 || parts.any { it.isBlank() }) {
            throw DependencyResolutionException("Invalid dependency '$coordinate'; expected group:artifact")
        }
        return Request(parts[0], parts[1], normalizeVersion(version), depth)
    }

    private fun downloadOptional(url: String): ByteArray? = try {
        val connection = URI(url).toURL().openConnection() as HttpURLConnection
        connection.connectTimeout = 10_000
        connection.readTimeout = 30_000
        connection.instanceFollowRedirects = true
        connection.setRequestProperty("User-Agent", "kobol-dependency-resolver")
        val responseCode = connection.responseCode
        if (responseCode == HttpURLConnection.HTTP_NOT_FOUND ||
            responseCode == HttpURLConnection.HTTP_GONE
        ) {
            connection.disconnect()
            return null
        }
        if (responseCode !in 200..299) {
            connection.errorStream?.close()
            connection.disconnect()
            throw DependencyResolutionException("Repository request $url failed with HTTP $responseCode")
        }
        connection.inputStream.use(InputStream::readBytes)
    } catch (e: DependencyResolutionException) {
        throw e
    } catch (e: Exception) {
        throw DependencyResolutionException("Repository request $url failed — ${e.message}")
    }

    private fun Request.relativePath(): String =
        "${group.replace('.', '/')}/$name"

    private fun interpolate(value: String, properties: Map<String, String>): String {
        val expression = Regex("""\$\{([^}]+)}""")
        return expression.replace(value) { properties[it.groupValues[1]] ?: it.value }
    }

    private fun normalizeVersion(version: String): String =
        version.trim().let { if (it.startsWith('v') && it.length > 1 && it[1].isDigit()) it.drop(1) else it }

    private fun childElements(parent: Element): List<Element> {
        val result = mutableListOf<Element>()
        var child: Node? = parent.firstChild
        while (child != null) {
            if (child is Element) result += child
            child = child.nextSibling
        }
        return result
    }

    private fun firstChild(parent: Element, name: String): Element? =
        childElements(parent).firstOrNull { it.localNameOrTag() == name }

    private fun childText(parent: Element, name: String): String? =
        firstChild(parent, name)?.textContent?.trim()?.takeIf { it.isNotEmpty() }

    private fun Element.localNameOrTag(): String =
        localName ?: tagName.substringAfter(':')

    private fun sha256(file: File): String =
        MessageDigest.getInstance("SHA-256").digest(file.readBytes())
            .joinToString("") { "%02x".format(it) }

    private fun javaMajor(value: String): Int {
        val release = value.removePrefix("1.").toIntOrNull()
            ?: throw DependencyResolutionException("Invalid java-target '$value'")
        return release + 44
    }
}

class DependencyResolutionException(message: String) : IllegalStateException(message)

private sealed class JsonValue {
    data class ObjectValue(val value: Map<String, JsonValue>) : JsonValue()
    data class ArrayValue(val value: List<JsonValue>) : JsonValue()
    data class StringValue(val value: String) : JsonValue()
    data class NumberValue(val value: String) : JsonValue()
    data class BooleanValue(val value: Boolean) : JsonValue()
    object NullValue : JsonValue()

    fun asObject(): Map<String, JsonValue> =
        (this as? ObjectValue)?.value ?: error("Expected JSON object")

    fun asObjectOrNull(): Map<String, JsonValue>? = (this as? ObjectValue)?.value

    fun asArray(): List<JsonValue> =
        (this as? ArrayValue)?.value ?: error("Expected JSON array")

    fun asArrayOrNull(): List<JsonValue>? = (this as? ArrayValue)?.value

    fun asString(): String =
        (this as? StringValue)?.value ?: error("Expected JSON string")

    fun asStringOrNull(): String? = (this as? StringValue)?.value

    fun asIntegerOrNull(): Int? = when (this) {
        is NumberValue -> value.toIntOrNull()
        is StringValue -> value.toIntOrNull()
        else -> null
    }
}

private fun Map<String, JsonValue>.value(key: String): JsonValue =
    this[key] ?: JsonValue.NullValue

private class JsonParser(private val source: String) {
    private var position = 0

    fun parse(): JsonValue {
        val result = parseValue()
        whitespace()
        require(position == source.length) { "Unexpected trailing JSON content" }
        return result
    }

    private fun parseValue(): JsonValue {
        whitespace()
        return when (source.getOrNull(position)) {
            '{' -> parseObject()
            '[' -> parseArray()
            '"' -> JsonValue.StringValue(parseString())
            't' -> parseLiteral("true", JsonValue.BooleanValue(true))
            'f' -> parseLiteral("false", JsonValue.BooleanValue(false))
            'n' -> parseLiteral("null", JsonValue.NullValue)
            else -> parseNumber()
        }
    }

    private fun parseObject(): JsonValue.ObjectValue {
        position++
        whitespace()
        val values = linkedMapOf<String, JsonValue>()
        if (consume('}')) return JsonValue.ObjectValue(values)
        while (true) {
            whitespace()
            val key = parseString()
            whitespace()
            require(consume(':')) { "Expected ':' after JSON key" }
            values[key] = parseValue()
            whitespace()
            if (consume('}')) break
            require(consume(',')) { "Expected ',' in JSON object" }
        }
        return JsonValue.ObjectValue(values)
    }

    private fun parseArray(): JsonValue.ArrayValue {
        position++
        whitespace()
        val values = mutableListOf<JsonValue>()
        if (consume(']')) return JsonValue.ArrayValue(values)
        while (true) {
            values += parseValue()
            whitespace()
            if (consume(']')) break
            require(consume(',')) { "Expected ',' in JSON array" }
        }
        return JsonValue.ArrayValue(values)
    }

    private fun parseString(): String {
        require(consume('"')) { "Expected JSON string" }
        val result = StringBuilder()
        while (position < source.length) {
            val char = source[position++]
            when (char) {
                '"' -> return result.toString()
                '\\' -> {
                    val escaped = source[position++]
                    result.append(
                        when (escaped) {
                            '"', '\\', '/' -> escaped
                            'b' -> '\b'
                            'f' -> '\u000c'
                            'n' -> '\n'
                            'r' -> '\r'
                            't' -> '\t'
                            'u' -> {
                                val hex = source.substring(position, position + 4)
                                position += 4
                                hex.toInt(16).toChar()
                            }
                            else -> error("Invalid JSON escape")
                        }
                    )
                }
                else -> result.append(char)
            }
        }
        error("Unterminated JSON string")
    }

    private fun parseNumber(): JsonValue.NumberValue {
        val start = position
        while (position < source.length && source[position] in "-+0123456789.eE") position++
        require(position > start) { "Invalid JSON value" }
        return JsonValue.NumberValue(source.substring(start, position))
    }

    private fun <T : JsonValue> parseLiteral(text: String, value: T): T {
        require(source.startsWith(text, position)) { "Invalid JSON literal" }
        position += text.length
        return value
    }

    private fun whitespace() {
        while (position < source.length && source[position].isWhitespace()) position++
    }

    private fun consume(expected: Char): Boolean {
        if (source.getOrNull(position) != expected) return false
        position++
        return true
    }
}
