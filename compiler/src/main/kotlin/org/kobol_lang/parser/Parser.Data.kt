package org.kobol_lang.parser

import org.kobol_lang.parser.ast.TransactionStatement
import org.kobol_lang.lexer.TokenType.*

internal fun Parser.parseTransactionStatement(): TransactionStatement {
    val pos = currentPos()
    expectKeyword("TRANSACTION", "Expected TRANSACTION")
    expect(USING, "Expected USING after TRANSACTION")
    val runtime = parseExpression()
    val unitName = if (match(AS)) {
        expectIdent("Expected unit-of-work name after AS")
    } else {
        null
    }
    expect(COLON, "Expected ':' after transaction runtime")
    val body = parseBlock()
    expectKeyword("END-TRANSACTION", "Expected END-TRANSACTION after transaction block")
    return TransactionStatement(runtime, unitName, body, pos)
}
