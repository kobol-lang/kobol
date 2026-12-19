package org.kobol_lang.parser.ast

import org.kobol_lang.lexer.SourcePosition

data class TransactionStatement(
    val runtime: Expression,
    val unitName: String?,
    val body: List<Statement>,
    override val pos: SourcePosition,
) : Statement()

data class PublishMessageStatement(
    val message: Expression,
    val publisher: Expression,
    override val pos: SourcePosition,
) : Statement()

data class ConsumeMessageStatement(
    val consumer: Expression,
    val messageName: String,
    val body: List<Statement>,
    override val pos: SourcePosition,
) : Statement()

data class RetryMessageStatement(
    override val pos: SourcePosition,
) : Statement()

data class RejectMessageStatement(
    override val pos: SourcePosition,
) : Statement()
