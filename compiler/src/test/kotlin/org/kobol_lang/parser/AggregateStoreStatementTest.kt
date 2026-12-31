package org.kobol_lang.parser

import org.kobol_lang.codegen.JavaTranspiler
import org.kobol_lang.lexer.Lexer
import org.kobol_lang.parser.ast.DeleteRecordStatement
import org.kobol_lang.parser.ast.FindRecordStatement
import org.kobol_lang.parser.ast.NoSqlFindStatement
import org.kobol_lang.parser.ast.SaveRecordStatement
import org.kobol_lang.semantic.TypeChecker
import org.junit.jupiter.api.Test
import kotlin.test.assertIs
import kotlin.test.assertTrue

class AggregateStoreStatementTest {
    private val source = """
        PROGRAM Aggregate
        IMPORT org.kobol_lang.data.TestAggregateStore
        RECORD Account:
          id : INTEGER
          name : TEXT
        END-RECORD
        DATA:
          store : TestAggregateStore = NEW TestAggregateStore
          acct : Account
        PROCEDURE Main:
          SAVE RECORD acct USING store GIVING saved
          FIND RECORD 7 USING store GIVING found
          DELETE RECORD 7 USING store VERSION 3
          FIND IN "accounts" GIVING documents
        END-PROCEDURE
    """.trimIndent()

    @Test
    fun `record terms stay distinct from NoSQL terms`() {
        val program = parse(source)
        val body = program.procedures.single().body
        assertIs<SaveRecordStatement>(body[0])
        assertIs<FindRecordStatement>(body[1])
        assertIs<DeleteRecordStatement>(body[2])
        assertIs<NoSqlFindStatement>(body[3])
    }

    @Test
    fun `aggregate terms type-check and transpile through AggregateStore`() {
        val program = parse(source)
        val checker = TypeChecker(source.lines())
        checker.analyze(program)
        assertTrue(checker.diagnostics.errors.isEmpty(), checker.diagnostics.errors.toString())

        val java = JavaTranspiler(checker).transpile(program)
        assertTrue("AggregateStore) store).save(acct.copy())" in java)
        assertTrue("AggregateStore) store).find(7L)" in java)
        assertTrue("AggregateStore) store).delete(7L, 3L)" in java)
    }

    private fun parse(source: String) =
        Parser(Lexer(source, "aggregate.kbl").tokenize(), "aggregate.kbl").parseProgram()
}
