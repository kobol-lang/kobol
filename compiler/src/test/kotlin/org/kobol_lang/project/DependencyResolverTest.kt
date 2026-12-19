package org.kobol_lang.project

import com.sun.net.httpserver.HttpServer
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import java.io.File
import java.net.InetSocketAddress
import java.nio.file.Files
import java.util.jar.JarOutputStream
import java.util.zip.ZipEntry

class DependencyResolverTest {

    @Test
    fun `resolves Gradle runtime graph and ignores direct version conflict`() {
        withRepository(
            mapOf(
                "/demo/root/1.0/root-1.0.module" to module(
                    "root",
                    "1.0",
                    listOf(
                        """{"group":"demo","module":"child","version":{"requires":"1.0"}}""",
                        """{"group":"demo","module":"shared","version":{"requires":"2.0"}}""",
                    ),
                ).toByteArray(),
                "/demo/root/1.0/root-1.0.jar" to jar(52),
                "/demo/child/1.0/child-1.0.pom" to pom("child", "1.0", "demo:shared:3.0")
                    .toByteArray(),
                "/demo/child/1.0/child-1.0.jar" to jar(52),
                "/demo/shared/1.0/shared-1.0.jar" to jar(52),
                "/demo/shared/1.0/shared-1.0.pom" to pom("shared", "1.0").toByteArray(),
            )
        ) { repository, projectDir ->
            val result = resolver(
                projectDir,
                repository,
                mapOf("demo:root" to "1.0", "demo:shared" to "1.0"),
            ).resolve()

            assertEquals(
                setOf("demo:child:1.0", "demo:root:1.0", "demo:shared:1.0"),
                result.map { "${it.coordinate}:${it.version}" }.toSet(),
            )
            assertTrue(File(projectDir, "lib/child-1.0.jar").isFile)
            assertTrue(result.none { it.name == "shared" && it.version == "2.0" })
        }
    }

    @Test
    fun `rejects dependency bytecode newer than project target`() {
        withRepository(
            mapOf(
                "/demo/newer/1.0/newer-1.0.pom" to pom("newer", "1.0").toByteArray(),
                "/demo/newer/1.0/newer-1.0.jar" to jar(61),
            )
        ) { repository, projectDir ->
            val error = assertThrows(DependencyResolutionException::class.java) {
                resolver(
                    projectDir,
                    repository,
                    mapOf("demo:newer" to "1.0"),
                    javaTarget = "8",
                ).resolve()
            }

            assertTrue(error.message.orEmpty().contains("needs Java 17"))
            assertTrue(error.message.orEmpty().contains("java-target is 8"))
        }
    }

    @Test
    fun `uses POM compile and runtime transitives`() {
        withRepository(
            mapOf(
                "/demo/root/1.0/root-1.0.pom" to pom(
                    "root",
                    "1.0",
                    "demo:compile:1.0",
                    "demo:runtime:1.0:runtime",
                    "demo:optional:1.0:compile:true",
                    "demo:test:1.0:test",
                ).toByteArray(),
                "/demo/root/1.0/root-1.0.jar" to jar(52),
                "/demo/compile/1.0/compile-1.0.pom" to pom("compile", "1.0").toByteArray(),
                "/demo/compile/1.0/compile-1.0.jar" to jar(52),
                "/demo/runtime/1.0/runtime-1.0.pom" to pom("runtime", "1.0").toByteArray(),
                "/demo/runtime/1.0/runtime-1.0.jar" to jar(52),
            )
        ) { repository, projectDir ->
            val result = resolver(
                projectDir,
                repository,
                mapOf("demo:root" to "1.0"),
            ).resolve()

            assertEquals(
                setOf("demo:compile", "demo:root", "demo:runtime"),
                result.map { it.coordinate }.toSet(),
            )
        }
    }

    @Test
    fun `removes only previously managed stale jars`() {
        withRepository(
            mapOf(
                "/demo/current/1.0/current-1.0.pom" to pom("current", "1.0").toByteArray(),
                "/demo/current/1.0/current-1.0.jar" to jar(52),
            )
        ) { repository, projectDir ->
            val lib = File(projectDir, "lib").apply { mkdirs() }
            File(lib, "stale-1.0.jar").writeBytes(byteArrayOf())
            File(lib, "manual.jar").writeBytes(byteArrayOf())
            File(lib, ".kobol-dependencies").writeText("stale-1.0.jar\n")

            resolver(
                projectDir,
                repository,
                mapOf("demo:current" to "1.0"),
            ).resolve()

            assertFalse(File(lib, "stale-1.0.jar").exists())
            assertTrue(File(lib, "manual.jar").isFile)
            assertEquals(
                "current-1.0.jar\n",
                File(lib, ".kobol-dependencies").readText(),
            )
        }
    }

    private fun resolver(
        projectDir: File,
        repository: String,
        dependencies: Map<String, String>,
        javaTarget: String = "21",
    ) = DependencyResolver(
        ProjectDescriptor(
            name = "resolver-test",
            javaTarget = javaTarget,
            dependencies = dependencies,
            repositories = mapOf("test" to repository),
        ),
        projectDir,
        File(projectDir, "cache"),
    )

    private fun module(name: String, version: String, dependencies: List<String>): String = """
        {
          "formatVersion": "1.1",
          "variants": [{
            "name": "runtimeElements",
            "attributes": {
              "org.gradle.category": "library",
              "org.gradle.usage": "java-runtime",
              "org.gradle.libraryelements": "jar"
            },
            "dependencies": [${dependencies.joinToString(",")}],
            "files": [{
              "name": "$name-$version.jar",
              "url": "$name-$version.jar"
            }]
          }]
        }
    """.trimIndent()

    private fun pom(artifact: String, version: String, vararg dependencies: String): String {
        val nodes = dependencies.joinToString("") { value ->
            val parts = value.split(':')
            """
                <dependency>
                  <groupId>${parts[0]}</groupId>
                  <artifactId>${parts[1]}</artifactId>
                  <version>${parts[2]}</version>
                  ${parts.getOrNull(3)?.let { "<scope>$it</scope>" }.orEmpty()}
                  ${parts.getOrNull(4)?.let { "<optional>$it</optional>" }.orEmpty()}
                </dependency>
            """.trimIndent()
        }
        return """
            <project>
              <modelVersion>4.0.0</modelVersion>
              <groupId>demo</groupId>
              <artifactId>$artifact</artifactId>
              <version>$version</version>
              <dependencies>$nodes</dependencies>
            </project>
        """.trimIndent()
    }

    private fun jar(major: Int): ByteArray {
        val output = java.io.ByteArrayOutputStream()
        JarOutputStream(output).use { jar ->
            jar.putNextEntry(ZipEntry("demo/Test.class"))
            jar.write(
                byteArrayOf(
                    0xca.toByte(), 0xfe.toByte(), 0xba.toByte(), 0xbe.toByte(),
                    0, 0, (major shr 8).toByte(), major.toByte(),
                )
            )
            jar.closeEntry()
        }
        return output.toByteArray()
    }

    private fun withRepository(
        responses: Map<String, ByteArray>,
        block: (repository: String, projectDir: File) -> Unit,
    ) {
        val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        server.createContext("/") { exchange ->
            val response = responses[exchange.requestURI.path]
            if (response == null) {
                exchange.sendResponseHeaders(404, -1)
            } else {
                exchange.sendResponseHeaders(200, response.size.toLong())
                exchange.responseBody.use { it.write(response) }
            }
            exchange.close()
        }
        server.start()
        val projectDir = Files.createTempDirectory("kobol-resolver-").toFile()
        try {
            block("http://127.0.0.1:${server.address.port}", projectDir)
        } finally {
            server.stop(0)
            projectDir.deleteRecursively()
        }
    }
}
