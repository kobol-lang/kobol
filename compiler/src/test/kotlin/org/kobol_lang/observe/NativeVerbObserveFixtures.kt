package org.kobol_lang.observe

class HealthReport
class HealthRegistry {
    fun report(): HealthReport = report

    companion object {
        val report = HealthReport()
    }
}

class AuditEvent

interface AuditSink {
    fun record(event: AuditEvent)
}

class TestAuditSink : AuditSink {
    override fun record(event: AuditEvent) {
        lastEvent = event
    }

    companion object {
        @JvmField var lastEvent: AuditEvent? = null
    }
}
