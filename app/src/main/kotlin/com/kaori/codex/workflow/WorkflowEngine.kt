package com.kaori.codex.workflow

import com.kaori.codex.protocol.CodexErrorCode
import com.kaori.codex.protocol.CodexJson
import org.json.JSONArray
import org.json.JSONObject
import java.util.concurrent.CancellationException
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.ExecutionException
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import java.util.concurrent.Future
import java.util.concurrent.FutureTask
import java.util.concurrent.TimeUnit
import java.util.concurrent.TimeoutException
import java.util.concurrent.atomic.AtomicInteger

/** Abstraction over registered tools so the workflow engine is independent from LLM/network code. */
interface WorkflowToolInvoker {
    fun invoke(tool: String, args: Map<String, String>, timeoutMs: Long?): JSONObject
    fun isRetrySafe(tool: String): Boolean = true
}

class WorkflowCancelledException : RuntimeException("Workflow run was cancelled")
class WorkflowTimeoutException(message: String) : RuntimeException(message)

class WorkflowStepFailure(
    val code: String,
    message: String,
    val response: JSONObject? = null,
) : RuntimeException(message)

/** Live run state with cooperative pause, resume, cancellation, timeout and structured snapshots. */
class WorkflowRunState(
    val runId: String,
    val workflowId: String?,
    val workflowName: String,
    val maxDurationMs: Long,
    initialVariables: Map<String, Any?>,
) {
    val variables: MutableMap<String, Any?> = ConcurrentHashMap<String, Any?>().apply {
        putAll(initialVariables)
    }
    val steps: MutableMap<String, Any?> = ConcurrentHashMap<String, Any?>()

    private val monitor = Object()
    private val results = ArrayList<JSONObject>()
    private var status: String = "queued"
    private var error: String? = null
    private var errorCode: String? = null
    private val startedAt: Long = System.currentTimeMillis()
    private var finishedAt: Long? = null
    private var pauseRequested = false
    private var cancelled = false
    private var currentStep: String? = null
    private var executedSteps = 0
    private var plannedSteps = 0
    @Volatile var currentFuture: Future<*>? = null

    val deadlineAt: Long = startedAt + maxDurationMs

    fun statusName(): String = synchronized(monitor) { status }

    fun isCancelRequested(): Boolean = synchronized(monitor) { cancelled }

    fun isTerminal(): Boolean = synchronized(monitor) {
        status in setOf("completed", "failed", "cancelled", "timeout")
    }

    fun markRunning() = synchronized(monitor) {
        if (status == "queued" || status == "paused") {
            status = "running"
            monitor.notifyAll()
        }
    }

    fun setPlannedSteps(count: Int) = synchronized(monitor) {
        plannedSteps = count
    }

    fun setCurrentStep(label: String) = synchronized(monitor) {
        currentStep = label
    }

    fun incrementExecutedSteps() = synchronized(monitor) {
        executedSteps++
    }

    fun appendResult(result: JSONObject) = synchronized(monitor) {
        if (results.size >= MAX_STORED_RESULTS) {
            // Keep memory bounded while preserving a truthful count in metadata.
            results.removeAt(0)
            droppedResults++
        }
        results += JSONObject(result.toString())
        monitor.notifyAll()
    }

    fun requestPause(): Boolean = synchronized(monitor) {
        if (status == "running") {
            pauseRequested = true
            monitor.notifyAll()
            true
        } else {
            false
        }
    }

    fun requestResume(): Boolean = synchronized(monitor) {
        if (status == "paused" || pauseRequested) {
            pauseRequested = false
            if (status == "paused") status = "running"
            monitor.notifyAll()
            true
        } else {
            false
        }
    }

    fun requestCancel(): Boolean = synchronized(monitor) {
        if (isTerminalLocked()) return false
        cancelled = true
        pauseRequested = false
        monitor.notifyAll()
        currentFuture?.cancel(true)
        true
    }

    fun checkControl() {
        synchronized(monitor) {
            if (cancelled) throw WorkflowCancelledException()
            if (System.currentTimeMillis() > deadlineAt) {
                throw WorkflowTimeoutException("Workflow exceeded maxDurationMs=$maxDurationMs")
            }
            if (pauseRequested) {
                status = "paused"
                monitor.notifyAll()
                while (pauseRequested && !cancelled) {
                    if (System.currentTimeMillis() > deadlineAt) {
                        throw WorkflowTimeoutException("Workflow exceeded maxDurationMs=$maxDurationMs")
                    }
                    monitor.wait(200L)
                }
                if (cancelled) throw WorkflowCancelledException()
                if (status == "paused") {
                    status = "running"
                    monitor.notifyAll()
                }
            }
        }
    }

    fun remainingMs(): Long = deadlineAt - System.currentTimeMillis()

    fun waitForTerminal(timeoutMs: Long): Boolean {
        val deadline = System.currentTimeMillis() + timeoutMs.coerceAtLeast(0L)
        synchronized(monitor) {
            while (!isTerminalLocked()) {
                val remaining = deadline - System.currentTimeMillis()
                if (remaining <= 0L) return false
                monitor.wait(minOf(remaining, 500L))
            }
            return true
        }
    }

    fun finish(finalStatus: String, message: String? = null, code: String? = null) = synchronized(monitor) {
        if (isTerminalLocked()) return
        status = finalStatus
        error = message
        errorCode = code
        finishedAt = System.currentTimeMillis()
        currentStep = null
        pauseRequested = false
        monitor.notifyAll()
    }

    fun snapshot(includeResults: Boolean): JSONObject = synchronized(monitor) {
        val result = JSONObject()
            .put("ok", true)
            .put("runId", runId)
            .put("workflowId", workflowId ?: JSONObject.NULL)
            .put("workflowName", workflowName)
            .put("status", status)
            .put("running", status in setOf("queued", "running", "paused"))
            .put("pauseRequested", pauseRequested)
            .put("cancelRequested", cancelled)
            .put("startedAt", startedAt)
            .put("finishedAt", finishedAt ?: JSONObject.NULL)
            .put("maxDurationMs", maxDurationMs)
            .put("executedSteps", executedSteps)
            .put("plannedSteps", plannedSteps)
            .put("currentStep", currentStep ?: JSONObject.NULL)
            .put("error", error ?: JSONObject.NULL)
            .put("errorCode", errorCode ?: JSONObject.NULL)
            .put("resultCount", results.size)
            .put("droppedResultCount", droppedResults)
            .put("resultsTruncated", droppedResults > 0)
        val variableJson = JSONObject()
        variables.forEach { (key, value) ->
            if (key == "workflow" || key == "steps") return@forEach
            variableJson.put(key, CodexJson.wrap(value))
        }
        result.put("variables", variableJson)
        if (includeResults) {
            result.put("results", JSONArray(results.map { JSONObject(it.toString()) }))
            val stepsJson = JSONObject()
            steps.forEach { (key, value) -> stepsJson.put(key, CodexJson.wrap(value)) }
            result.put("steps", stepsJson)
        }
        result
    }

    private fun isTerminalLocked(): Boolean =
        status in setOf("completed", "failed", "cancelled", "timeout")

    private var droppedResults = 0

    companion object {
        private const val MAX_STORED_RESULTS = 1000
    }
}

/** Executes parsed workflow definitions without network or LLM dependencies. */
object WorkflowEngine {
    private const val MAX_EXECUTED_STEPS = 1000
    private const val MAX_LOOP_ITERATIONS = 100
    private val stepExecutor: ExecutorService by lazy {
        Executors.newCachedThreadPool { runnable ->
            Thread(runnable, "CodexWorkflowStep-${stepCounter.incrementAndGet()}").apply {
                isDaemon = true
            }
        }
    }
    private val stepCounter = AtomicInteger()

    fun execute(
        definition: WorkflowDefinition,
        run: WorkflowRunState,
        invoker: WorkflowToolInvoker,
    ) {
        val environment = run.variables
        environment["workflow"] = mapOf(
            "name" to definition.name,
            "id" to (definition.id ?: ""),
            "version" to definition.version,
            "description" to (definition.description ?: ""),
        )
        environment["steps"] = run.steps
        definition.variables.forEach { (key, value) ->
            if (!environment.containsKey(key)) environment[key] = value
        }
        run.setPlannedSteps(countSteps(definition.steps))
        run.markRunning()
        val execution = ExecutionState(run, invoker, environment)
        try {
            execution.executeSteps(definition.steps, 0, "steps")
            run.finish("completed")
        } catch (_: WorkflowCancelledException) {
            run.finish("cancelled", "Workflow was cancelled", CodexErrorCode.CANCELLED.wire)
        } catch (exception: WorkflowTimeoutException) {
            run.finish("timeout", exception.message ?: "Workflow timed out", CodexErrorCode.TIMEOUT.wire)
        } catch (failure: WorkflowStepFailure) {
            run.finish("failed", failure.message ?: "Workflow step failed", failure.code)
        } catch (exception: InterruptedException) {
            Thread.currentThread().interrupt()
            run.finish("cancelled", "Workflow thread was interrupted", CodexErrorCode.CANCELLED.wire)
        } catch (exception: Exception) {
            run.finish(
                "failed",
                exception.message ?: exception.javaClass.simpleName,
                CodexErrorCode.WORKFLOW_ERROR.wire,
            )
        }
    }

    private fun countSteps(steps: List<WorkflowStep>): Int {
        var count = 0
        for (step in steps) {
            count++
            when (step) {
                is IfStep -> count += countSteps(step.thenSteps) + countSteps(step.elseSteps)
                is RepeatStep -> count += countSteps(step.steps)
                is ForEachStep -> count += countSteps(step.steps)
                else -> Unit
            }
        }
        return count
    }

    private class ExecutionState(
        private val run: WorkflowRunState,
        private val invoker: WorkflowToolInvoker,
        private val environment: MutableMap<String, Any?>,
    ) {
        private var executedSteps = 0

        fun executeSteps(steps: List<WorkflowStep>, loopDepth: Int, path: String): FlowSignal {
            for ((index, step) in steps.withIndex()) {
                run.checkControl()
                val label = step.meta.id ?: "$path[$index]"
                run.setCurrentStep(label)
                if (step.meta.condition != null) {
                    val condition = evaluateCondition(step.meta.condition, loopDepth)
                    if (!condition) {
                        run.incrementExecutedSteps()
                        run.appendResult(JSONObject()
                            .put("stepId", step.meta.id ?: JSONObject.NULL)
                            .put("label", label)
                            .put("status", "skipped")
                            .put("ok", true)
                            .put("reason", "when condition was false"))
                        continue
                    }
                }
                val signal = executeStepWithHandling(step, loopDepth, label)
                if (signal != FlowSignal.NORMAL) return signal
            }
            return FlowSignal.NORMAL
        }

        private fun executeStepWithHandling(step: WorkflowStep, loopDepth: Int, label: String): FlowSignal {
            return try {
                executeStep(step, loopDepth, label)
            } catch (failure: WorkflowStepFailure) {
                val errorResult = JSONObject()
                    .put("stepId", step.meta.id ?: JSONObject.NULL)
                    .put("label", label)
                    .put("status", "failed")
                    .put("ok", false)
                    .put("error", failure.message ?: "Step failed")
                    .put("errorCode", failure.code)
                    .apply { failure.response?.let { put("response", it) } }
                run.appendResult(errorResult)
                when (step.meta.onError) {
                    "continue" -> {
                        run.incrementExecutedSteps()
                        FlowSignal.NORMAL
                    }
                    "break" -> FlowSignal.BREAK
                    else -> {
                        run.incrementExecutedSteps()
                        throw failure
                    }
                }
            }
        }

        private fun executeStep(step: WorkflowStep, loopDepth: Int, label: String): FlowSignal {
            executedSteps++
            if (executedSteps > MAX_EXECUTED_STEPS) {
                throw WorkflowStepFailure(
                    CodexErrorCode.LIMIT_EXCEEDED.wire,
                    "Workflow exceeded $MAX_EXECUTED_STEPS executed steps",
                )
            }
            return when (step) {
                is ToolStep -> executeTool(step, label)
                is IfStep -> {
                    val condition = evaluateCondition(step.condition, loopDepth)
                    val branch = if (condition) step.thenSteps else step.elseSteps
                    val branchName = if (condition) "then" else "else"
                    run.incrementExecutedSteps()
                    val signal = executeSteps(branch, loopDepth, "$label.$branchName")
                    run.appendResult(JSONObject()
                        .put("stepId", step.meta.id ?: JSONObject.NULL)
                        .put("label", label)
                        .put("status", "ok")
                        .put("ok", true)
                        .put("branch", branchName))
                    signal
                }
                is RepeatStep -> {
                    val rawCount = WorkflowExpression.resolve(step.count, environment)
                    val count = when (rawCount) {
                        is Number -> rawCount.toInt()
                        is String -> rawCount.trim().toIntOrNull()
                        else -> null
                    } ?: throw WorkflowStepFailure(
                        CodexErrorCode.INVALID_ARGUMENT.wire,
                        "repeat count is not an integer: ${rawCount ?: "null"}",
                    )
                    if (count < 0 || count > MAX_LOOP_ITERATIONS) {
                        throw WorkflowStepFailure(
                            CodexErrorCode.LIMIT_EXCEEDED.wire,
                            "repeat count $count is outside allowed range 0..$MAX_LOOP_ITERATIONS",
                        )
                    }
                    var completedIterations = 0
                    var signal = FlowSignal.NORMAL
                    for (iteration in 1..count) {
                        run.checkControl()
                        environment["iteration"] = iteration
                        val iterationSignal = executeSteps(step.steps, loopDepth + 1, "$label.repeat")
                        if (iterationSignal == FlowSignal.BREAK) {
                            signal = FlowSignal.NORMAL
                            break
                        }
                        completedIterations = iteration
                    }
                    run.incrementExecutedSteps()
                    run.appendResult(JSONObject()
                        .put("stepId", step.meta.id ?: JSONObject.NULL)
                        .put("label", label)
                        .put("status", "ok")
                        .put("ok", true)
                        .put("iterations", completedIterations)
                        .put("requestedIterations", count))
                    signal
                }
                is ForEachStep -> {
                    val resolved = WorkflowExpression.resolve(step.items, environment)
                    val items = toItemList(resolved)
                    if (items.size > MAX_LOOP_ITERATIONS) {
                        throw WorkflowStepFailure(
                            CodexErrorCode.LIMIT_EXCEEDED.wire,
                            "forEach list has ${items.size} items; maximum is $MAX_LOOP_ITERATIONS",
                        )
                    }
                    var completed = 0
                    for ((index, item) in items.withIndex()) {
                        run.checkControl()
                        environment[step.itemName] = item
                        environment["itemIndex"] = index
                        environment["iteration"] = index + 1
                        val signal = executeSteps(step.steps, loopDepth + 1, "$label.forEach")
                        if (signal == FlowSignal.BREAK) break
                        completed++
                    }
                    run.incrementExecutedSteps()
                    run.appendResult(JSONObject()
                        .put("stepId", step.meta.id ?: JSONObject.NULL)
                        .put("label", label)
                        .put("status", "ok")
                        .put("ok", true)
                        .put("iterations", completed)
                        .put("itemCount", items.size))
                    FlowSignal.NORMAL
                }
                is SetStep -> {
                    val value = WorkflowExpression.resolve(step.value, environment)
                    environment[step.variable] = value
                    run.incrementExecutedSteps()
                    run.appendResult(JSONObject()
                        .put("stepId", step.meta.id ?: JSONObject.NULL)
                        .put("label", label)
                        .put("status", "ok")
                        .put("ok", true)
                        .put("variable", step.variable)
                        .put("value", CodexJson.wrap(value)))
                    FlowSignal.NORMAL
                }
                is AssertStep -> {
                    evaluateAssertion(step.spec, loopDepth)
                    run.incrementExecutedSteps()
                    run.appendResult(JSONObject()
                        .put("stepId", step.meta.id ?: JSONObject.NULL)
                        .put("label", label)
                        .put("status", "ok")
                        .put("ok", true)
                        .put("assertion", "passed"))
                    FlowSignal.NORMAL
                }
                is ControlStep -> when (step.kind) {
                    "break" -> FlowSignal.BREAK
                    "continue" -> FlowSignal.CONTINUE
                    "sleep" -> {
                        val deadline = System.currentTimeMillis() + step.sleepMs.coerceIn(0L, 60_000L)
                        while (System.currentTimeMillis() < deadline) {
                            run.checkControl()
                            val remaining = deadline - System.currentTimeMillis()
                            if (remaining <= 0) break
                            try {
                                Thread.sleep(minOf(remaining, 100L))
                            } catch (_: InterruptedException) {
                                Thread.currentThread().interrupt()
                                throw WorkflowCancelledException()
                            }
                        }
                        run.incrementExecutedSteps()
                        run.appendResult(JSONObject()
                            .put("stepId", step.meta.id ?: JSONObject.NULL)
                            .put("label", label)
                            .put("status", "ok")
                            .put("ok", true)
                            .put("sleptMs", step.sleepMs))
                        FlowSignal.NORMAL
                    }
                    else -> {
                        run.incrementExecutedSteps()
                        run.appendResult(JSONObject()
                            .put("stepId", step.meta.id ?: JSONObject.NULL)
                            .put("label", label)
                            .put("status", "ok")
                            .put("ok", true))
                        FlowSignal.NORMAL
                    }
                }
            }
        }

        private fun executeTool(step: ToolStep, label: String): FlowSignal {
            val args = try {
                WorkflowExpression.resolveToolArgs(step.args, environment)
            } catch (exception: WorkflowExpressionException) {
                throw WorkflowStepFailure(CodexErrorCode.INVALID_ARGUMENT.wire, exception.message ?: "Variable resolution failed")
            }
            if (step.meta.retries > 0 && !invoker.isRetrySafe(step.tool)) {
                throw WorkflowStepFailure(
                    CodexErrorCode.INVALID_ARGUMENT.wire,
                    "Automatic retries are not allowed for mutating or non-idempotent tool ${step.tool}",
                )
            }
            val attempts = step.meta.retries.coerceIn(0, 10) + 1
            var lastFailure: WorkflowStepFailure? = null
            for (attempt in 1..attempts) {
                run.checkControl()
                val started = System.currentTimeMillis()
                val response = try {
                    invokeWithTimeout(step.tool, args, step.meta.timeoutMs)
                } catch (failure: WorkflowStepFailure) {
                    lastFailure = failure
                    null
                }
                val duration = System.currentTimeMillis() - started
                if (response != null && response.optBoolean("ok")) {
                    run.incrementExecutedSteps()
                    val record = JSONObject()
                        .put("stepId", step.meta.id ?: JSONObject.NULL)
                        .put("label", label)
                        .put("tool", step.tool)
                        .put("status", "ok")
                        .put("ok", true)
                        .put("attempt", attempt)
                        .put("durationMs", duration)
                        .put("response", response)
                    run.appendResult(record)
                    step.meta.save?.let { name ->
                        environment[name] = CodexJson.toMap(response)
                    }
                    step.meta.id?.let { id ->
                        run.steps[id] = mapOf(
                            "ok" to true,
                            "status" to "ok",
                            "tool" to step.tool,
                            "attempt" to attempt,
                            "durationMs" to duration,
                            "response" to CodexJson.toMap(response),
                        )
                    }
                    return FlowSignal.NORMAL
                }
                val failure = if (response != null) {
                    WorkflowStepFailure(
                        response.optString("errorCode").takeIf { it.isNotBlank() }
                            ?: CodexErrorCode.WORKFLOW_ERROR.wire,
                        response.optString("error").ifBlank { "Tool ${step.tool} returned ok=false" },
                        response,
                    )
                } else {
                    lastFailure ?: WorkflowStepFailure(CodexErrorCode.WORKFLOW_ERROR.wire, "Step failed")
                }
                lastFailure = failure
                if (attempt < attempts) {
                    if (!invoker.isRetrySafe(step.tool)) {
                        throw WorkflowStepFailure(
                            CodexErrorCode.INVALID_ARGUMENT.wire,
                            "Refusing automatic retry for non-idempotent tool ${step.tool}",
                        )
                    }
                    if (step.meta.retryDelayMs > 0) {
                        val delayEnd = System.currentTimeMillis() + step.meta.retryDelayMs
                        while (System.currentTimeMillis() < delayEnd) {
                            run.checkControl()
                            try {
                                Thread.sleep(minOf(100L, delayEnd - System.currentTimeMillis()).coerceAtLeast(1L))
                            } catch (_: InterruptedException) {
                                Thread.currentThread().interrupt()
                                throw WorkflowCancelledException()
                            }
                        }
                    }
                }
            }
            throw lastFailure ?: WorkflowStepFailure(CodexErrorCode.WORKFLOW_ERROR.wire, "Step failed")
        }

        private fun invokeWithTimeout(tool: String, args: Map<String, String>, timeoutMs: Long?): JSONObject {
            val remaining = run.remainingMs()
            if (remaining <= 0) throw WorkflowTimeoutException("Workflow exceeded maxDurationMs")
            val waitMs = timeoutMs?.coerceIn(100L, 300_000L)?.let { minOf(it, remaining) } ?: remaining
            val task = FutureTask { invoker.invoke(tool, args, timeoutMs) }
            run.currentFuture = task
            stepExecutor.execute(task)
            return try {
                task.get(waitMs, TimeUnit.MILLISECONDS)
            } catch (_: TimeoutException) {
                task.cancel(true)
                throw WorkflowStepFailure(
                    CodexErrorCode.TIMEOUT.wire,
                    "Step tool $tool timed out after ${waitMs}ms",
                )
            } catch (_: CancellationException) {
                if (run.isCancelRequested() || run.statusName() == "cancelled" || run.isTerminal()) {
                    throw WorkflowCancelledException()
                }
                throw WorkflowStepFailure(CodexErrorCode.CANCELLED.wire, "Step tool $tool was cancelled")
            } catch (_: InterruptedException) {
                Thread.currentThread().interrupt()
                task.cancel(true)
                throw WorkflowCancelledException()
            } catch (execution: ExecutionException) {
                val cause = execution.cause
                when (cause) {
                    is WorkflowCancelledException -> throw cause
                    is WorkflowTimeoutException -> throw cause
                    is WorkflowStepFailure -> throw cause
                    else -> throw WorkflowStepFailure(
                        CodexErrorCode.WORKFLOW_ERROR.wire,
                        cause?.message ?: "Tool invocation failed",
                    )
                }
            } finally {
                run.currentFuture = null
            }
        }

        private fun toItemList(value: Any?): List<Any?> {
            return when (value) {
                null -> emptyList()
                is List<*> -> value
                is JSONArray -> (0 until value.length()).map { CodexJson.unwrap(value.opt(it)) }
                is String -> {
                    val trimmed = value.trim()
                    if (trimmed.startsWith("[")) {
                        try {
                            val array = JSONArray(trimmed)
                            (0 until array.length()).map { CodexJson.unwrap(array.opt(it)) }
                        } catch (_: Exception) {
                            throw WorkflowStepFailure(CodexErrorCode.INVALID_ARGUMENT.wire, "forEach items string is not a JSON array")
                        }
                    } else {
                        throw WorkflowStepFailure(CodexErrorCode.INVALID_ARGUMENT.wire, "forEach items must be a list or JSON array")
                    }
                }
                is Map<*, *> -> value.entries.map { mapOf("key" to it.key, "value" to it.value) }
                else -> throw WorkflowStepFailure(CodexErrorCode.INVALID_ARGUMENT.wire, "forEach items must be a list")
            }
        }

        private fun evaluateAssertion(spec: Map<String, Any?>, loopDepth: Int): Unit {
            val ifSpec = HashMap(spec)
            if (ifSpec.containsKey("exists")) {
                val selector = ifSpec["exists"]
                if (!existsCheck(selector, loopDepth)) {
                    throw WorkflowStepFailure(CodexErrorCode.ASSERTION_FAILED.wire, "Assertion failed: selector does not exist")
                }
            }
            if (ifSpec.containsKey("notExists")) {
                val selector = ifSpec["notExists"]
                if (existsCheck(selector, loopDepth)) {
                    throw WorkflowStepFailure(CodexErrorCode.ASSERTION_FAILED.wire, "Assertion failed: selector exists")
                }
            }
            if (ifSpec.containsKey("variable")) {
                val operator = (ifSpec["op"] as? String)?.lowercase() ?: when {
                    ifSpec.containsKey("equals") -> "equals"
                    ifSpec.containsKey("notEquals") -> "notEquals"
                    ifSpec.containsKey("contains") -> "contains"
                    ifSpec.containsKey("matches") -> "matches"
                    ifSpec.containsKey("truthy") -> "truthy"
                    else -> "exists"
                }
                val expected = ifSpec["value"] ?: ifSpec["expected"] ?: ifSpec["equals"]
                    ?: ifSpec["notEquals"] ?: ifSpec["contains"] ?: ifSpec["matches"]
                val synthetic = HashMap<String, Any?>()
                synthetic["variable"] = ifSpec["variable"]
                synthetic["op"] = operator
                synthetic["value"] = expected
                if (!evaluateVariableCondition(synthetic, loopDepth)) {
                    throw WorkflowStepFailure(CodexErrorCode.ASSERTION_FAILED.wire, "Assertion failed for variable ${ifSpec["variable"]}")
                }
            } else {
                for (op in listOf("equals", "notEquals", "contains", "matches")) {
                    if (!ifSpec.containsKey(op)) continue
                    val passed = when (op) {
                        "equals" -> evaluatePairCondition(ifSpec[op]) { a, b -> WorkflowExpression.equal(a, b) }
                        "notEquals" -> evaluatePairCondition(ifSpec[op]) { a, b -> !WorkflowExpression.equal(a, b) }
                        "contains" -> evaluatePairCondition(ifSpec[op]) { a, b ->
                            when (a) {
                                is List<*> -> a.any { WorkflowExpression.equal(it, b) }
                                is Map<*, *> -> a.containsKey(b?.toString())
                                else -> WorkflowExpression.stringify(a).contains(WorkflowExpression.stringify(b))
                            }
                        }
                        else -> evaluatePairCondition(ifSpec[op]) { a, b ->
                            Regex(WorkflowExpression.stringify(b)).containsMatchIn(WorkflowExpression.stringify(a))
                        }
                    }
                    if (!passed) {
                        throw WorkflowStepFailure(CodexErrorCode.ASSERTION_FAILED.wire, "Assertion failed: $op")
                    }
                }
            }
            if (ifSpec.containsKey("truthy")) {
                val value = WorkflowExpression.resolve(ifSpec["truthy"], environment)
                if (!WorkflowExpression.truthy(value)) {
                    throw WorkflowStepFailure(CodexErrorCode.ASSERTION_FAILED.wire, "Assertion failed: value is not truthy")
                }
            }
        }

        private fun evaluateCondition(raw: Any?, loopDepth: Int): Boolean {
            return when (raw) {
                null -> false
                is Boolean -> raw
                is Number -> raw.toDouble() != 0.0
                is String -> {
                    val resolved = WorkflowExpression.resolve(raw, environment)
                    when (resolved) {
                        is Boolean -> resolved
                        is String -> when (resolved.lowercase()) {
                            "true" -> true
                            "false" -> false
                            else -> WorkflowExpression.truthy(resolved)
                        }
                        else -> WorkflowExpression.truthy(resolved)
                    }
                }
                is JSONObject -> evaluateCondition(CodexJson.toMap(raw), loopDepth)
                is Map<*, *> -> evaluateConditionMap(raw, loopDepth)
                else -> WorkflowExpression.truthy(raw)
            }
        }

        private fun evaluateConditionMap(map: Map<*, *>, loopDepth: Int): Boolean {
            val normalized = LinkedHashMap<String, Any?>()
            map.forEach { (key, value) -> normalized[key.toString()] = value }
            when {
                normalized.containsKey("not") -> return !evaluateCondition(normalized["not"], loopDepth)
                normalized.containsKey("all") -> return toConditionList(normalized["all"]).all { evaluateCondition(it, loopDepth) }
                normalized.containsKey("and") -> return toConditionList(normalized["and"]).all { evaluateCondition(it, loopDepth) }
                normalized.containsKey("any") -> return toConditionList(normalized["any"]).any { evaluateCondition(it, loopDepth) }
                normalized.containsKey("or") -> return toConditionList(normalized["or"]).any { evaluateCondition(it, loopDepth) }
                normalized.containsKey("exists") -> return existsCheck(normalized["exists"], loopDepth)
                normalized.containsKey("notExists") -> return !existsCheck(normalized["notExists"], loopDepth)
                normalized.containsKey("variable") -> return evaluateVariableCondition(normalized, loopDepth)
                normalized.containsKey("truthy") -> return WorkflowExpression.truthy(
                    WorkflowExpression.resolve(normalized["truthy"], environment),
                )
                normalized.containsKey("equals") -> return evaluatePairCondition(normalized["equals"]) { a, b ->
                    WorkflowExpression.equal(a, b)
                }
                normalized.containsKey("notEquals") -> return evaluatePairCondition(normalized["notEquals"]) { a, b ->
                    !WorkflowExpression.equal(a, b)
                }
                normalized.containsKey("contains") -> return evaluatePairCondition(normalized["contains"]) { a, b ->
                    when (a) {
                        is List<*> -> a.any { WorkflowExpression.equal(it, b) }
                        else -> WorkflowExpression.stringify(a).contains(WorkflowExpression.stringify(b))
                    }
                }
                normalized.containsKey("matches") -> return evaluatePairCondition(normalized["matches"]) { a, b ->
                    Regex(WorkflowExpression.stringify(b)).containsMatchIn(WorkflowExpression.stringify(a))
                }
                normalized.containsKey("selector") -> return existsCheck(normalized["selector"], loopDepth)
                else -> {
                    val selectorKeys = setOf("text", "description", "resource", "className", "ref", "bounds", "parent", "child", "ancestor", "descendant", "sibling")
                    if (normalized.keys.any { it in selectorKeys }) {
                        return existsCheck(normalized, loopDepth)
                    }
                    throw WorkflowStepFailure(
                        CodexErrorCode.INVALID_ARGUMENT.wire,
                        "Unsupported workflow condition: ${normalized.keys.joinToString(", ")}",
                    )
                }
            }
        }

        private fun toConditionList(raw: Any?): List<Any?> = when (raw) {
            is JSONArray -> (0 until raw.length()).map { CodexJson.unwrap(raw.opt(it)) }
            is List<*> -> raw
            else -> listOf(raw)
        }

        private fun existsCheck(selector: Any?, loopDepth: Int): Boolean {
            val args = when (selector) {
                is String -> {
                    val resolved = WorkflowExpression.resolveString(selector, environment) ?: ""
                    if (resolved.trim().startsWith("{") || resolved.trim().startsWith("/")) {
                        mapOf("selector" to resolved)
                    } else {
                        mapOf("text" to resolved)
                    }
                }
                is Map<*, *> -> {
                    val map = LinkedHashMap<String, Any?>()
                    selector.forEach { (key, value) -> map[key.toString()] = value }
                    WorkflowExpression.resolveToolArgs(map, environment)
                }
                is JSONObject -> WorkflowExpression.resolveToolArgs(CodexJson.toMap(selector), environment)
                else -> throw WorkflowStepFailure(CodexErrorCode.INVALID_ARGUMENT.wire, "exists condition requires a selector object or string")
            }
            val response = try {
                invokeWithTimeout("ui.exists", args, 5000L)
            } catch (failure: WorkflowStepFailure) {
                throw failure
            }
            if (!response.optBoolean("ok")) {
                throw WorkflowStepFailure(
                    response.optString("errorCode").takeIf { it.isNotBlank() } ?: CodexErrorCode.ACCESSIBILITY_UNAVAILABLE.wire,
                    response.optString("error").ifBlank { "exists condition failed" },
                    response,
                )
            }
            return response.optBoolean("exists")
        }

        private fun evaluateVariableCondition(map: Map<String, Any?>, loopDepth: Int): Boolean {
            val rawName = map["variable"] ?: map["name"]
            val name = WorkflowExpression.resolveString(rawName, environment)
                ?: throw WorkflowStepFailure(CodexErrorCode.INVALID_ARGUMENT.wire, "Condition is missing variable name")
            val op = (WorkflowExpression.resolveString(map["op"], environment) ?: "equals").lowercase()
            val expected = WorkflowExpression.resolve(map["value"] ?: map["expected"], environment)
            var exists = false
            var actual: Any? = null
            try {
                actual = WorkflowExpression.lookup(name, environment)
                exists = true
            } catch (_: WorkflowExpressionException) {
                exists = false
            }
            return when (op) {
                "exists" -> exists
                "truthy" -> WorkflowExpression.truthy(actual)
                "equals", "==" -> WorkflowExpression.equal(actual, expected)
                "notequals", "!=" -> !WorkflowExpression.equal(actual, expected)
                "contains" -> when (actual) {
                    is List<*> -> actual.any { WorkflowExpression.equal(it, expected) }
                    is Map<*, *> -> actual.containsKey(expected?.toString())
                    else -> WorkflowExpression.stringify(actual).contains(WorkflowExpression.stringify(expected))
                }
                "matches" -> Regex(WorkflowExpression.stringify(expected))
                    .containsMatchIn(WorkflowExpression.stringify(actual))
                "greaterthan", ">" -> (WorkflowExpression.compareNumbers(actual, expected) ?: -1) > 0
                "lessthan", "<" -> (WorkflowExpression.compareNumbers(actual, expected) ?: 1) < 0
                "greaterorequal", ">=" -> (WorkflowExpression.compareNumbers(actual, expected) ?: -1) >= 0
                "lessorequal", "<=" -> (WorkflowExpression.compareNumbers(actual, expected) ?: 1) <= 0
                else -> throw WorkflowStepFailure(CodexErrorCode.INVALID_ARGUMENT.wire, "Unsupported variable condition op: $op")
            }
        }

        private fun evaluatePairCondition(raw: Any?, compare: (Any?, Any?) -> Boolean): Boolean {
            val items = when (raw) {
                is JSONArray -> (0 until raw.length()).map { CodexJson.unwrap(raw.opt(it)) }
                is List<*> -> raw
                is Map<*, *> -> listOf(raw["left"] ?: raw["a"], raw["right"] ?: raw["b"])
                else -> throw WorkflowStepFailure(CodexErrorCode.INVALID_ARGUMENT.wire, "Condition requires two operands")
            }
            if (items.size != 2) {
                throw WorkflowStepFailure(CodexErrorCode.INVALID_ARGUMENT.wire, "Condition requires exactly two operands")
            }
            val left = WorkflowExpression.resolve(items[0], environment)
            val right = WorkflowExpression.resolve(items[1], environment)
            return compare(left, right)
        }
    }

    private enum class FlowSignal { NORMAL, BREAK, CONTINUE }
}
