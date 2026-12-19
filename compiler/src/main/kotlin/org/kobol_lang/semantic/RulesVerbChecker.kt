package org.kobol_lang.semantic

import org.kobol_lang.lexer.SourcePosition
import org.kobol_lang.parser.ast.EvaluatePolicyStatement
import org.kobol_lang.parser.ast.Expression
import org.kobol_lang.parser.ast.Reference

internal fun checkEvaluatePolicy(
    statement: EvaluatePolicyStatement,
    checkExpression: (Expression) -> KobolType,
    resolveReference: (Reference) -> KobolType,
    error: (String, String, SourcePosition) -> Unit,
    isFacts: (KobolType) -> Boolean,
    isRuntime: (KobolType) -> Boolean,
    isResult: (KobolType) -> Boolean,
) {
    val factsType = checkExpression(statement.facts)
    if (factsType != KobolType.UnknownType && !isFacts(factsType)) {
        error("E280", "EVALUATE POLICY facts must be Facts, got $factsType", statement.facts.pos)
    }

    val runtimeType = checkExpression(statement.runtime)
    if (runtimeType != KobolType.UnknownType && !isRuntime(runtimeType)) {
        error("E281", "Expected RuleRuntime, got $runtimeType", statement.runtime.pos)
    }

    val resultType = resolveReference(statement.giving)
    if (resultType != KobolType.UnknownType && !isResult(resultType)) {
        error("E282", "EVALUATE POLICY GIVING target must be RuleResult", statement.giving.pos)
    }
}
