package org.kobol_lang.parser.ast

import org.kobol_lang.lexer.SourcePosition

data class AuthenticateTokenStatement(
    val token: Expression,
    val validator: Expression,
    val giving: Reference,
    override val pos: SourcePosition,
) : Statement()

data class GenerateOpenApiStatement(
    val metadata: Expression,
    val catalog: Expression,
    val generator: Expression,
    val giving: Reference,
    override val pos: SourcePosition,
) : Statement()

data class RequireScopeStatement(
    val scope: Expression,
    val principal: Expression,
    override val pos: SourcePosition,
) : Statement()

data class CheckCorsStatement(
    val request: Expression,
    val policy: Expression,
    val giving: Reference,
    override val pos: SourcePosition,
) : Statement()

enum class ResilienceKind { RETRY, TIMEOUT, BULKHEAD, CIRCUIT_BREAKER }

data class ResilienceBlockStatement(
    val kind: ResilienceKind,
    val name: String,
    val runtime: Expression,
    val policy: Expression?,
    val body: List<Statement>,
    override val pos: SourcePosition,
) : Statement()
