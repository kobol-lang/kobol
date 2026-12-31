package org.kobol_lang.codegen

import org.kobol_lang.parser.ast.*
import org.objectweb.asm.*
import org.objectweb.asm.Opcodes.*

internal fun AsmEmitter.emitAuthenticateToken(
    context: AsmEmitter.MethodContext,
    statement: AuthenticateTokenStatement,
) {
    emitExpr(context, statement.validator)
    context.mv.visitTypeInsn(CHECKCAST, "org/kobol_lang/api/security/TokenValidator")
    emitExpr(context, statement.token)
    context.mv.visitTypeInsn(CHECKCAST, "java/lang/String")
    context.mv.visitMethodInsn(
        INVOKEINTERFACE,
        "org/kobol_lang/api/security/TokenValidator",
        "validate",
        "(Ljava/lang/String;)Lorg/kobol_lang/api/security/SecurityPrincipal;",
        true,
    )
    emitStore(context, statement.giving)
}

internal fun AsmEmitter.emitGenerateOpenApi(
    context: AsmEmitter.MethodContext,
    statement: GenerateOpenApiStatement,
) {
    emitExpr(context, statement.generator)
    context.mv.visitTypeInsn(CHECKCAST, "org/kobol_lang/api/openapi/OpenApiGenerator")
    emitExpr(context, statement.metadata)
    context.mv.visitTypeInsn(CHECKCAST, "org/kobol_lang/api/openapi/OpenApiMetadata")
    emitExpr(context, statement.catalog)
    context.mv.visitTypeInsn(CHECKCAST, "org/kobol_lang/api/openapi/EndpointCatalog")
    context.mv.visitMethodInsn(
        INVOKEINTERFACE,
        "org/kobol_lang/api/openapi/OpenApiGenerator",
        "generate",
        "(Lorg/kobol_lang/api/openapi/OpenApiMetadata;" +
            "Lorg/kobol_lang/api/openapi/EndpointCatalog;)Ljava/lang/String;",
        true,
    )
    emitStore(context, statement.giving)
}

internal fun AsmEmitter.emitRequireScope(
    context: AsmEmitter.MethodContext,
    statement: RequireScopeStatement,
) {
    emitExpr(context, statement.principal)
    context.mv.visitTypeInsn(CHECKCAST, "org/kobol_lang/api/security/SecurityPrincipal")
    context.mv.visitInsn(ICONST_1)
    context.mv.visitTypeInsn(ANEWARRAY, "java/lang/String")
    context.mv.visitInsn(DUP)
    context.mv.visitInsn(ICONST_0)
    emitExpr(context, statement.scope)
    context.mv.visitTypeInsn(CHECKCAST, "java/lang/String")
    context.mv.visitInsn(AASTORE)
    context.mv.visitMethodInsn(
        INVOKESTATIC,
        "org/kobol_lang/api/security/ScopeGuard",
        "requireAll",
        "(Lorg/kobol_lang/api/security/SecurityPrincipal;[Ljava/lang/String;)V",
        false,
    )
}

internal fun AsmEmitter.emitCheckCors(
    context: AsmEmitter.MethodContext,
    statement: CheckCorsStatement,
) {
    emitExpr(context, statement.policy)
    context.mv.visitTypeInsn(CHECKCAST, "org/kobol_lang/api/security/CorsPolicy")
    emitExpr(context, statement.request)
    context.mv.visitTypeInsn(CHECKCAST, "org/kobol_lang/api/security/CorsRequest")
    context.mv.visitMethodInsn(
        INVOKEVIRTUAL,
        "org/kobol_lang/api/security/CorsPolicy",
        "evaluate",
        "(Lorg/kobol_lang/api/security/CorsRequest;)" +
            "Lorg/kobol_lang/api/security/CorsDecision;",
        false,
    )
    emitStore(context, statement.giving)
}

internal fun AsmEmitter.emitResilienceBlock(
    context: AsmEmitter.MethodContext,
    statement: ResilienceBlockStatement,
) {
    val methodName = "__resilience_${pendingResilienceMethods.size}"
    pendingResilienceMethods.add(Triple(methodName, context.owner, statement))
    val metafactory = Handle(
        H_INVOKESTATIC,
        "java/lang/invoke/LambdaMetafactory",
        "metafactory",
        "(Ljava/lang/invoke/MethodHandles\$Lookup;Ljava/lang/String;" +
            "Ljava/lang/invoke/MethodType;Ljava/lang/invoke/MethodType;" +
            "Ljava/lang/invoke/MethodHandle;Ljava/lang/invoke/MethodType;)" +
            "Ljava/lang/invoke/CallSite;",
        false,
    )
    emitExpr(context, statement.runtime)
    context.mv.visitTypeInsn(CHECKCAST, "org/kobol_lang/resilience/Resilience")
    context.mv.visitLdcInsn(statement.name)
    if (statement.policy != null) {
        emitExpr(context, statement.policy)
        val policyOwner = resiliencePolicyOwner(statement.kind)
        context.mv.visitTypeInsn(CHECKCAST, policyOwner)
    } else {
        val policyOwner = resiliencePolicyOwner(statement.kind)
        context.mv.visitMethodInsn(
            INVOKESTATIC,
            policyOwner,
            "ofDefaults",
            "()L$policyOwner;",
            false,
        )
    }
    val resource = when (statement.kind) {
        ResilienceKind.RETRY, ResilienceKind.TIMEOUT -> null
        ResilienceKind.BULKHEAD -> "org/kobol_lang/resilience/Bulkhead"
        ResilienceKind.CIRCUIT_BREAKER -> "org/kobol_lang/resilience/CircuitBreaker"
    }
    if (resource != null) {
        val factoryMethod = if (statement.kind == ResilienceKind.BULKHEAD)
            "bulkhead"
        else
            "circuitBreaker"
        context.mv.visitMethodInsn(
            INVOKEINTERFACE,
            "org/kobol_lang/resilience/Resilience",
            factoryMethod,
            "(Ljava/lang/String;L${resiliencePolicyOwner(statement.kind)};)L$resource;",
            true,
        )
    }
    context.mv.visitInvokeDynamicInsn(
        "call",
        "()Lorg/kobol_lang/resilience/ResilientCall;",
        metafactory,
        Type.getType("()Ljava/lang/Object;"),
        Handle(
            H_INVOKESTATIC,
            context.owner,
            methodName,
            "()Ljava/lang/Object;",
            false,
        ),
        Type.getType("()Ljava/lang/Object;"),
    )
    if (resource != null) {
        context.mv.visitMethodInsn(
            INVOKEINTERFACE,
            resource,
            "execute",
            "(Lorg/kobol_lang/resilience/ResilientCall;)Ljava/lang/Object;",
            true,
        )
    } else {
        val method = if (statement.kind == ResilienceKind.RETRY) "retry" else "timeout"
        context.mv.visitMethodInsn(
            INVOKEINTERFACE,
            "org/kobol_lang/resilience/Resilience",
            method,
            "(Ljava/lang/String;L${resiliencePolicyOwner(statement.kind)};" +
                "Lorg/kobol_lang/resilience/ResilientCall;)Ljava/lang/Object;",
            true,
        )
    }
    context.mv.visitInsn(POP)
}

private fun resiliencePolicyOwner(kind: ResilienceKind): String = when (kind) {
    ResilienceKind.RETRY -> "org/kobol_lang/resilience/RetryPolicy"
    ResilienceKind.TIMEOUT -> "org/kobol_lang/resilience/TimeoutPolicy"
    ResilienceKind.BULKHEAD -> "org/kobol_lang/resilience/BulkheadPolicy"
    ResilienceKind.CIRCUIT_BREAKER -> "org/kobol_lang/resilience/CircuitBreakerPolicy"
}

internal fun AsmEmitter.emitSyntheticResilienceMethod(
    writer: ClassWriter,
    methodName: String,
    owner: String,
    statement: ResilienceBlockStatement,
) {
    val method = writer.visitMethod(
        ACC_PRIVATE or ACC_STATIC or ACC_SYNTHETIC,
        methodName,
        "()Ljava/lang/Object;",
        null,
        null,
    )
    method.visitCode()
    val synthetic = ProcedureDecl(
        methodName,
        emptyList(),
        null,
        statement.body,
        statement.pos,
    )
    emitBlock(MethodContext(method, owner, synthetic), statement.body)
    method.visitInsn(ACONST_NULL)
    method.visitInsn(ARETURN)
    method.visitMaxs(0, 0)
    method.visitEnd()
}
