package com.kaori.codex.protocol

import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.Collections
import java.util.UUID
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

class CodexExecutionQueueTest {
    @Test
    fun idempotentDuplicateRequestReturnsCachedResultWithoutReexecuting() {
        val calls = AtomicInteger()
        val spec = spec("test.idem", idempotent = true, timeoutMs = 2000)
        val requestId = "idem-" + UUID.randomUUID()
        val first = execute(spec, requestId, mapOf("a" to "1")) {
            calls.incrementAndGet()
            JSONObject().put("ok", true).put("value", 1)
        }
        assertTrue(first.optBoolean("ok"))
        val second = execute(spec, requestId, mapOf("a" to "1")) {
            calls.incrementAndGet()
            JSONObject().put("ok", true).put("value", 2)
        }
        assertEquals(1, calls.get())
        assertEquals(1, second.optInt("value"))
        assertTrue(second.optBoolean("deduplicated"))
    }

    @Test
    fun sameRequestIdWithDifferentArgumentsIsConflict() {
        val spec = spec("test.idem2", idempotent = true, timeoutMs = 2000)
        val requestId = "idem-conflict-" + UUID.randomUUID()
        execute(spec, requestId, mapOf("a" to "1")) { JSONObject().put("ok", true) }
        val conflict = execute(spec, requestId, mapOf("a" to "2")) {
            throw AssertionError("must not execute conflicting duplicate")
        }
        assertFalse(conflict.optBoolean("ok"))
        assertEquals(CodexErrorCode.CONFLICT.wire, conflict.optString("errorCode"))
    }

    @Test
    fun mutatingNonIdempotentToolIsNotReexecutedForDuplicateRequestId() {
        val calls = AtomicInteger()
        val spec = spec("test.mutating", idempotent = false, timeoutMs = 2000).copy(mutating = true)
        val requestId = "mut-" + UUID.randomUUID()
        val first = execute(spec, requestId, mapOf()) {
            calls.incrementAndGet()
            JSONObject().put("ok", true)
        }
        assertTrue(first.optBoolean("ok"))
        val duplicate = execute(spec, requestId, mapOf()) {
            calls.incrementAndGet()
            JSONObject().put("ok", true)
        }
        assertEquals(1, calls.get())
        assertFalse(duplicate.optBoolean("ok"))
        assertEquals(CodexErrorCode.CONFLICT.wire, duplicate.optString("errorCode"))
        assertTrue(duplicate.optBoolean("duplicateDetected"))
    }

    @Test
    fun timeoutReturnsStructuredErrorWithUnknownOutcome() {
        val spec = spec("test.timeout", idempotent = false, timeoutMs = 150, lane = "read")
        val response = execute(spec, "timeout-" + UUID.randomUUID(), mapOf()) {
            try {
                Thread.sleep(2000)
            } catch (_: InterruptedException) {
                // cancelled
            }
            JSONObject().put("ok", true)
        }
        assertFalse(response.optBoolean("ok"))
        assertEquals(CodexErrorCode.TIMEOUT.wire, response.optString("errorCode"))
        assertEquals("timeout", response.optString("status"))
        assertTrue(response.optBoolean("outcomeUnknown"))
        assertTrue(response.isNull("executed"))
    }

    @Test
    fun cancelStopsRunningRequest() {
        val spec = spec("test.cancel", idempotent = false, timeoutMs = 5000, lane = "read")
        val requestId = "cancel-" + UUID.randomUUID()
        val started = CountDownLatch(1)
        val thread = Thread {
            execute(spec, requestId, mapOf()) {
                started.countDown()
                try {
                    Thread.sleep(5000)
                } catch (_: InterruptedException) {
                    // cancelled
                }
                JSONObject().put("ok", true)
            }
        }
        thread.start()
        assertTrue(started.await(1, TimeUnit.SECONDS))
        val cancel = CodexExecutionQueue.cancel(requestId)
        assertTrue(cancel.optBoolean("ok"))
        thread.join(1500)
        assertFalse(thread.isAlive)
    }

    @Test
    fun writeLaneSerializesConcurrentOperations() {
        val order = Collections.synchronizedList(ArrayList<Int>())
        val spec = spec("test.write", idempotent = false, timeoutMs = 5000, lane = "write")
        val threads = (1..4).map { index ->
            Thread {
                execute(spec, "write-" + UUID.randomUUID(), mapOf()) {
                    order += index * 10
                    Thread.sleep(30)
                    order += index * 10 + 1
                    JSONObject().put("ok", true)
                }
            }.also { it.start() }
        }
        threads.forEach { it.join(3000) }
        assertEquals(8, order.size)
        // Each operation's start/end pair must not interleave with another write.
        for (i in 0 until 8 step 2) {
            assertEquals(order[i] + 1, order[i + 1])
        }
    }

    private fun spec(
        name: String,
        idempotent: Boolean,
        timeoutMs: Long,
        lane: String = "read",
    ): CodexToolSpec = CodexToolSpec(
        name = name,
        category = "test",
        summary = name,
        description = name,
        params = JSONObject().put("type", "object"),
        returns = JSONObject().put("type", "object"),
        defaults = JSONObject(),
        backends = listOf("test"),
        minSdk = null,
        timeoutMs = timeoutMs,
        mutating = false,
        cancellable = true,
        idempotent = idempotent,
        lane = lane,
        tags = emptyList(),
    )

    private fun execute(
        spec: CodexToolSpec,
        requestId: String,
        args: Map<String, String>,
        block: () -> JSONObject,
    ): JSONObject {
        val fingerprint = args.toSortedMap().entries.joinToString("|") { "${it.key}=${it.value}" }
        val ctx = CodexRequestContext(
            requestId = requestId,
            tool = spec.name,
            timeoutMs = spec.timeoutMs,
            startedAt = System.currentTimeMillis(),
            rawArgsFingerprint = fingerprint,
        )
        return CodexExecutionQueue.execute(spec, ctx, block)
    }
}
