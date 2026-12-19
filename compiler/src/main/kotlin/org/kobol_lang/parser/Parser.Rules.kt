package org.kobol_lang.parser

import org.kobol_lang.parser.ast.EvaluatePolicyStatement
import org.kobol_lang.lexer.TokenType.*

internal fun Parser.parseEvaluatePolicyStatement(): EvaluatePolicyStatement {
    val pos = currentPos()
    expectKeyword("EVALUATE", "Expected EVALUATE")
    expectKeyword("POLICY", "Expected POLICY after EVALUATE")
    val name = boundedRuleText(expectString("Expected policy name"), "Policy name")
    expect(VERSION, "Expected VERSION after policy name")
    val version = boundedRuleText(
        expectString("Expected policy version"),
        "Policy version",
    )
    val continuationIndented = skipRuleContinuation()
    expect(WITH, "Expected WITH after policy version")
    val facts = parseExpression()
    skipRuleContinuation()
    expect(USING, "Expected USING after policy facts")
    val runtime = parseExpression()
    skipRuleContinuation()
    expect(GIVING, "Expected GIVING after policy runtime")
    val giving = parseReference()
    if (continuationIndented && check(DEDENT)) advance()
    return EvaluatePolicyStatement(name, version, facts, runtime, giving, pos)
}

private fun Parser.boundedRuleText(value: String, label: String): String {
    val bytes = value.toByteArray(Charsets.UTF_8).size
    if (bytes > MAX_RULE_TEXT_BYTES) {
        throw error("$label exceeds $MAX_RULE_TEXT_BYTES UTF-8 bytes")
    }
    return value
}

private fun Parser.skipRuleContinuation(): Boolean {
    var indented = false
    while (check(INDENT) || check(DEDENT) || check(NEWLINE)) {
        if (check(INDENT)) indented = true
        advance()
    }
    return indented
}

private const val MAX_RULE_TEXT_BYTES = 256
