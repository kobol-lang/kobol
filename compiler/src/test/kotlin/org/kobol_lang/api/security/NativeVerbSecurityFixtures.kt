package org.kobol_lang.api.security

class SecurityPrincipal
class CorsRequest
class CorsDecision
class CorsPolicy {
    fun evaluate(request: CorsRequest): CorsDecision {
        ScopeGuard.lastRequest = request
        return ScopeGuard.corsDecision
    }
}

object ScopeGuard {
    @JvmField var lastPrincipal: SecurityPrincipal? = null
    @JvmField var lastScope: String? = null
    @JvmField var lastRequest: CorsRequest? = null
    val corsDecision = CorsDecision()

    @JvmStatic
    fun requireAll(principal: SecurityPrincipal, vararg required: String) {
        lastPrincipal = principal
        lastScope = required.single()
    }
}
