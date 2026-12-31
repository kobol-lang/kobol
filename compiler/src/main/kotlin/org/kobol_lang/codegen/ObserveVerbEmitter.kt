package org.kobol_lang.codegen

import org.kobol_lang.parser.ast.RecordMetricStatement
import org.kobol_lang.parser.ast.CheckHealthStatement
import org.kobol_lang.parser.ast.WriteAuditStatement
import org.kobol_lang.parser.ast.WithOperationStatement
import org.kobol_lang.semantic.KobolType
import org.objectweb.asm.Label
import org.objectweb.asm.Opcodes.*

internal fun AsmEmitter.emitWithOperation(
    context: AsmEmitter.MethodContext,
    statement: WithOperationStatement,
) {
    emitExpr(context, statement.tracer)
    context.mv.visitTypeInsn(CHECKCAST, "org/kobol_lang/observe/Tracer")
    emitExpr(context, statement.name)
    context.mv.visitTypeInsn(CHECKCAST, "java/lang/String")
    context.mv.visitMethodInsn(
        INVOKEINTERFACE,
        "org/kobol_lang/observe/Tracer",
        "startSpan",
        "(Ljava/lang/String;)Lorg/kobol_lang/observe/Span;",
        true,
    )
    val spanSlot = context.allocLocal("__observeSpan", KobolType.JavaObjectType())
    context.mv.visitVarInsn(ASTORE, spanSlot)

    val tryStart = Label()
    val tryEnd = Label()
    val failure = Label()
    val complete = Label()
    context.mv.visitTryCatchBlock(tryStart, tryEnd, failure, "java/lang/Throwable")
    context.mv.visitLabel(tryStart)
    emitBlock(context, statement.body)
    context.mv.visitVarInsn(ALOAD, spanSlot)
    context.mv.visitFieldInsn(
        GETSTATIC,
        "org/kobol_lang/observe/SpanStatus",
        "OK",
        "Lorg/kobol_lang/observe/SpanStatus;",
    )
    context.mv.visitMethodInsn(
        INVOKEINTERFACE,
        "org/kobol_lang/observe/Span",
        "setStatus",
        "(Lorg/kobol_lang/observe/SpanStatus;)V",
        true,
    )
    context.mv.visitVarInsn(ALOAD, spanSlot)
    context.mv.visitMethodInsn(
        INVOKEINTERFACE,
        "org/kobol_lang/observe/Span",
        "end",
        "()V",
        true,
    )
    context.mv.visitLabel(tryEnd)
    context.mv.visitJumpInsn(GOTO, complete)

    context.mv.visitLabel(failure)
    val errorSlot = context.allocLocal("__observeFailure", KobolType.JavaObjectType())
    context.mv.visitVarInsn(ASTORE, errorSlot)
    val cleanupStart = Label()
    val cleanupEnd = Label()
    val cleanupFailure = Label()
    val cleanupComplete = Label()
    context.mv.visitTryCatchBlock(
        cleanupStart,
        cleanupEnd,
        cleanupFailure,
        "java/lang/Throwable",
    )
    context.mv.visitLabel(cleanupStart)
    context.mv.visitVarInsn(ALOAD, spanSlot)
    context.mv.visitFieldInsn(
        GETSTATIC,
        "org/kobol_lang/observe/SpanStatus",
        "ERROR",
        "Lorg/kobol_lang/observe/SpanStatus;",
    )
    context.mv.visitMethodInsn(
        INVOKEINTERFACE,
        "org/kobol_lang/observe/Span",
        "setStatus",
        "(Lorg/kobol_lang/observe/SpanStatus;)V",
        true,
    )
    context.mv.visitVarInsn(ALOAD, spanSlot)
    context.mv.visitVarInsn(ALOAD, errorSlot)
    context.mv.visitMethodInsn(
        INVOKEINTERFACE,
        "org/kobol_lang/observe/Span",
        "recordException",
        "(Ljava/lang/Throwable;)V",
        true,
    )
    context.mv.visitVarInsn(ALOAD, spanSlot)
    context.mv.visitMethodInsn(
        INVOKEINTERFACE,
        "org/kobol_lang/observe/Span",
        "end",
        "()V",
        true,
    )
    context.mv.visitLabel(cleanupEnd)
    context.mv.visitJumpInsn(GOTO, cleanupComplete)
    context.mv.visitLabel(cleanupFailure)
    val telemetryErrorSlot =
        context.allocLocal("__observeTelemetryFailure", KobolType.JavaObjectType())
    context.mv.visitVarInsn(ASTORE, telemetryErrorSlot)
    context.mv.visitVarInsn(ALOAD, errorSlot)
    context.mv.visitVarInsn(ALOAD, telemetryErrorSlot)
    context.mv.visitMethodInsn(
        INVOKEVIRTUAL,
        "java/lang/Throwable",
        "addSuppressed",
        "(Ljava/lang/Throwable;)V",
        false,
    )
    context.mv.visitLabel(cleanupComplete)
    context.mv.visitVarInsn(ALOAD, errorSlot)
    context.mv.visitInsn(ATHROW)
    context.mv.visitLabel(complete)
}

internal fun AsmEmitter.emitRecordMetric(
    context: AsmEmitter.MethodContext,
    statement: RecordMetricStatement,
) {
    emitExpr(context, statement.meter)
    context.mv.visitTypeInsn(CHECKCAST, "org/kobol_lang/observe/Meter")
    emitExpr(context, statement.name)
    context.mv.visitTypeInsn(CHECKCAST, "java/lang/String")
    emitExpr(context, statement.description)
    context.mv.visitTypeInsn(CHECKCAST, "java/lang/String")
    context.mv.visitMethodInsn(
        INVOKEINTERFACE,
        "org/kobol_lang/observe/Meter",
        "counter",
        "(Ljava/lang/String;Ljava/lang/String;)Lorg/kobol_lang/observe/Counter;",
        true,
    )
    emitExpr(context, statement.value)
    context.mv.visitMethodInsn(
        INVOKEINTERFACE,
        "org/kobol_lang/observe/Counter",
        "add",
        "(J)V",
        true,
    )
}

internal fun AsmEmitter.emitCheckHealth(
    context: AsmEmitter.MethodContext,
    statement: CheckHealthStatement,
) {
    emitExpr(context, statement.registry)
    context.mv.visitTypeInsn(CHECKCAST, "org/kobol_lang/observe/HealthRegistry")
    context.mv.visitMethodInsn(
        INVOKEVIRTUAL,
        "org/kobol_lang/observe/HealthRegistry",
        "report",
        "()Lorg/kobol_lang/observe/HealthReport;",
        false,
    )
    emitStore(context, statement.giving)
}

internal fun AsmEmitter.emitWriteAudit(
    context: AsmEmitter.MethodContext,
    statement: WriteAuditStatement,
) {
    emitExpr(context, statement.sink)
    context.mv.visitTypeInsn(CHECKCAST, "org/kobol_lang/observe/AuditSink")
    emitExpr(context, statement.event)
    context.mv.visitTypeInsn(CHECKCAST, "org/kobol_lang/observe/AuditEvent")
    context.mv.visitMethodInsn(
        INVOKEINTERFACE,
        "org/kobol_lang/observe/AuditSink",
        "record",
        "(Lorg/kobol_lang/observe/AuditEvent;)V",
        true,
    )
}
