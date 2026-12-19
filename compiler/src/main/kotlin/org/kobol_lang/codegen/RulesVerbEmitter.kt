package org.kobol_lang.codegen

import org.kobol_lang.parser.ast.EvaluatePolicyStatement
import org.objectweb.asm.Opcodes.*

internal fun AsmEmitter.emitEvaluatePolicy(
    context: AsmEmitter.MethodContext,
    statement: EvaluatePolicyStatement,
) {
    emitExpr(context, statement.runtime)
    context.mv.visitTypeInsn(CHECKCAST, "org/kobol_lang/rules/RuleRuntime")
    context.mv.visitLdcInsn(statement.policyName)
    context.mv.visitLdcInsn(statement.policyVersion)
    context.mv.visitMethodInsn(
        INVOKESTATIC,
        "org/kobol_lang/rules/PolicyVersion",
        "of",
        "(Ljava/lang/String;Ljava/lang/String;)Lorg/kobol_lang/rules/PolicyVersion;",
        false,
    )
    emitExpr(context, statement.facts)
    context.mv.visitTypeInsn(CHECKCAST, "org/kobol_lang/rules/Facts")
    context.mv.visitMethodInsn(
        INVOKESTATIC,
        "org/kobol_lang/rules/RuleRequest",
        "of",
        "(Lorg/kobol_lang/rules/Facts;)Lorg/kobol_lang/rules/RuleRequest;",
        false,
    )
    context.mv.visitMethodInsn(
        INVOKEINTERFACE,
        "org/kobol_lang/rules/RuleRuntime",
        "evaluate",
        "(Lorg/kobol_lang/rules/PolicyVersion;" +
            "Lorg/kobol_lang/rules/RuleRequest;)" +
            "Lorg/kobol_lang/rules/RuleResult;",
        true,
    )
    emitStore(context, statement.giving)
}
