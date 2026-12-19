package org.kobol_lang.messaging

class MessageEnvelope(val destination: String)

fun interface MessagePublisher {
    fun publish(message: MessageEnvelope)
}

class TestMessagePublisher : MessagePublisher {
    companion object {
        @JvmField var published = 0
        @JvmField var destination = ""
    }

    override fun publish(message: MessageEnvelope) {
        published++
        destination = message.destination
    }
}

enum class Acknowledgement { ACK, RETRY, REJECT }

fun interface MessageHandler {
    fun handle(message: MessageEnvelope): Acknowledgement
}

interface MessageConsumer : AutoCloseable {
    fun start(handler: MessageHandler)
    fun isStarted(): Boolean
}

class TestMessageConsumer : MessageConsumer {
    companion object {
        @JvmField var started = false
        @JvmField var acknowledgement = ""
        @JvmField var destination = ""
    }

    init {
        started = false
        acknowledgement = ""
        destination = ""
    }

    override fun start(handler: MessageHandler) {
        started = true
        val message = MessageEnvelope("orders")
        destination = message.destination
        acknowledgement = handler.handle(message).name
    }

    override fun isStarted() = started

    override fun close() {
        started = false
    }
}
