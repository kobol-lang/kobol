package org.kobol_lang.gradle

import org.kobol_lang.KobolHome
import org.gradle.testfixtures.ProjectBuilder
import org.gradle.api.GradleException
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import java.io.File
import java.nio.file.Files
import java.util.jar.JarOutputStream
import java.util.zip.ZipEntry

class KobolCompileTaskClasspathTest {

    @Test
    fun `main compile classpath includes implementation files`() {
        val dir = Files.createTempDirectory("kobol-plugin-").toFile()
        try {
            val fixture = File(dir, "libs/fixture.jar").apply {
                parentFile.mkdirs()
                writeBytes(byteArrayOf())
            }
            val project = ProjectBuilder.builder().withProjectDir(dir).build()
            project.pluginManager.apply(KobolPlugin::class.java)
            project.dependencies.add("implementation", project.files(fixture))

            val task = project.tasks.named("compileKobol", KobolCompileTask::class.java).get()

            assertTrue(task.compileClasspath.files.any { it.name == "fixture.jar" })
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test
    fun `compile publishes classpath to the interop resolver`() {
        val previous = KobolHome.interopClasspath
        val dir = Files.createTempDirectory("kobol-plugin-compile-").toFile()
        try {
            val srcDir = File(dir, "src").apply { mkdirs() }
            File(srcDir, "hello.kbl").writeText(
                """
                PROGRAM HelloWorld
                  VERSION "1.0"

                DATA:
                  greeting : TEXT = "hello"

                PROCEDURE Main:
                  DISPLAY greeting
                  STOP RUN
                END-PROCEDURE
                """.trimIndent() + "\n"
            )
            val fixture = File(dir, "fixture.jar").apply { writeBytes(byteArrayOf()) }
            val project = ProjectBuilder.builder().withProjectDir(dir).build()

            project.tasks.register("compileKobolUnderTest", KobolCompileTask::class.java).get().apply {
                sourceDir.set(srcDir)
                outputDir.set(File(dir, "classes"))
                verbose.set(false)
                projectName.set("hello")
                projectVersion.set("1.0")
                compileClasspath.from(project.files(fixture))
            }.compile()

            assertTrue(KobolHome.interopClasspath.any { File(it).name == "fixture.jar" })
        } finally {
            KobolHome.interopClasspath = previous
            dir.deleteRecursively()
        }
    }

    @Test
    fun `flow source compiles when core dependency is explicit`() {
        val dir = Files.createTempDirectory("kobol-plugin-flow-").toFile()
        try {
            val srcDir = File(dir, "src").apply { mkdirs() }
            File(srcDir, "FlowProgram.kbl").writeText(flowSource())
            val outputDir = File(dir, "classes")
            val flowCore = createFlowCoreJar(dir)
            val project = ProjectBuilder.builder().withProjectDir(dir).build()

            project.tasks.register("compileFlowUnderTest", KobolCompileTask::class.java).get().apply {
                sourceDir.set(srcDir)
                this.outputDir.set(outputDir)
                verbose.set(false)
                projectName.set("flow")
                projectVersion.set("1.0")
                compileClasspath.from(flowCore)
            }.compile()

            assertTrue(
                outputDir.listFiles().orEmpty().any {
                    it.isFile &&
                        it.name.equals("FlowProgram.class", ignoreCase = true)
                },
            )
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test
    fun `flow source requires explicit core dependency`() {
        val dir = Files.createTempDirectory("kobol-plugin-flow-missing-").toFile()
        try {
            val srcDir = File(dir, "src").apply { mkdirs() }
            File(srcDir, "FlowProgram.kbl").writeText(flowSource())
            val project = ProjectBuilder.builder().withProjectDir(dir).build()
            val task = project.tasks.register(
                "compileFlowWithoutCoreUnderTest",
                KobolCompileTask::class.java,
            ).get().apply {
                sourceDir.set(srcDir)
                outputDir.set(File(dir, "classes"))
                verbose.set(false)
                projectName.set("flow")
                projectVersion.set("1.0")
            }

            val error = assertThrows(GradleException::class.java) { task.compile() }

            assertTrue(error.message.orEmpty().contains("org.kobol-lang.flow:kobol-flow-core"))
        } finally {
            dir.deleteRecursively()
        }
    }

    private fun flowSource(): String = """
        PROGRAM FlowProgram
        DEFINE FLOW "Order":
          INITIAL STATE "New"
          STATE "Paid"
          FINAL STATE "Done"
          ON "Pay" FROM "New" TO "Paid"
          ON "Ship" FROM "Paid" TO "Done"
        END-FLOW
        PROCEDURE Main:
          STOP RUN
        END-PROCEDURE
    """.trimIndent() + "\n"

    private fun createFlowCoreJar(dir: File): File {
        val jar = File(dir, "kobol-flow-core-0.1.0.jar")
        JarOutputStream(jar.outputStream()).use { output ->
            output.putNextEntry(ZipEntry("org/kobol_lang/flow/FlowDefinition.class"))
            output.write(byteArrayOf(0xca.toByte(), 0xfe.toByte(), 0xba.toByte(), 0xbe.toByte()))
            output.closeEntry()
        }
        return jar
    }
}
