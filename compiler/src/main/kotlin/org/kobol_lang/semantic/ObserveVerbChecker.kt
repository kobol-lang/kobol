package org.kobol_lang.semantic

import org.kobol_lang.lexer.SourcePosition
import org.kobol_lang.parser.ast.*

internal fun checkObserveOperation(
    statement: WithOperationStatement,
    checkExpression: (Expression) -> KobolType,
    isTracer: (KobolType) -> Boolean,
    checkBody: (List<Statement>) -> Unit,
    error: (String, String, SourcePosition) -> Unit,
) {
    val nameType = checkExpression(statement.name)
    if (nameType !is KobolType.TextType && nameType != KobolType.UnknownType) {
        error("E290", "WITH OPERATION name must be TEXT, got $nameType", statement.name.pos)
    }
    val tracerType = checkExpression(statement.tracer)
    if (tracerType != KobolType.UnknownType && !isTracer(tracerType)) {
        error("E291", "Expected Tracer, got $tracerType", statement.tracer.pos)
    }
    if (statement.body.any(::containsTerminalExit)) {
        error(
            "E292",
            "WITH OPERATION body cannot return, raise, respond, stop, wait, retry, or reject",
            statement.pos,
        )
    }
    checkBody(statement.body)
}

internal fun checkRecordMetric(
    statement: RecordMetricStatement,
    checkExpression: (Expression) -> KobolType,
    isMeter: (KobolType) -> Boolean,
    error: (String, String, SourcePosition) -> Unit,
) {
    val nameType = checkExpression(statement.name)
    if (nameType !is KobolType.TextType && nameType != KobolType.UnknownType) {
        error("E293", "RECORD METRIC name must be TEXT, got $nameType", statement.name.pos)
    }
    val descriptionType = checkExpression(statement.description)
    if (descriptionType !is KobolType.TextType &&
        descriptionType != KobolType.UnknownType
    ) {
        error(
            "E294",
            "RECORD METRIC description must be TEXT, got $descriptionType",
            statement.description.pos,
        )
    }
    val valueType = checkExpression(statement.value)
    if (valueType !is KobolType.IntegerType && valueType != KobolType.UnknownType) {
        error("E295", "RECORD METRIC value must be INTEGER, got $valueType", statement.value.pos)
    }
    val meterType = checkExpression(statement.meter)
    if (meterType != KobolType.UnknownType && !isMeter(meterType)) {
        error("E296", "Expected Meter, got $meterType", statement.meter.pos)
    }
}

private fun containsTerminalExit(statement: Statement): Boolean = when (statement) {
    is ReturnStatement,
    is RaiseStatement,
    is RespondStatement,
    is StopRunStatement,
    is WaitForEventStatement,
    is RetryMessageStatement,
    is RejectMessageStatement -> true
    is IfStatement -> statement.thenBranch.any(::containsTerminalExit) ||
        statement.elseIfClauses.any { it.body.any(::containsTerminalExit) } ||
        statement.elseBranch?.any(::containsTerminalExit) == true
    is WhileStatement -> statement.body.any(::containsTerminalExit)
    is ForEachStatement -> statement.body.any(::containsTerminalExit)
    is RepeatStatement -> statement.body.any(::containsTerminalExit)
    is WithPrecisionStatement -> statement.body.any(::containsTerminalExit)
    is WithOperationStatement -> statement.body.any(::containsTerminalExit)
    is TryStatement -> statement.body.any(::containsTerminalExit) ||
        statement.handlers.any { it.body.any(::containsTerminalExit) } ||
        statement.ensure?.any(::containsTerminalExit) == true
    is ReadStatement -> statement.atEnd?.any(::containsTerminalExit) == true
    is ParallelForEachStatement -> statement.body.any(::containsTerminalExit)
    is MatchStatement -> statement.whenClauses.any { it.body.any(::containsTerminalExit) } ||
        statement.otherwise?.any(::containsTerminalExit) == true
    is ServerStatement -> statement.endpoints.any { it.body.any(::containsTerminalExit) }
    else -> false
}
