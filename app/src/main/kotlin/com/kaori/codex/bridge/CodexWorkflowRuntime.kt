package com.kaori.codex.bridge

import android.content.Context
import com.kaori.codex.protocol.CodexErrorCode
import com.kaori.codex.protocol.CodexJson
import com.kaori.codex.protocol.CodexProtocol
import com.kaori.codex.protocol.CodexToolCatalog
import com.kaori.codex.protocol.CodexToolRegistry
import com.kaori.codex.workflow.MiniYaml
import com.kaori.codex.workflow.WorkflowDefinition
import com.kaori.codex.workflow.WorkflowEngine
import com.kaori.codex.workflow.WorkflowParser
import com.kaori.codex.workflow.WorkflowRunState
import com.kaori.codex.workflow.WorkflowStep
import com.kaori.codex.workflow.WorkflowToolInvoker
import com.kaori.codex.workflow.WorkflowValidator
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.io.FileOutputStream
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Executors
import java.util.concurrent.ScheduledFuture
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

/** Persists declarative workflow definitions in app-private storage. */
object CodexWorkflowStore {
    private const val DIRECTORY = "codex-workflows"
    private val ID_PATTERN = Regex("[A-Za-z0-9][A-Za-z0-9._-]{0,63}")

    fun validate(context: Context, text: String, format: String): JSONObject {
        val catalog = CodexToolCatalog.load(context)
        val known = catalog.tools.keys
        val result = WorkflowValidator.validateText(
            text = text,
            format = format,
            knownTools = known,
            retrySafe = { tool -> isRetrySafe(context, tool) },
        )
        val obj = JSONObject()
            .put("ok", true)
            .put("valid", result.valid)
            .put("errors", JSONArray(result.errors))
            .put("warnings", JSONArray(result.warnings))
        result.normalized?.let { obj.put("normalized", it) }
        if (!result.valid) {
            obj.put("summary", result.errors.firstOrNull() ?: "Invalid workflow")
        }
        return obj
    }

    fun isRetrySafe(context: Context, tool: String): Boolean {
        val spec = CodexToolCatalog.load(context).spec(tool) ?: return false
        return !spec.mutating && spec.idempotent
    }

    fun create(context: Context, text: String, format: String, requestedId: String?): JSONObject {
        val catalog = CodexToolCatalog.load(context)
        val validation = WorkflowValidator.validateText(
            text,
            format,
            catalog.tools.keys,
            { tool -> isRetrySafe(context, tool) },
        )
        if (!validation.valid || validation.normalized == null) {
            return CodexProtocol.error(
                CodexErrorCode.INVALID_ARGUMENT,
                validation.errors.firstOrNull() ?: "Invalid workflow",
                extra = JSONObject()
                    .put("validation", JSONObject()
                        .put("valid", false)
                        .put("errors", JSONArray(validation.errors))
                        .put("warnings", JSONArray(validation.warnings))),
            )
        }
        val definitionJson = validation.normalized
        val id = chooseId(context, requestedId, definitionJson.optString("name"))
        val now = System.currentTimeMillis()
        val record = JSONObject()
            .put("id", id)
            .put("name", definitionJson.optString("name"))
            .put("description", definitionJson.optString("description"))
            .put("createdAt", now)
            .put("updatedAt", now)
            .put("definition", definitionJson)
        writeRecord(context, id, record)
        return JSONObject()
            .put("ok", true)
            .put("id", id)
            .put("name", record.optString("name"))
            .put("createdAt", now)
            .put("updatedAt", now)
            .put("warnings", JSONArray(validation.warnings))
            .put("definition", definitionJson)
    }

    fun list(context: Context, args: Map<String, String>): JSONObject {
        val limit = (args["limit"]?.toIntOrNull() ?: 50).coerceIn(1, 200)
        val offset = (args["offset"]?.toIntOrNull() ?: 0).coerceAtLeast(0)
        val query = args["query"]?.takeIf { it.isNotBlank() }?.lowercase()
        val records = directory(context).listFiles { file -> file.isFile && file.name.endsWith(".json") }
            ?.mapNotNull { readRecordFile(it) }
            ?.filter { record ->
                query == null ||
                    record.optString("id").lowercase().contains(query) ||
                    record.optString("name").lowercase().contains(query)
            }
            ?.sortedByDescending { it.optLong("updatedAt") }
            ?: emptyList()
        val page = records.drop(offset).take(limit)
        val items = JSONArray()
        page.forEach { record ->
            val def = record.optJSONObject("definition") ?: JSONObject()
            val steps = def.optJSONArray("steps") ?: JSONArray()
            items.put(JSONObject()
                .put("id", record.optString("id"))
                .put("name", record.optString("name"))
                .put("description", record.optString("description"))
                .put("version", def.optInt("version", 1))
                .put("stepCount", steps.length())
                .put("createdAt", record.optLong("createdAt"))
                .put("updatedAt", record.optLong("updatedAt")))
        }
        return JSONObject()
            .put("ok", true)
            .put("total", records.size)
            .put("offset", offset)
            .put("limit", limit)
            .put("count", page.size)
            .put("workflows", items)
    }

    fun get(context: Context, id: String): JSONObject? {
        if (!id.matches(ID_PATTERN)) return null
        val file = recordFile(context, id)
        if (!file.isFile) return null
        return readRecordFile(file)
    }

    fun update(context: Context, id: String, text: String, format: String): JSONObject {
        if (!id.matches(ID_PATTERN)) {
            return CodexProtocol.error(CodexErrorCode.INVALID_ARGUMENT, "Invalid workflow id")
        }
        val existing = get(context, id)
            ?: return CodexProtocol.error(CodexErrorCode.NOT_FOUND, "Workflow not found: $id")
        val catalog = CodexToolCatalog.load(context)
        val validation = WorkflowValidator.validateText(
            text,
            format,
            catalog.tools.keys,
            { tool -> isRetrySafe(context, tool) },
        )
        if (!validation.valid || validation.normalized == null) {
            return CodexProtocol.error(
                CodexErrorCode.INVALID_ARGUMENT,
                validation.errors.firstOrNull() ?: "Invalid workflow",
                extra = JSONObject()
                    .put("validation", JSONObject()
                        .put("valid", false)
                        .put("errors", JSONArray(validation.errors))
                        .put("warnings", JSONArray(validation.warnings))),
            )
        }
        val now = System.currentTimeMillis()
        val record = JSONObject()
            .put("id", id)
            .put("name", validation.normalized.optString("name"))
            .put("description", validation.normalized.optString("description"))
            .put("createdAt", existing.optLong("createdAt", now))
            .put("updatedAt", now)
            .put("definition", validation.normalized)
        writeRecord(context, id, record)
        return JSONObject()
            .put("ok", true)
            .put("id", id)
            .put("name", record.optString("name"))
            .put("updatedAt", now)
            .put("warnings", JSONArray(validation.warnings))
            .put("definition", validation.normalized)
    }

    fun delete(context: Context, id: String): JSONObject {
        if (!id.matches(ID_PATTERN)) {
            return CodexProtocol.error(CodexErrorCode.INVALID_ARGUMENT, "Invalid workflow id")
        }
        val file = recordFile(context, id)
        if (!file.isFile) {
            return CodexProtocol.error(CodexErrorCode.NOT_FOUND, "Workflow not found: $id")
        }
        if (!file.delete() && file.exists()) {
            return CodexProtocol.error(CodexErrorCode.IO_ERROR, "Unable to delete workflow: $id")
        }
        return JSONObject().put("ok", true).put("id", id).put("deleted", true)
    }

    fun definitionFromRecord(record: JSONObject): WorkflowDefinition =
        WorkflowParser.parseObject(record.optJSONObject("definition") ?: JSONObject(), record.optString("id"))

    private fun chooseId(context: Context, requested: String?, name: String): String {
        if (!requested.isNullOrBlank()) {
            require(requested.matches(ID_PATTERN)) { "Workflow id must match [A-Za-z0-9][A-Za-z0-9._-]{0,63}" }
            require(!recordFile(context, requested).exists()) { "Workflow already exists: $requested" }
            return requested
        }
        val base = name.lowercase()
            .replace(Regex("[^a-z0-9]+"), "-")
            .trim('-', '.', '_')
            .take(40)
            .ifBlank { "workflow" }
        var candidate = base
        var suffix = 2
        while (recordFile(context, candidate).exists()) {
            candidate = "$base-$suffix"
            suffix++
        }
        return candidate
    }

    private fun writeRecord(context: Context, id: String, record: JSONObject) {
        val dir = directory(context)
        val target = recordFile(context, id)
        val temporary = File(dir, ".$id.tmp")
        FileOutputStream(temporary).use { it.write(record.toString().toByteArray(Charsets.UTF_8)) }
        if (target.exists() && !target.delete()) {
            temporary.delete()
            throw IllegalStateException("Unable to replace workflow record")
        }
        if (!temporary.renameTo(target)) {
            temporary.delete()
            throw IllegalStateException("Unable to persist workflow record")
        }
    }

    private fun readRecordFile(file: File): JSONObject? = try {
        JSONObject(file.readText(Charsets.UTF_8))
    } catch (_: Exception) {
        null
    }

    private fun directory(context: Context): File {
        val dir = File(context.filesDir, DIRECTORY)
        if (!dir.exists() && !dir.mkdirs()) throw IllegalStateException("Unable to create workflow directory")
        return dir
    }

    private fun recordFile(context: Context, id: String): File = File(directory(context), "$id.json")
}

/** Runs workflows asynchronously, persists truthful status, and owns in-process schedules. */
object CodexWorkflowRuntime {
    private val runs = ConcurrentHashMap<String, WorkflowRunState>()
    private val active = AtomicInteger()
    private val executor = Executors.newCachedThreadPool { runnable ->
        Thread(runnable, "CodexWorkflow-" + UUID.randomUUID().toString().take(6)).apply { isDaemon = true }
    }
    private val scheduler = Executors.newScheduledThreadPool(2) { runnable ->
        Thread(runnable, "CodexWorkflowScheduler-" + UUID.randomUUID().toString().take(4)).apply { isDaemon = true }
    }
    private val schedules = ConcurrentHashMap<String, ScheduleState>()
    private val runFileLock = Any()

    fun startRun(
        context: Context,
        definition: WorkflowDefinition,
        overrides: Map<String, Any?>,
        maxDurationMs: Long,
    ): WorkflowRunState {
        if (active.get() >= MAX_ACTIVE_RUNS) {
            throw IllegalStateException("Too many active workflow runs (max $MAX_ACTIVE_RUNS)")
        }
        val runId = "run-" + UUID.randomUUID().toString().replace("-", "").take(16)
        val state = WorkflowRunState(
            runId = runId,
            workflowId = definition.id,
            workflowName = definition.name,
            maxDurationMs = maxDurationMs.coerceIn(100L, 300_000L),
            initialVariables = overrides,
        )
        runs[runId] = state
        pruneRuns()
        persistSnapshot(context, state.snapshot(includeResults = true))
        active.incrementAndGet()
        val appContext = context.applicationContext
        executor.execute {
            try {
                val invoker = object : WorkflowToolInvoker {
                    private val stepCounter = AtomicInteger()
                    override fun invoke(tool: String, args: Map<String, String>, timeoutMs: Long?): JSONObject =
                        CodexToolRegistry.executeChild(
                            context = appContext,
                            tool = tool,
                            rawArgs = args,
                            parentRequestId = runId,
                            stepIndex = stepCounter.incrementAndGet(),
                            timeoutMs = timeoutMs,
                        )

                    override fun isRetrySafe(tool: String): Boolean =
                        CodexWorkflowStore.isRetrySafe(appContext, tool)
                }
                WorkflowEngine.execute(definition, state, invoker)
            } catch (exception: Exception) {
                state.finish(
                    "failed",
                    exception.message ?: exception.javaClass.simpleName,
                    CodexErrorCode.WORKFLOW_ERROR.wire,
                )
            } finally {
                active.decrementAndGet()
                runCatching { persistSnapshot(appContext, state.snapshot(includeResults = true)) }
            }
        }
        return state
    }

    fun status(context: Context, runId: String, includeResults: Boolean): JSONObject {
        val state = runs[runId]
        if (state != null) {
            return state.snapshot(includeResults)
        }
        val persisted = readPersistedSnapshot(context, runId)
            ?: return CodexProtocol.error(CodexErrorCode.NOT_FOUND, "Unknown or expired workflow run: $runId")
        val status = persisted.optString("status")
        if (status in setOf("queued", "running", "paused")) {
            persisted.put("status", "interrupted")
                .put("running", false)
                .put("interrupted", true)
                .put("error", "Bridge process restarted; in-process workflow execution is not resumed")
                .put("errorCode", CodexErrorCode.WORKFLOW_ERROR.wire)
            runCatching { persistSnapshot(context, persisted) }
        }
        if (!includeResults) {
            persisted.remove("results")
            persisted.remove("steps")
        }
        return persisted
    }

    fun pause(context: Context, runId: String): JSONObject {
        val state = runs[runId]
            ?: return CodexProtocol.error(CodexErrorCode.NOT_FOUND, "No active workflow run: $runId")
        val ok = state.requestPause()
        return JSONObject()
            .put("ok", ok)
            .put("runId", runId)
            .put("pauseRequested", ok)
            .apply { if (!ok) put("error", "Run is not in a pausable state (${state.statusName()})") }
    }

    fun resume(context: Context, runId: String): JSONObject {
        val state = runs[runId]
            ?: return CodexProtocol.error(CodexErrorCode.NOT_FOUND, "No active workflow run: $runId")
        val ok = state.requestResume()
        return JSONObject()
            .put("ok", ok)
            .put("runId", runId)
            .put("resumed", ok)
            .apply { if (!ok) put("error", "Run is not paused (${state.statusName()})") }
    }

    fun cancel(context: Context, runId: String): JSONObject {
        val state = runs[runId]
            ?: return CodexProtocol.error(CodexErrorCode.NOT_FOUND, "No active workflow run: $runId")
        val ok = state.requestCancel()
        return JSONObject()
            .put("ok", ok)
            .put("runId", runId)
            .put("cancelRequested", ok)
            .put("status", state.statusName())
            .apply { if (!ok) put("error", "Run already reached terminal state (${state.statusName()})") }
    }

    fun runState(runId: String): WorkflowRunState? = runs[runId]

    fun schedule(
        context: Context,
        workflowId: String,
        requestedScheduleId: String?,
        delayMs: Long,
        intervalMs: Long,
        count: Int,
        variables: Map<String, Any?>,
    ): JSONObject {
        val record = CodexWorkflowStore.get(context, workflowId)
            ?: return CodexProtocol.error(CodexErrorCode.NOT_FOUND, "Workflow not found: $workflowId")
        if (count !in 1..1000) {
            return CodexProtocol.error(CodexErrorCode.INVALID_ARGUMENT, "count must be between 1 and 1000")
        }
        if (count > 1 && intervalMs < 1000) {
            return CodexProtocol.error(CodexErrorCode.INVALID_ARGUMENT, "intervalMs must be at least 1000 when count > 1")
        }
        if (delayMs < 0 || delayMs > 86_400_000L || intervalMs > 86_400_000L) {
            return CodexProtocol.error(CodexErrorCode.INVALID_ARGUMENT, "delayMs/intervalMs are out of range")
        }
        val scheduleId = requestedScheduleId?.takeIf { it.isNotBlank() }
            ?: ("sch-" + UUID.randomUUID().toString().take(8))
        if (!scheduleId.matches(Regex("[A-Za-z0-9][A-Za-z0-9._-]{0,63}"))) {
            return CodexProtocol.error(CodexErrorCode.INVALID_ARGUMENT, "Invalid scheduleId")
        }
        if (schedules.containsKey(scheduleId)) {
            return CodexProtocol.error(CodexErrorCode.CONFLICT, "Schedule already exists: $scheduleId")
        }
        val definition = try {
            CodexWorkflowStore.definitionFromRecord(record)
        } catch (exception: Exception) {
            return CodexProtocol.error(CodexErrorCode.INVALID_ARGUMENT, exception.message ?: "Stored workflow is invalid")
        }
        val state = ScheduleState(
            scheduleId = scheduleId,
            workflowId = workflowId,
            workflowName = definition.name,
            delayMs = delayMs,
            intervalMs = intervalMs,
            count = count,
            variables = variables,
        )
        schedules[scheduleId] = state
        armScheduler(context.applicationContext, state, definition, delayMs)
        return state.toJson().put("ok", true).put("action", "workflow.schedule")
    }

    fun unschedule(scheduleId: String): JSONObject {
        val state = schedules.remove(scheduleId)
            ?: return CodexProtocol.error(CodexErrorCode.NOT_FOUND, "Unknown schedule: $scheduleId")
        state.status = "cancelled"
        state.future?.cancel(false)
        return state.toJson().put("ok", true).put("action", "workflow.unschedule").put("cancelled", true)
    }

    fun listSchedules(): List<JSONObject> = schedules.values.map { it.toJson() }

    private fun armScheduler(
        context: Context,
        schedule: ScheduleState,
        definition: WorkflowDefinition,
        delayMs: Long,
    ) {
        schedule.future = scheduler.schedule({
            if (schedule.status != "active") return@schedule
            try {
                val run = startRun(context, definition, schedule.variables, 120_000L)
                schedule.lastRunId = run.runId
                schedule.runsStarted++
            } catch (exception: Exception) {
                schedule.lastError = exception.message ?: exception.javaClass.simpleName
            }
            schedule.runsRemaining--
            if (schedule.runsRemaining <= 0) {
                schedule.status = "completed"
                schedule.finishedAt = System.currentTimeMillis()
            } else {
                schedule.nextRunAt = System.currentTimeMillis() + schedule.intervalMs
                armScheduler(context, schedule, definition, schedule.intervalMs)
            }
        }, delayMs.coerceAtLeast(0L), TimeUnit.MILLISECONDS)
        schedule.nextRunAt = System.currentTimeMillis() + delayMs
    }

    private fun persistSnapshot(context: Context, snapshot: JSONObject) {
        val runId = snapshot.optString("runId")
        if (runId.isBlank()) return
        synchronized(runFileLock) {
            val dir = File(context.filesDir, RUN_DIRECTORY)
            if (!dir.exists() && !dir.mkdirs()) return
            val target = File(dir, "$runId.json")
            val temporary = File(dir, ".$runId.tmp")
            runCatching {
                FileOutputStream(temporary).use { it.write(snapshot.toString().toByteArray(Charsets.UTF_8)) }
                if (target.exists()) target.delete()
                if (!temporary.renameTo(target)) temporary.delete()
            }
            val cutoff = System.currentTimeMillis() - RUN_TTL_MS
            dir.listFiles()?.forEach { file ->
                if (file != target && file.lastModified() < cutoff) file.delete()
            }
        }
    }

    private fun readPersistedSnapshot(context: Context, runId: String): JSONObject? {
        if (!runId.matches(Regex("run-[0-9a-f]{16}"))) return null
        val file = File(File(context.filesDir, RUN_DIRECTORY), "$runId.json")
        if (!file.isFile) return null
        return try {
            JSONObject(file.readText(Charsets.UTF_8))
        } catch (_: Exception) {
            null
        }
    }

    private fun pruneRuns() {
        if (runs.size <= MAX_RETAINED_RUNS) return
        val terminal = runs.values.filter { it.isTerminal() }.sortedBy { it.snapshot(false).optLong("finishedAt") }
        val removeCount = runs.size - MAX_RETAINED_RUNS
        terminal.take(removeCount).forEach { runs.remove(it.runId) }
    }

    private class ScheduleState(
        val scheduleId: String,
        val workflowId: String,
        val workflowName: String,
        val delayMs: Long,
        val intervalMs: Long,
        val count: Int,
        val variables: Map<String, Any?>,
        val createdAt: Long = System.currentTimeMillis(),
    ) {
        @Volatile var status: String = "active"
        var runsRemaining: Int = count
        var runsStarted: Int = 0
        var lastRunId: String? = null
        var lastError: String? = null
        var nextRunAt: Long = createdAt + delayMs
        var finishedAt: Long? = null
        @Volatile var future: ScheduledFuture<*>? = null

        fun toJson(): JSONObject = JSONObject()
            .put("scheduleId", scheduleId)
            .put("workflowId", workflowId)
            .put("workflowName", workflowName)
            .put("status", status)
            .put("delayMs", delayMs)
            .put("intervalMs", intervalMs)
            .put("count", count)
            .put("runsStarted", runsStarted)
            .put("runsRemaining", runsRemaining)
            .put("lastRunId", lastRunId ?: JSONObject.NULL)
            .put("lastError", lastError ?: JSONObject.NULL)
            .put("nextRunAt", if (status == "active") nextRunAt else JSONObject.NULL)
            .put("createdAt", createdAt)
            .put("finishedAt", finishedAt ?: JSONObject.NULL)
            .put("durability", "process")
            .put("reliabilityNote", "In-process schedule; Android background limits, Doze or process death can delay or drop executions")
    }

    private const val MAX_ACTIVE_RUNS = 16
    private const val MAX_RETAINED_RUNS = 64
    private const val RUN_DIRECTORY = "codex-workflow-runs"
    private const val RUN_TTL_MS = 7 * 24 * 60 * 60 * 1000L
}
