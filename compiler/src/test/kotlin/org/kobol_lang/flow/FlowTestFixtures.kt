package org.kobol_lang.flow

object KobolFlow {
    @JvmStatic
    fun flow(name: String): FlowBuilder = FlowBuilder(name)
}

class FlowBuilder(private val name: String) {
    private var initial: String? = null
    private val states = linkedSetOf<String>()
    private val finalStates = linkedSetOf<String>()
    private val transitions = mutableListOf<Triple<String, String, String>>()

    fun initial(state: String): FlowBuilder {
        initial = state
        states.add(state)
        return this
    }

    fun state(state: String): FlowBuilder {
        states.add(state)
        return this
    }

    fun finalState(state: String): FlowBuilder {
        states.add(state)
        finalStates.add(state)
        return this
    }

    fun on(source: String, event: String, target: String): FlowBuilder {
        transitions.add(Triple(source, event, target))
        return this
    }

    fun build(): FlowDefinition = FlowDefinition(
        name,
        checkNotNull(initial),
        states.toList(),
        finalStates.toList(),
        transitions.toList(),
    )
}

data class FlowDefinition(
    val name: String,
    val initialState: String,
    val states: List<String>,
    val finalStates: List<String>,
    val transitions: List<Triple<String, String, String>>,
)

interface FlowRuntime {
    fun start(definition: FlowDefinition)
    fun send(event: String): Boolean
    fun currentState(): String
}

class LocalFlowRuntime : FlowRuntime {
    private var definition: FlowDefinition? = null
    private var current = ""

    override fun start(definition: FlowDefinition) {
        this.definition = definition
        current = definition.initialState
    }

    override fun send(event: String): Boolean {
        val transition = definition?.transitions?.singleOrNull {
            it.first == current && it.second == event
        } ?: return false
        current = transition.third
        return true
    }

    override fun currentState(): String = current
}

fun interface JobHandler {
    @Throws(Exception::class)
    fun execute(context: JobContext)
}

data class JobContext(val jobName: String)

class JobDefinition(val name: String, val handler: JobHandler)

interface JobRuntime {
    fun submit(definition: JobDefinition)
    fun schedule(definition: JobDefinition, schedule: String)
}

class LocalJobRuntime : JobRuntime {
    var lastSchedule: String = ""

    override fun submit(definition: JobDefinition) {
        definition.handler.execute(JobContext(definition.name))
    }

    override fun schedule(definition: JobDefinition, schedule: String) {
        lastSchedule = schedule
    }
}

fun interface WorkflowHandler {
    @Throws(Exception::class)
    fun execute(context: WorkflowContext, step: String): WorkflowDecision
}

data class WorkflowContext(
    val workflowName: String,
    val executionId: String,
    val input: Map<String, String>,
) {
    fun value(key: String, fallback: String): String = input[key] ?: fallback
}

class WorkflowDefinition(
    val name: String,
    val initialStep: String,
    val handler: WorkflowHandler,
)

class WorkflowDecision private constructor(
    val kind: Kind,
    val value: String,
) {
    enum class Kind { WAIT }

    companion object {
        @JvmStatic
        fun waitFor(event: String): WorkflowDecision =
            WorkflowDecision(Kind.WAIT, event)
    }
}
