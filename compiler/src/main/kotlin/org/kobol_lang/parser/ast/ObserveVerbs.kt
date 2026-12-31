package org.kobol_lang.parser.ast

import org.kobol_lang.lexer.SourcePosition

data class WithOperationStatement(
    val name: Expression,
    val tracer: Expression,
    val body: List<Statement>,
    override val pos: SourcePosition,
) : Statement()

data class RecordMetricStatement(
    val name: Expression,
    val value: Expression,
    val meter: Expression,
    val description: Expression,
    override val pos: SourcePosition,
) : Statement()

data class CheckHealthStatement(
    val registry: Expression,
    val giving: Reference,
    override val pos: SourcePosition,
) : Statement()

data class WriteAuditStatement(
    val event: Expression,
    val sink: Expression,
    override val pos: SourcePosition,
) : Statement()
