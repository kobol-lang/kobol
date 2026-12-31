package org.kobol_lang.integration

import org.kobol_lang.CompilerOptions
import org.kobol_lang.api.security.CorsDecision
import org.kobol_lang.api.security.ScopeGuard
import org.kobol_lang.compileFile
import org.kobol_lang.lexer.Lexer
import org.kobol_lang.observe.TestAuditSink
import org.kobol_lang.parser.Parser
import org.kobol_lang.parser.ast.CheckCorsStatement
import org.kobol_lang.parser.ast.CheckHealthStatement
import org.kobol_lang.parser.ast.RequireScopeStatement
import org.kobol_lang.parser.ast.WriteAuditStatement
import org.kobol_lang.semantic.ModuleRegistry
import org.kobol_lang.semantic.TypeChecker
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.io.File
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

class NativePortVerbsTest {
    @TempDir lateinit var outDir: File

    @Test fun `native port verbs parse into dedicated AST nodes`() {
        val program = Parser(
            Lexer(source(), "native-verbs.kbl").tokenize(),
            "native-verbs.kbl",
        ).parseProgram()
        val body = program.procedures.single().body

        assertIs<RequireScopeStatement>(body[0])
        assertIs<CheckCorsStatement>(body[1])
        assertIs<CheckHealthStatement>(body[2])
        assertIs<WriteAuditStatement>(body[3])
    }

    @Test fun `native port verbs report typed operand errors`() {
        val checker = analyze(
            """
            PROGRAM InvalidNativeVerbs
            IMPORT org.kobol_lang.api.security.SecurityPrincipal
            IMPORT org.kobol_lang.api.security.CorsPolicy
            IMPORT org.kobol_lang.api.security.CorsRequest
            IMPORT org.kobol_lang.api.security.CorsDecision
            DATA:
              principal : SecurityPrincipal = NEW SecurityPrincipal
              request : CorsRequest = NEW CorsRequest
              policy : CorsPolicy = NEW CorsPolicy
              decision : CorsDecision = NEW CorsDecision
              report : INTEGER = 0
            PROCEDURE Main:
              REQUIRE SCOPE 7 USING principal
              CHECK CORS "wrong" USING policy GIVING decision
              CHECK HEALTH USING request GIVING report
              WRITE AUDIT request USING request
            END-PROCEDURE
            """.trimIndent(),
        )

        assertEquals(
            setOf("E360", "E362", "E365", "E366", "E367", "E368"),
            checker.diagnostics.errors.map { it.code }.toSet(),
        )
    }

    @Test fun `native port verbs lower through ASM and Java source`() {
        val source = File(outDir, "NativePorts.kbl").apply {
            writeText(source().replace("NativePortsFixture", "NativePorts"))
        }
        assertTrue(compileFile(source, CompilerOptions(source, outDir), ModuleRegistry()))

        java.net.URLClassLoader(
            arrayOf(outDir.toURI().toURL()),
            Thread.currentThread().contextClassLoader,
        ).use { loader ->
            loader.loadClass("NativePorts").getMethod("main", Array<String>::class.java)
                .invoke(null, arrayOf<String>())
        }
        assertEquals("orders:read", ScopeGuard.lastScope)
        assertEquals(CorsDecision::class.java, ScopeGuard.corsDecision.javaClass)
        assertNotNull(ScopeGuard.lastRequest)
        assertNotNull(TestAuditSink.lastEvent)

        val javaSource = File(outDir, "NativePortsJava.kbl").apply {
            writeText(source().replace("NativePortsFixture", "NativePortsJava"))
        }
        assertTrue(
            compileFile(
                javaSource,
                CompilerOptions(javaSource, outDir, javaSource = true),
                ModuleRegistry(),
            ),
        )
        val generated = File(outDir, "NativePortsJava.java").readText()
        assertTrue(generated.contains("ScopeGuard.requireAll("))
        assertTrue(generated.contains(".evaluate("))
        assertTrue(generated.contains(".report();"))
        assertTrue(generated.contains(".record("))
    }

    private fun analyze(source: String): TypeChecker {
        val checker = TypeChecker(source.lines())
        checker.analyze(
            Parser(Lexer(source, "native-verbs.kbl").tokenize(), "native-verbs.kbl").parseProgram(),
        )
        return checker
    }

    private fun source() =
        """
        PROGRAM NativePortsFixture
        IMPORT org.kobol_lang.api.security.SecurityPrincipal
        IMPORT org.kobol_lang.api.security.ScopeGuard
        IMPORT org.kobol_lang.api.security.CorsRequest
        IMPORT org.kobol_lang.api.security.CorsPolicy
        IMPORT org.kobol_lang.api.security.CorsDecision
        IMPORT org.kobol_lang.observe.HealthRegistry
        IMPORT org.kobol_lang.observe.HealthReport
        IMPORT org.kobol_lang.observe.AuditEvent
        IMPORT org.kobol_lang.observe.TestAuditSink
        DATA:
          principal : SecurityPrincipal = NEW SecurityPrincipal
          request : CorsRequest = NEW CorsRequest
          policy : CorsPolicy = NEW CorsPolicy
          decision : CorsDecision = NEW CorsDecision
          registry : HealthRegistry = NEW HealthRegistry
          report : HealthReport = NEW HealthReport
          event : AuditEvent = NEW AuditEvent
          sink : TestAuditSink = NEW TestAuditSink
        PROCEDURE Main:
          REQUIRE SCOPE "orders:read" USING principal
          CHECK CORS request USING policy GIVING decision
          CHECK HEALTH USING registry GIVING report
          WRITE AUDIT event USING sink
        END-PROCEDURE
        """.trimIndent()
}
