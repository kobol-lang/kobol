package org.kobol_lang.semantic

import org.kobol_lang.lexer.SourcePosition
import org.kobol_lang.parser.ast.*

internal fun checkTransaction(
    statement: TransactionStatement,
    checkExpression: (Expression) -> KobolType,
    isRuntime: (KobolType) -> Boolean,
    checkBody: (List<Statement>) -> Unit,
    error: (String, String, SourcePosition) -> Unit,
) {
    val runtimeType = checkExpression(statement.runtime)
    if (runtimeType != KobolType.UnknownType && !isRuntime(runtimeType)) {
        error("E300", "Expected TransactionRuntime, got $runtimeType", statement.runtime.pos)
    }
    if (statement.body.any(::containsEscapingControl)) {
        error(
            "E301",
            "TRANSACTION body cannot return, respond, stop, wait, retry, or reject",
            statement.pos,
        )
    }
    checkBody(statement.body)
}

internal fun checkPublishMessage(
    statement: PublishMessageStatement,
    checkExpression: (Expression) -> KobolType,
    isMessage: (KobolType) -> Boolean,
    isPublisher: (KobolType) -> Boolean,
    error: (String, String, SourcePosition) -> Unit,
) {
    val messageType = checkExpression(statement.message)
    if (messageType != KobolType.UnknownType && !isMessage(messageType)) {
        error(
            "E310",
            "PUBLISH message must be MessageEnvelope, got $messageType",
            statement.message.pos,
        )
    }
    val publisherType = checkExpression(statement.publisher)
    if (publisherType != KobolType.UnknownType && !isPublisher(publisherType)) {
        error("E311", "Expected MessagePublisher, got $publisherType", statement.publisher.pos)
    }
}

internal fun checkConsumeMessage(
    statement: ConsumeMessageStatement,
    checkExpression: (Expression) -> KobolType,
    isConsumer: (KobolType) -> Boolean,
    checkBody: (List<Statement>) -> Unit,
    error: (String, String, SourcePosition) -> Unit,
) {
    val consumerType = checkExpression(statement.consumer)
    if (consumerType != KobolType.UnknownType && !isConsumer(consumerType)) {
        error("E320", "Expected MessageConsumer, got $consumerType", statement.consumer.pos)
    }
    if (statement.body.any(::containsEscapingConsumerControl)) {
        error(
            "E321",
            "CONSUME body cannot RETURN, RAISE, RESPOND, STOP RUN, or WAIT FOR EVENT",
            statement.pos,
        )
    }
    checkBody(statement.body)
}

private fun containsEscapingControl(statement: Statement): Boolean = when (statement) {
    is ReturnStatement,
    is RespondStatement,
    is StopRunStatement,
    is WaitForEventStatement,
    is RetryMessageStatement,
    is RejectMessageStatement -> true
    is IfStatement -> statement.thenBranch.any(::containsEscapingControl) ||
        statement.elseIfClauses.any { it.body.any(::containsEscapingControl) } ||
        statement.elseBranch?.any(::containsEscapingControl) == true
    is WhileStatement -> statement.body.any(::containsEscapingControl)
    is ForEachStatement -> statement.body.any(::containsEscapingControl)
    is RepeatStatement -> statement.body.any(::containsEscapingControl)
    is WithPrecisionStatement -> statement.body.any(::containsEscapingControl)
    is WithOperationStatement -> statement.body.any(::containsEscapingControl)
    is TransactionStatement -> statement.body.any(::containsEscapingControl)
    is TryStatement -> statement.body.any(::containsEscapingControl) ||
        statement.handlers.any { it.body.any(::containsEscapingControl) } ||
        statement.ensure?.any(::containsEscapingControl) == true
    is ReadStatement -> statement.atEnd?.any(::containsEscapingControl) == true
    is ParallelForEachStatement -> statement.body.any(::containsEscapingControl)
    is MatchStatement -> statement.whenClauses.any { it.body.any(::containsEscapingControl) } ||
        statement.otherwise?.any(::containsEscapingControl) == true
    else -> false
}

private fun containsEscapingConsumerControl(statement: Statement): Boolean = when (statement) {
    is ReturnStatement,
    is RaiseStatement,
    is RespondStatement,
    is StopRunStatement,
    is WaitForEventStatement -> true
    is IfStatement -> statement.thenBranch.any(::containsEscapingConsumerControl) ||
        statement.elseIfClauses.any { it.body.any(::containsEscapingConsumerControl) } ||
        statement.elseBranch?.any(::containsEscapingConsumerControl) == true
    is WhileStatement -> statement.body.any(::containsEscapingConsumerControl)
    is ForEachStatement -> statement.body.any(::containsEscapingConsumerControl)
    is RepeatStatement -> statement.body.any(::containsEscapingConsumerControl)
    is WithPrecisionStatement -> statement.body.any(::containsEscapingConsumerControl)
    is WithOperationStatement -> statement.body.any(::containsEscapingConsumerControl)
    is TransactionStatement -> statement.body.any(::containsEscapingConsumerControl)
    is ConsumeMessageStatement -> statement.body.any(::containsEscapingConsumerControl)
    is TryStatement -> statement.body.any(::containsEscapingConsumerControl) ||
        statement.handlers.any { it.body.any(::containsEscapingConsumerControl) } ||
        statement.ensure?.any(::containsEscapingConsumerControl) == true
    is ReadStatement -> statement.atEnd?.any(::containsEscapingConsumerControl) == true
    is ParallelForEachStatement -> statement.body.any(::containsEscapingConsumerControl)
    is MatchStatement ->
        statement.whenClauses.any { it.body.any(::containsEscapingConsumerControl) } ||
            statement.otherwise?.any(::containsEscapingConsumerControl) == true
    else -> false
}
