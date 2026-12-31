package org.kobol_lang.parser

import org.kobol_lang.parser.ast.RecordMetricStatement
import org.kobol_lang.parser.ast.CheckHealthStatement
import org.kobol_lang.parser.ast.WriteAuditStatement
import org.kobol_lang.lexer.TokenType.*

internal fun Parser.parseRecordMetricStatement(): RecordMetricStatement {
    val pos = currentPos()
    expectKeyword("RECORD", "Expected RECORD")
    expectKeyword("METRIC", "Expected METRIC after RECORD")
    val name = parseExpression()
    expect(ADD, "Expected ADD after metric name")
    val value = parseExpression()
    val continuationIndented = skipObserveContinuation()
    expect(USING, "Expected USING after metric value")
    val meter = parseExpression()
    val description = if (matchKeywordValue("DESCRIPTION")) {
        parseExpression()
    } else {
        throw error("Expected DESCRIPTION after metric meter")
    }
    if (continuationIndented && check(DEDENT)) advance()
    return RecordMetricStatement(name, value, meter, description, pos)
}

internal fun Parser.parseCheckHealthStatement(): CheckHealthStatement {
    val pos = currentPos()
    expectKeyword("CHECK", "Expected CHECK")
    expectKeyword("HEALTH", "Expected HEALTH after CHECK")
    expect(USING, "Expected USING after HEALTH")
    val registry = parseExpression()
    expect(GIVING, "Expected GIVING after health registry")
    return CheckHealthStatement(registry, parseReference(), pos)
}

internal fun Parser.parseWriteAuditStatement(): WriteAuditStatement {
    val pos = currentPos()
    expect(WRITE, "Expected WRITE")
    expectKeyword("AUDIT", "Expected AUDIT after WRITE")
    val event = parseExpression()
    expect(USING, "Expected USING after audit event")
    return WriteAuditStatement(event, parseExpression(), pos)
}

private fun Parser.skipObserveContinuation(): Boolean {
    var indented = false
    while (check(INDENT) || check(DEDENT) || check(NEWLINE)) {
        if (check(INDENT)) indented = true
        advance()
    }
    return indented
}
