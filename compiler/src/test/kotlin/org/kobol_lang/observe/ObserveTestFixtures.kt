package org.kobol_lang.observe

class TestTracer : Tracer {
    fun fail() {
        throw IllegalStateException("operation failed")
    }

    fun armCleanupFailure() {
        failCleanup = true
    }

    companion object {
        @JvmField var lastName = ""
        @JvmField var lastStatus: SpanStatus = SpanStatus.UNSET
        @JvmField var ended = false
        @JvmField var failures = 0
        @JvmField var failCleanup = false
    }

    override fun startSpan(name: String): Span {
        lastName = name
        lastStatus = SpanStatus.UNSET
        ended = false
        failures = 0
        failCleanup = false
        return TestSpan()
    }

    override fun startSpan(name: String, kind: SpanKind) = startSpan(name)

    private class TestSpan : Span {
        override fun setAttribute(key: String, value: String) = Unit
        override fun setStatus(status: SpanStatus) {
            lastStatus = status
        }
        override fun recordException(error: Throwable) {
            failures++
        }
        override fun addEvent(name: String) = Unit
        override fun end() {
            ended = true
            if (failCleanup) {
                throw IllegalStateException("telemetry cleanup failed")
            }
        }
    }
}

class TestMeter : Meter {
    companion object {
        @JvmField var lastName = ""
        @JvmField var lastDescription = ""
        @JvmField var total = 0L
    }

    override fun counter(name: String, description: String): Counter {
        lastName = name
        lastDescription = description
        return Counter { delta ->
            total += delta
        }
    }

    override fun histogram(name: String, description: String) = Histogram { }
}

interface Tracer {
    fun startSpan(name: String): Span
    fun startSpan(name: String, kind: SpanKind): Span
}

enum class SpanKind { INTERNAL }

enum class SpanStatus { UNSET, OK, ERROR }

interface Span {
    fun setAttribute(key: String, value: String)
    fun setStatus(status: SpanStatus)
    fun recordException(error: Throwable)
    fun addEvent(name: String)
    fun end()
}

interface Meter {
    fun counter(name: String, description: String): Counter
    fun histogram(name: String, description: String): Histogram
}

fun interface Counter {
    fun add(delta: Long)
}

fun interface Histogram {
    fun record(value: Long)
}
