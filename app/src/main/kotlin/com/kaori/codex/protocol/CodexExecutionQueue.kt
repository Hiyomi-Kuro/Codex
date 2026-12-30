package com.kaori.codex.protocol

import org.json.JSONObject
import java.util.concurrent.Callable
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CountDownLatch
import java.util.concurrent.ExecutionException
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import java.util.concurrent.FutureTask
import java.util.concurrent.TimeUnit
import java.util.concurrent.TimeoutException
import java.util.concurrent.atomic.AtomicInteger

/**
 * Lane-based tool execution queue:
 * - `ui` lane serializes accessibility UI writes (and UI actions).
 * - `write` lane serializes other state-changing operations.
 * - `read` lane allows bounded read-only concurrency.
 * - `async` lane runs workflow/batch/scheduler style operations; nested steps use the normal lanes.
 */
object CodexExecutionQueue {
    private const val READ_THREADS = 3
    private const val ASYNC_THREADS = 2
    private const val IDEMPOTENCY_TTL_MS = 10 * 60 * 1000L
    private const val IDEMPOTENCY_MAX_ENTRIES = 512

    private val readExecutor: ExecutorService by lazy {
        Executors.newFixedThreadPool(READ_THREADS, daemonFactory("CodexRead"))
    }
    private val uiExecutor: ExecutorService by lazy {
        Executors.newSingleThreadExecutor(daemonFactory("CodexUi"))
    }
    private val writeExecutor: ExecutorService by lazy {
        Executors.newSingleThreadExecutor(daemonFactory("CodexWrite"))
    }
    private val asyncExecutor: ExecutorService by lazy {
        Executors.newFixedThreadPool(ASYNC_THREADS, daemonFactory("CodexAsync"))
    }

    private val idempotency = object : LinkedHashMap<String, IdempotencyEntry>(64, 0.75f, true) {}
    private val running = ConcurrentHashMap<String, RunningRequest>()

    /** Executes one handler through the proper lane, applying idempotency and timeout control. */
    fun execute(
        spec: CodexToolSpec,
        ctx: CodexRequestContext,
        block: () -> JSONObject,
    ): JSONObject {
        CodexStats.recordQueueSubmit()
        val requestId = ctx.requestId
        val fingerprint = if (requestId.isNotBlank()) {
            spec.name + "|" + ctx.rawArgsFingerprint
        } else {
            null
        }
        var entry: IdempotencyEntry? = null
        if (fingerprint != null) {
            entry = synchronized(idempotency) {
                cleanupIdempotency()
                val existing = idempotency[requestId]
                if (existing != null) {
                    if (existing.fingerprint != fingerprint) {
                        return CodexProtocol.error(
                            CodexErrorCode.CONFLICT,
                            "requestId was already used with different arguments for ${existing.tool}",
                            extra = JSONObject().put("requestId", requestId).put("duplicateDetected", true),
                        )
                    }
                    existing
                } else {
                    IdempotencyEntry(requestId, spec.name, fingerprint, spec.idempotent, spec.mutating)
                        .also { idempotency[requestId] = it }
                }
            }
            if (entry != null && !entry.isOwner) {
                if (spec.idempotent) {
                    return awaitDuplicate(spec, ctx, entry)
                }
                val stillRunning = entry.latch.count > 0L
                return CodexProtocol.error(
                    CodexErrorCode.CONFLICT,
                    if (stillRunning) {
                        "Duplicate requestId for a running non-idempotent tool; refusing to submit again"
                    } else {
                        "Duplicate requestId for non-idempotent tool ${spec.name}; refusing to execute again"
                    },
                    extra = JSONObject()
                        .put("requestId", requestId)
                        .put("duplicateDetected", true)
                        .put("tool", spec.name)
                        .put("originalRunning", stillRunning)
                        .put("originalOk", entry.result?.optBoolean("ok") ?: JSONObject.NULL),
                )
            }
        }
        val created = entry
        val executor = executorFor(spec.lane)
        val task = FutureTask(Callable { block() })
        running[requestId] = RunningRequest(ctx, task)
        executor.execute(task)
        val waitMs = minOf(spec.timeoutMs, ctx.timeoutMs.coerceAtLeast(1L))
        val response = try {
            task.get(waitMs, TimeUnit.MILLISECONDS)
        } catch (_: TimeoutException) {
            task.cancel(true)
            ctx.cancel()
            CodexStats.recordQueueTimeout()
            CodexProtocol.error(
                CodexErrorCode.TIMEOUT,
                "Tool ${spec.name} timed out after ${waitMs}ms",
                extra = JSONObject()
                    .put("status", "timeout")
                    .put("executed", JSONObject.NULL)
                    .put("verified", false)
                    .put("outcomeUnknown", true),
            )
        } catch (_: java.util.concurrent.CancellationException) {
            ctx.cancel()
            CodexStats.recordQueueCancellation()
            CodexProtocol.error(
                CodexErrorCode.CANCELLED,
                "Tool ${spec.name} was cancelled",
                extra = JSONObject()
                    .put("status", "cancelled")
                    .put("executed", JSONObject.NULL)
                    .put("verified", false)
                    .put("outcomeUnknown", true),
            )
        } catch (execution: ExecutionException) {
            val cause = execution.cause
            when (cause) {
                is CodexToolException -> CodexProtocol.error(cause.code, cause.message ?: cause.code.wire, cause.details)
                is SecurityException -> CodexProtocol.error(CodexErrorCode.PERMISSION_DENIED, cause.message ?: "Permission denied")
                else -> CodexProtocol.error(
                    CodexErrorCode.INTERNAL_ERROR,
                    cause?.message ?: cause?.javaClass?.simpleName ?: "Tool execution failed",
                )
            }
        } catch (interrupted: InterruptedException) {
            Thread.currentThread().interrupt()
            task.cancel(true)
            ctx.cancel()
            CodexProtocol.error(CodexErrorCode.CANCELLED, "Tool execution was interrupted")
        } finally {
            running.remove(requestId, running[requestId])
        }
        val finalResponse = if (requestId.isNotBlank()) {
            created?.let { completeEntry(it, response) } ?: response
        } else {
            response
        }
        return finalResponse
    }

    private fun awaitDuplicate(
        spec: CodexToolSpec,
        ctx: CodexRequestContext,
        entry: IdempotencyEntry,
    ): JSONObject {
        CodexStats.recordDeduplicated()
        val waitMs = minOf(spec.timeoutMs, ctx.timeoutMs.coerceAtLeast(1L))
        val completed = entry.latch.await(waitMs, TimeUnit.MILLISECONDS)
        if (!completed) {
            return CodexProtocol.error(
                CodexErrorCode.BUSY,
                "Original request ${entry.requestId} is still running",
                extra = JSONObject().put("status", "pending").put("pending", true).put("deduplicated", true),
            )
        }
        val original = entry.result
            ?: return CodexProtocol.error(CodexErrorCode.INTERNAL_ERROR, "Original request finished without a result")
        return JSONObject(original.toString()).put("deduplicated", true)
    }

    private fun completeEntry(entry: IdempotencyEntry, response: JSONObject): JSONObject {
        synchronized(idempotency) {
            entry.result = response
            entry.completedAt = System.currentTimeMillis()
            entry.ownerThread = null
        }
        entry.latch.countDown()
        return response
    }

    private fun cleanupIdempotency() {
        val now = System.currentTimeMillis()
        val iterator = idempotency.entries.iterator()
        while (iterator.hasNext()) {
            val item = iterator.next().value
            if (item.latch.count == 0L && now - item.completedAt > IDEMPOTENCY_TTL_MS) {
                iterator.remove()
            }
        }
        while (idempotency.size > IDEMPOTENCY_MAX_ENTRIES) {
            val oldest = idempotency.entries.firstOrNull()
            if (oldest == null || oldest.value.latch.count > 0L) break
            idempotency.remove(oldest.key)
        }
    }

    /** Requests cancellation of a running request. */
    fun cancel(requestId: String): JSONObject {
        val runningRequest = running[requestId]
        if (runningRequest == null) {
            val entry = synchronized(idempotency) { idempotency[requestId] }
            if (entry != null && entry.latch.count == 0L) {
                return JSONObject()
                    .put("ok", true)
                    .put("requestId", requestId)
                    .put("cancelled", false)
                    .put("status", "already_finished")
            }
            return JSONObject()
                .put("ok", false)
                .put("requestId", requestId)
                .put("cancelled", false)
                .put("errorCode", CodexErrorCode.NOT_FOUND.wire)
                .put("error", "No running request with this requestId")
        }
        runningRequest.context.cancel()
        runningRequest.task.cancel(true)
        CodexStats.recordQueueCancellation()
        return JSONObject()
            .put("ok", true)
            .put("requestId", requestId)
            .put("cancelled", true)
            .put("status", "cancelling")
    }

    /** Returns whether a request is currently executing. */
    fun isRunning(requestId: String): Boolean = running.containsKey(requestId)

    private fun executorFor(lane: String): ExecutorService = when (lane) {
        "ui" -> uiExecutor
        "write" -> writeExecutor
        "async" -> asyncExecutor
        else -> readExecutor
    }

    private fun daemonFactory(prefix: String): java.util.concurrent.ThreadFactory {
        val counter = AtomicInteger()
        return java.util.concurrent.ThreadFactory { runnable ->
            Thread(runnable, "$prefix-${counter.incrementAndGet()}").apply {
                isDaemon = true
            }
        }
    }

    private class IdempotencyEntry(
        val requestId: String,
        val tool: String,
        val fingerprint: String,
        val idempotent: Boolean,
        val mutating: Boolean,
    ) {
        val latch = CountDownLatch(1)
        @Volatile var result: JSONObject? = null
        @Volatile var completedAt: Long = 0L
        @Volatile var ownerThread: Thread? = Thread.currentThread()
        val isOwner: Boolean
            get() = ownerThread === Thread.currentThread()
    }

    private class RunningRequest(
        val context: CodexRequestContext,
        val task: FutureTask<JSONObject>,
    )
}
