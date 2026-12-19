package org.kobol_lang.rules

class Facts

class PolicyVersion(val name: String, val version: String) {
    companion object {
        @JvmStatic
        fun of(name: String, version: String) = PolicyVersion(name, version)
    }
}

class RuleRequest(val facts: Facts) {
    companion object {
        @JvmStatic
        fun of(facts: Facts) = RuleRequest(facts)
    }
}

class RuleResult(val policyVersion: PolicyVersion)

interface RuleRuntime {
    fun evaluate(request: RuleRequest): RuleResult

    fun evaluate(expected: PolicyVersion, request: RuleRequest): RuleResult
}

class TestRuleRuntime : RuleRuntime {
    override fun evaluate(request: RuleRequest) =
        RuleResult(PolicyVersion.of("eligibility", "1"))

    override fun evaluate(expected: PolicyVersion, request: RuleRequest) =
        RuleResult(expected)
}
