package org.kobol_lang.semantic

import org.kobol_lang.lexer.SourcePosition
import org.kobol_lang.parser.ast.*

internal fun checkAuthenticateToken(
    statement: AuthenticateTokenStatement,
    checkExpression: (Expression) -> KobolType,
    resolveReference: (Reference) -> KobolType,
    isValidator: (KobolType) -> Boolean,
    isPrincipal: (KobolType) -> Boolean,
    error: (String, String, SourcePosition) -> Unit,
) {
    requireType("E330", "AUTHENTICATE TOKEN token", statement.token, checkExpression, { it is KobolType.TextType }, error)
    val validator = checkExpression(statement.validator)
    if (validator != KobolType.UnknownType && !isValidator(validator)) {
        error("E331", "Expected TokenValidator, got $validator", statement.validator.pos)
    }
    val target = resolveReference(statement.giving)
    if (target != KobolType.UnknownType && !isPrincipal(target)) {
        error("E332", "AUTHENTICATE TOKEN GIVING target must be SecurityPrincipal", statement.giving.pos)
    }
}

internal fun checkGenerateOpenApi(
    statement: GenerateOpenApiStatement,
    checkExpression: (Expression) -> KobolType,
    resolveReference: (Reference) -> KobolType,
    isMetadata: (KobolType) -> Boolean,
    isCatalog: (KobolType) -> Boolean,
    isGenerator: (KobolType) -> Boolean,
    error: (String, String, SourcePosition) -> Unit,
) {
    checkNamedType("E340", "OpenApiMetadata", statement.metadata, checkExpression, isMetadata, error)
    checkNamedType("E341", "EndpointCatalog", statement.catalog, checkExpression, isCatalog, error)
    checkNamedType("E342", "OpenApiGenerator", statement.generator, checkExpression, isGenerator, error)
    val target = resolveReference(statement.giving)
    if (target !is KobolType.TextType && target != KobolType.UnknownType) {
        error("E343", "GENERATE OPENAPI GIVING target must be TEXT", statement.giving.pos)
    }
}

internal fun checkRequireScope(
    statement: RequireScopeStatement,
    checkExpression: (Expression) -> KobolType,
    isPrincipal: (KobolType) -> Boolean,
    error: (String, String, SourcePosition) -> Unit,
) {
    requireText("E360", statement.scope, checkExpression, error)
    checkNamedType(
        "E361",
        "SecurityPrincipal",
        statement.principal,
        checkExpression,
        isPrincipal,
        error,
    )
}

internal fun checkCors(
    statement: CheckCorsStatement,
    checkExpression: (Expression) -> KobolType,
    resolveReference: (Reference) -> KobolType,
    isRequest: (KobolType) -> Boolean,
    isPolicy: (KobolType) -> Boolean,
    isDecision: (KobolType) -> Boolean,
    error: (String, String, SourcePosition) -> Unit,
) {
    checkNamedType("E362", "CorsRequest", statement.request, checkExpression, isRequest, error)
    checkNamedType("E363", "CorsPolicy", statement.policy, checkExpression, isPolicy, error)
    val target = resolveReference(statement.giving)
    if (target != KobolType.UnknownType && !isDecision(target)) {
        error("E364", "CHECK CORS GIVING target must be CorsDecision", statement.giving.pos)
    }
}

internal fun checkResilienceBlock(
    statement: ResilienceBlockStatement,
    checkExpression: (Expression) -> KobolType,
    checkBody: (List<Statement>) -> Unit,
    isRuntime: (KobolType) -> Boolean,
    isPolicy: (KobolType) -> Boolean,
    error: (String, String, SourcePosition) -> Unit,
) {
    val runtime = checkExpression(statement.runtime)
    if (runtime != KobolType.UnknownType && !isRuntime(runtime)) {
        error("E350", "Expected Resilience, got $runtime", statement.runtime.pos)
    }
    statement.policy?.let {
        val policy = checkExpression(it)
        if (policy != KobolType.UnknownType && !isPolicy(policy)) {
            val expected = resiliencePolicyTypeName(statement.kind)
            error("E351", "Expected $expected, got $policy", it.pos)
        }
    }
    if (statement.body.any { isEscapingResilienceControl(it) }) {
        error("E352", "Resilience block cannot return or escape its lexical scope", statement.pos)
    }
    checkBody(statement.body)
}

internal fun resiliencePolicyTypeName(kind: ResilienceKind): String = when (kind) {
    ResilienceKind.RETRY -> "RetryPolicy"
    ResilienceKind.TIMEOUT -> "TimeoutPolicy"
    ResilienceKind.BULKHEAD -> "BulkheadPolicy"
    ResilienceKind.CIRCUIT_BREAKER -> "CircuitBreakerPolicy"
}

private fun checkNamedType(
    code: String,
    expected: String,
    expression: Expression,
    checkExpression: (Expression) -> KobolType,
    predicate: (KobolType) -> Boolean,
    error: (String, String, SourcePosition) -> Unit,
) {
    val type = checkExpression(expression)
    if (type != KobolType.UnknownType && !predicate(type)) {
        error(code, "Expected $expected, got $type", expression.pos)
    }
}

private fun requireType(
    code: String,
    label: String,
    expression: Expression,
    checkExpression: (Expression) -> KobolType,
    predicate: (KobolType) -> Boolean,
    error: (String, String, SourcePosition) -> Unit,
) {
    val type = checkExpression(expression)
    if (type != KobolType.UnknownType && !predicate(type)) {
        error(code, "$label must be TEXT, got $type", expression.pos)
    }
}

private fun requireText(
    code: String,
    expression: Expression,
    checkExpression: (Expression) -> KobolType,
    error: (String, String, SourcePosition) -> Unit,
) {
    val type = checkExpression(expression)
    if (type !is KobolType.TextType && type != KobolType.UnknownType) {
        error(code, "REQUIRE SCOPE scope must be TEXT, got $type", expression.pos)
    }
}

private fun isEscapingResilienceControl(statement: Statement): Boolean = when (statement) {
    is ReturnStatement,
    is RaiseStatement,
    is RespondStatement,
    is StopRunStatement,
    is WaitForEventStatement,
    is RetryMessageStatement,
    is RejectMessageStatement -> true
    is IfStatement -> statement.thenBranch.any(::isEscapingResilienceControl) ||
        statement.elseIfClauses.any { it.body.any(::isEscapingResilienceControl) } ||
        statement.elseBranch?.any(::isEscapingResilienceControl) == true
    is WhileStatement -> statement.body.any(::isEscapingResilienceControl)
    is ForEachStatement -> statement.body.any(::isEscapingResilienceControl)
    is RepeatStatement -> statement.body.any(::isEscapingResilienceControl)
    is TryStatement -> statement.body.any(::isEscapingResilienceControl) ||
        statement.handlers.any { it.body.any(::isEscapingResilienceControl) } ||
        statement.ensure?.any(::isEscapingResilienceControl) == true
    is ReadStatement -> statement.atEnd?.any(::isEscapingResilienceControl) == true
    is ParallelForEachStatement -> statement.body.any(::isEscapingResilienceControl)
    is MatchStatement -> statement.whenClauses.any { it.body.any(::isEscapingResilienceControl) } ||
        statement.otherwise?.any(::isEscapingResilienceControl) == true
    is WithOperationStatement -> statement.body.any(::isEscapingResilienceControl)
    is TransactionStatement -> statement.body.any(::isEscapingResilienceControl)
    is ConsumeMessageStatement -> statement.body.any(::isEscapingResilienceControl)
    is ResilienceBlockStatement -> statement.body.any(::isEscapingResilienceControl)
    else -> false
}
