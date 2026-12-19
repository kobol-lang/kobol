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
        val policyOwner = if (statement.kind == ResilienceKind.RETRY)
            "org/kobol_lang/resilience/RetryPolicy"
        else
            "org/kobol_lang/resilience/TimeoutPolicy"
        context.mv.visitTypeInsn(CHECKCAST, policyOwner)
    } else {
        val policyOwner = if (statement.kind == ResilienceKind.RETRY)
            "org/kobol_lang/resilience/RetryPolicy"
        else
            "org/kobol_lang/resilience/TimeoutPolicy"
        context.mv.visitMethodInsn(
            INVOKESTATIC,
            policyOwner,
            "ofDefaults",
            "()L$policyOwner;",
            false,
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
    val method = if (statement.kind == ResilienceKind.RETRY) "retry" else "timeout"
    val policyOwner = if (statement.kind == ResilienceKind.RETRY)
        "org/kobol_lang/resilience/RetryPolicy"
    else
        "org/kobol_lang/resilience/TimeoutPolicy"
    context.mv.visitMethodInsn(
        INVOKEINTERFACE,
        "org/kobol_lang/resilience/Resilience",
        method,
        "(Ljava/lang/String;L$policyOwner;" +
            "Lorg/kobol_lang/resilience/ResilientCall;)Ljava/lang/Object;",
        true,
    )
    context.mv.visitInsn(POP)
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
