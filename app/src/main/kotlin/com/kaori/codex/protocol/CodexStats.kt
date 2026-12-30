package com.kaori.codex.protocol

import org.json.JSONObject
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicLong

/** Bounded in-memory performance counters for tools, caches and queues. */
object CodexStats {
    private val counters = ConcurrentHashMap<String, ToolCounters>()
    private val cacheHits = ConcurrentHashMap<String, AtomicLong>()
    private val cacheMisses = ConcurrentHashMap<String, AtomicLong>()
    private val queueSubmits = AtomicLong()
    private val queueRejected = AtomicLong()
    private val queueTimeouts = AtomicLong()
    private val queueCancellations = AtomicLong()
    private val deduplicatedRequests = AtomicLong()

    fun recordTool(tool: String, ok: Boolean, durationMs: Long) {
        val counter = counters.computeIfAbsent(tool) { ToolCounters() }
        counter.calls.incrementAndGet()
        if (ok) counter.successes.incrementAndGet() else counter.errors.incrementAndGet()
        counter.totalMs.addAndGet(durationMs)
        counter.lastMs.set(durationMs)
        counter.maxMs.accumulateAndGet(durationMs) { current, next -> maxOf(current, next) }
    }

    fun recordCacheHit(kind: String) {
        cacheHits.computeIfAbsent(kind) { AtomicLong() }.incrementAndGet()
    }

    fun recordCacheMiss(kind: String) {
        cacheMisses.computeIfAbsent(kind) { AtomicLong() }.incrementAndGet()
    }

    fun recordQueueSubmit() {
        queueSubmits.incrementAndGet()
    }

    fun recordQueueRejected() {
        queueRejected.incrementAndGet()
    }

    fun recordQueueTimeout() {
        queueTimeouts.incrementAndGet()
    }

    fun recordQueueCancellation() {
        queueCancellations.incrementAndGet()
    }

    fun recordDeduplicated() {
        deduplicatedRequests.incrementAndGet()
    }

    fun snapshot(): JSONObject {
        val toolsJson = JSONObject()
        counters.toSortedMap().forEach { (name, counter) ->
            val calls = counter.calls.get()
            toolsJson.put(
                name,
                JSONObject()
                    .put("calls", calls)
                    .put("successes", counter.successes.get())
                    .put("errors", counter.errors.get())
                    .put("totalMs", counter.totalMs.get())
                    .put("averageMs", if (calls == 0L) 0.0 else counter.totalMs.get().toDouble() / calls)
                    .put("lastMs", counter.lastMs.get())
                    .put("maxMs", counter.maxMs.get()),
            )
        }
        val cacheJson = JSONObject()
        (cacheHits.keys + cacheMisses.keys).toSortedSet().forEach { kind ->
            val hits = cacheHits[kind]?.get() ?: 0L
            val misses = cacheMisses[kind]?.get() ?: 0L
            val total = hits + misses
            cacheJson.put(
                kind,
                JSONObject()
                    .put("hits", hits)
                    .put("misses", misses)
                    .put("hitRate", if (total == 0L) 0.0 else hits.toDouble() / total),
            )
        }
        return JSONObject()
            .put("ok", true)
            .put("tools", toolsJson)
            .put("caches", cacheJson)
            .put("queue", JSONObject()
                .put("submits", queueSubmits.get())
                .put("rejected", queueRejected.get())
                .put("timeouts", queueTimeouts.get())
                .put("cancellations", queueCancellations.get())
                .put("deduplicatedRequests", deduplicatedRequests.get()))
    }

    private class ToolCounters {
        val calls = AtomicLong()
        val successes = AtomicLong()
        val errors = AtomicLong()
        val totalMs = AtomicLong()
        val lastMs = AtomicLong()
        val maxMs = AtomicLong()
    }
}
