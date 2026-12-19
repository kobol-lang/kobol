package org.kobol_lang.codegen

import org.kobol_lang.parser.ast.*
import org.kobol_lang.semantic.KobolType
import org.objectweb.asm.*
import org.objectweb.asm.Opcodes.*

internal fun AsmEmitter.emitTransaction(
    context: AsmEmitter.MethodContext,
    statement: TransactionStatement,
) {
    val methodName = "__transaction_${pendingTransactionMethods.size}"
    val captures = context.localValues()
    pendingTransactionMethods.add(
        AsmEmitter.TransactionCallback(methodName, context.owner, statement, captures),
    )
    val captureDescriptors = captures.joinToString("") { capture ->
        jvmDescriptor(capture.type)
    }
    val unitDescriptor = "Lorg/kobol_lang/data/UnitOfWork;"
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
    context.mv.visitTypeInsn(CHECKCAST, "org/kobol_lang/data/TransactionRuntime")
    context.mv.visitMethodInsn(
        INVOKESTATIC,
        "org/kobol_lang/data/TransactionOptions",
        "defaults",
        "()Lorg/kobol_lang/data/TransactionOptions;",
        false,
    )
    captures.forEach { capture ->
        loadLocal(context.mv, capture.type, capture.slot)
    }
    context.mv.visitInvokeDynamicInsn(
        "execute",
        "($captureDescriptors)Lorg/kobol_lang/data/TransactionWork;",
        metafactory,
        Type.getType("(Lorg/kobol_lang/data/UnitOfWork;)Ljava/lang/Object;"),
        Handle(
            H_INVOKESTATIC,
            context.owner,
            methodName,
            "($captureDescriptors$unitDescriptor)Ljava/lang/Object;",
            false,
        ),
        Type.getType("(Lorg/kobol_lang/data/UnitOfWork;)Ljava/lang/Object;"),
    )
    context.mv.visitMethodInsn(
        INVOKEINTERFACE,
        "org/kobol_lang/data/TransactionRuntime",
        "execute",
        "(Lorg/kobol_lang/data/TransactionOptions;" +
            "Lorg/kobol_lang/data/TransactionWork;)Ljava/lang/Object;",
        true,
    )
    context.mv.visitInsn(POP)
}

internal fun AsmEmitter.emitPublishMessage(
    context: AsmEmitter.MethodContext,
    statement: PublishMessageStatement,
) {
    emitExpr(context, statement.publisher)
    context.mv.visitTypeInsn(CHECKCAST, "org/kobol_lang/messaging/MessagePublisher")
    emitExpr(context, statement.message)
    context.mv.visitTypeInsn(CHECKCAST, "org/kobol_lang/messaging/MessageEnvelope")
    context.mv.visitMethodInsn(
        INVOKEINTERFACE,
        "org/kobol_lang/messaging/MessagePublisher",
        "publish",
        "(Lorg/kobol_lang/messaging/MessageEnvelope;)V",
        true,
    )
}

internal fun AsmEmitter.emitConsumeMessage(
    context: AsmEmitter.MethodContext,
    statement: ConsumeMessageStatement,
) {
    val methodName = "__consumer_${pendingConsumerMethods.size}"
    val captures = context.localValues()
    pendingConsumerMethods.add(
        AsmEmitter.ConsumerCallback(methodName, context.owner, statement, captures),
    )
    val captureDescriptors = captures.joinToString("") { jvmDescriptor(it.type) }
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
    emitExpr(context, statement.consumer)
    context.mv.visitTypeInsn(CHECKCAST, "org/kobol_lang/messaging/MessageConsumer")
    captures.forEach { capture ->
        loadLocal(context.mv, capture.type, capture.slot)
    }
    context.mv.visitInvokeDynamicInsn(
        "handle",
        "($captureDescriptors)Lorg/kobol_lang/messaging/MessageHandler;",
        metafactory,
        Type.getType(
            "($captureDescriptors" +
                "Lorg/kobol_lang/messaging/MessageEnvelope;)" +
                "Lorg/kobol_lang/messaging/Acknowledgement;",
        ),
        Handle(
            H_INVOKESTATIC,
            context.owner,
            methodName,
            "(Lorg/kobol_lang/messaging/MessageEnvelope;)" +
                "Lorg/kobol_lang/messaging/Acknowledgement;",
            false,
        ),
        Type.getType(
            "(Lorg/kobol_lang/messaging/MessageEnvelope;)" +
                "Lorg/kobol_lang/messaging/Acknowledgement;",
        ),
    )
    context.mv.visitMethodInsn(
        INVOKEINTERFACE,
        "org/kobol_lang/messaging/MessageConsumer",
        "start",
        "(Lorg/kobol_lang/messaging/MessageHandler;)V",
        true,
    )
}

internal fun AsmEmitter.emitSyntheticConsumerMethod(
    writer: ClassWriter,
    methodName: String,
    owner: String,
    statement: ConsumeMessageStatement,
    captures: List<LocalVar>,
) {
    val captureDescriptors = captures.joinToString("") { jvmDescriptor(it.type) }
    val method = writer.visitMethod(
        ACC_PRIVATE or ACC_STATIC or ACC_SYNTHETIC,
        methodName,
        "($captureDescriptors" +
            "Lorg/kobol_lang/messaging/MessageEnvelope;)" +
            "Lorg/kobol_lang/messaging/Acknowledgement;",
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
    val context = MethodContext(method, owner, synthetic)
    var slot = 0
    captures.forEach { capture ->
        context.defineLocal(capture.name, capture.type, slot)
        slot += if (capture.type is KobolType.IntegerType) 2 else 1
    }
    context.defineLocal(
        statement.messageName,
        KobolType.JavaObjectType("org.kobol_lang.messaging.MessageEnvelope"),
        slot,
    )
    emitBlock(context, statement.body)
    if (statement.body.lastOrNull() !is RetryMessageStatement &&
        statement.body.lastOrNull() !is RejectMessageStatement
    ) {
        emitAcknowledgement(method, "ACK")
    }
    method.visitMaxs(0, 0)
    method.visitEnd()
}

internal fun emitAcknowledgement(method: MethodVisitor, decision: String) {
    method.visitFieldInsn(
        GETSTATIC,
        "org/kobol_lang/messaging/Acknowledgement",
        decision,
        "Lorg/kobol_lang/messaging/Acknowledgement;",
    )
    method.visitInsn(ARETURN)
}

internal fun emitRetryMessage(context: AsmEmitter.MethodContext) {
    emitAcknowledgement(context.mv, "RETRY")
}

internal fun emitRejectMessage(context: AsmEmitter.MethodContext) {
    emitAcknowledgement(context.mv, "REJECT")
}

internal fun AsmEmitter.emitSyntheticTransactionMethod(
    writer: ClassWriter,
    methodName: String,
    owner: String,
    statement: TransactionStatement,
    captures: List<LocalVar>,
) {
    val captureDescriptors = captures.joinToString("") { jvmDescriptor(it.type) }
    val method = writer.visitMethod(
        ACC_PRIVATE or ACC_STATIC or ACC_SYNTHETIC,
        methodName,
        "(${captureDescriptors}Lorg/kobol_lang/data/UnitOfWork;)Ljava/lang/Object;",
        null,
        null,
    )
    method.visitCode()
    val unitName = statement.unitName ?: "__unit"
    val synthetic = ProcedureDecl(
        methodName,
        emptyList(),
        null,
        statement.body,
        statement.pos,
    )
    val context = MethodContext(method, owner, synthetic)
    var slot = 0
    captures.forEach { capture ->
        context.defineLocal(capture.name, capture.type, slot)
        slot += if (capture.type is KobolType.IntegerType) 2 else 1
    }
    context.defineLocal(
        unitName,
        KobolType.JavaObjectType("org.kobol_lang.data.UnitOfWork"),
        slot,
    )
    emitBlock(context, statement.body)
    method.visitInsn(ACONST_NULL)
    method.visitInsn(ARETURN)
    method.visitMaxs(0, 0)
    method.visitEnd()
}
