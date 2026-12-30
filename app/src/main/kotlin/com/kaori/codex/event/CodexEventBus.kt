package com.kaori.codex.event

import com.kaori.codex.protocol.CodexErrorCode
import com.kaori.codex.protocol.CodexToolException
import com.kaori.codex.ui.UiNode
import com.kaori.codex.ui.UiSnapshot
import org.json.JSONArray
import org.json.JSONObject
import java.util.ArrayDeque
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.locks.ReentrantLock
import kotlin.concurrent.withLock

/** One normalized accessibility/system event retained in memory. */
data class BridgeEvent(
    val seq: Long,
    val type: String,
    val timestamp: Long,
    val eventTime: Long,
    val packageName: String?,
    val className: String?,
    val text: String?,
    val description: String?,
    val windowId: Int?,
    val details: JSONObject? = null,
    val count: Int = 1,
) {
    fun toJson(): JSONObject = JSONObject()
        .put("seq", seq)
        .put("type", type)
        .put("timestamp", timestamp)
        .put("eventTime", eventTime)
        .put("package", packageName ?: JSONObject.NULL)
        .put("className", className ?: JSONObject.NULL)
        .put("text", text ?: JSONObject.NULL)
        .put("description", description ?: JSONObject.NULL)
        .put("windowId", windowId ?: JSONObject.NULL)
        .put("count", count)
        .apply { details?.let { put("details", it) } }
}

/** Bounded event bus with subscriptions, filtering, debounce/merge and long-poll support. */
object CodexEventBus {
    private const val MAX_SUBSCRIPTIONS = 24
    private const val GLOBAL_BUFFER = 300

    private val lock = ReentrantLock()
    private val condition = lock.newCondition()
    private val sequence = AtomicLong(0)
    private val globalBuffer = ArrayDeque<BridgeEvent>()
    private val subscriptions = LinkedHashMap<String, Subscription>()
    private var lastSnapshotKeys: Map<String, Int> = emptyMap()

    fun record(
        type: String,
        packageName: String? = null,
        className: String? = null,
        text: String? = null,
        description: String? = null,
        windowId: Int? = null,
        eventTime: Long = System.currentTimeMillis(),
        details: JSONObject? = null,
    ): BridgeEvent {
        val normalizedType = normalizeType(type)
        val now = System.currentTimeMillis()
        val monotonicallyIncreasingTime = if (eventTime <= 0L) now else eventTime
        val seq = sequence.incrementAndGet()
        val raw = BridgeEvent(
            seq = seq,
            type = normalizedType,
            timestamp = now,
            eventTime = monotonicallyIncreasingTime,
            packageName = packageName,
            className = className,
            text = text,
            description = description,
            windowId = windowId,
            details = details,
        )
        lock.withLock {
            globalBuffer.addLast(raw)
            while (globalBuffer.size > GLOBAL_BUFFER) globalBuffer.removeFirst()
            for (subscription in subscriptions.values) {
                if (!subscription.matches(raw)) continue
                val key = listOf(raw.type, raw.packageName, raw.className, raw.text).joinToString("|")
                val lastKeyTime = subscription.recentKeys[key]
                if (lastKeyTime != null && now - lastKeyTime <= subscription.debounceMs) {
                    val existing = subscription.buffer.lastOrNull { it.type == raw.type && it.packageName == raw.packageName && it.className == raw.className && it.text == raw.text }
                    if (existing != null) {
                        subscription.buffer.remove(existing)
                        subscription.buffer.addLast(existing.copy(
                            seq = raw.seq,
                            timestamp = raw.timestamp,
                            eventTime = raw.eventTime,
                            count = existing.count + 1,
                            details = raw.details ?: existing.details,
                        ))
                    } else {
                        subscription.buffer.addLast(raw)
                    }
                } else {
                    subscription.buffer.addLast(raw)
                }
                subscription.recentKeys[key] = now
                while (subscription.buffer.size > subscription.maxBuffer) subscription.buffer.removeFirst()
            }
            condition.signalAll()
        }
        return raw
    }

    /** Publishes appeared/disappeared events by diffing node identity keys of two snapshots. */
    fun publishSnapshot(snapshot: UiSnapshot) {
        val keys = nodeKeyCounts(snapshot.nodes)
        val previous = lock.withLock { lastSnapshotKeys }
        if (previous == keys) return
        lock.withLock { lastSnapshotKeys = keys }
        val appeared = keys.filter { (key, count) -> count > (previous[key] ?: 0) }
        val disappeared = previous.filter { (key, count) -> count > (keys[key] ?: 0) }
        for ((key, _) in appeared) {
            val parts = key.split('\u0001')
            record(
                type = "node_appeared",
                packageName = snapshot.packageName,
                className = parts.getOrNull(0)?.takeIf(String::isNotBlank),
                text = parts.getOrNull(1)?.takeIf(String::isNotBlank),
                description = parts.getOrNull(2)?.takeIf(String::isNotBlank),
                windowId = snapshot.windowId,
                details = JSONObject().put("frameId", snapshot.frameId),
            )
        }
        for ((key, _) in disappeared) {
            val parts = key.split('\u0001')
            record(
                type = "node_disappeared",
                packageName = snapshot.packageName,
                className = parts.getOrNull(0)?.takeIf(String::isNotBlank),
                text = parts.getOrNull(1)?.takeIf(String::isNotBlank),
                description = parts.getOrNull(2)?.takeIf(String::isNotBlank),
                windowId = snapshot.windowId,
                details = JSONObject().put("frameId", snapshot.frameId),
            )
        }
    }

    fun subscribe(rawArgs: Map<String, String>): JSONObject {
        val types = parseTypes(rawArgs["types"])
        val packageFilter = rawArgs["package"]?.takeIf { it.isNotBlank() }
        val textFilter = rawArgs["textContains"]?.takeIf { it.isNotBlank() }?.lowercase()
        val debounceMs = (rawArgs["debounceMs"]?.toIntOrNull() ?: 50).coerceIn(0, 2000)
        val maxBuffer = (rawArgs["maxBuffer"]?.toIntOrNull() ?: 200).coerceIn(1, 500)
        lock.withLock {
            cleanupSubscriptionsLocked()
            if (subscriptions.size >= MAX_SUBSCRIPTIONS) {
                throw CodexToolException(
                    CodexErrorCode.LIMIT_EXCEEDED,
                    "Too many active event subscriptions (max $MAX_SUBSCRIPTIONS)",
                )
            }
            val id = "sub-" + UUID.randomUUID()
            val subscription = Subscription(
                id = id,
                types = types,
                packageFilter = packageFilter,
                textFilter = textFilter,
                debounceMs = debounceMs,
                maxBuffer = maxBuffer,
            )
            subscriptions[id] = subscription
            return JSONObject()
                .put("ok", true)
                .put("subscriptionId", id)
                .put("types", JSONArray(types))
                .put("debounceMs", debounceMs)
                .put("maxBuffer", maxBuffer)
        }
    }

    fun poll(
        subscriptionId: String,
        waitMs: Long,
        maxEvents: Int,
        sinceSeq: Long?,
        deadlineAt: Long? = null,
    ): JSONObject {
        val boundedWait = waitMs.coerceIn(0L, 30_000L)
        val effectiveWait = deadlineAt?.let { minOf(boundedWait, maxOf(0L, it - System.currentTimeMillis())) }
            ?: boundedWait
        val deadline = System.currentTimeMillis() + effectiveWait
        lock.withLock {
            val subscription = subscriptions[subscriptionId]
                ?: throw CodexToolException(
                    CodexErrorCode.NOT_FOUND,
                    "Unknown or expired event subscription: $subscriptionId",
                )
            var events = selectEvents(subscription, maxEvents.coerceIn(1, 200), sinceSeq)
            while (events.isEmpty() && System.currentTimeMillis() < deadline) {
                val remaining = deadline - System.currentTimeMillis()
                if (remaining <= 0) break
                condition.await(remaining, java.util.concurrent.TimeUnit.MILLISECONDS)
                if (!subscriptions.containsKey(subscriptionId)) {
                    throw CodexToolException(CodexErrorCode.NOT_FOUND, "Subscription was released")
                }
                events = selectEvents(subscription, maxEvents.coerceIn(1, 200), sinceSeq)
            }
            val nextSeq = events.lastOrNull()?.seq ?: sinceSeq ?: subscription.lastDeliveredSeq
            if (events.isNotEmpty() && sinceSeq == null) {
                subscription.lastDeliveredSeq = nextSeq
            } else if (events.isNotEmpty()) {
                subscription.lastDeliveredSeq = maxOf(subscription.lastDeliveredSeq, nextSeq)
            }
            val array = JSONArray()
            events.forEach { array.put(it.toJson()) }
            return JSONObject()
                .put("ok", true)
                .put("subscriptionId", subscriptionId)
                .put("events", array)
                .put("count", events.size)
                .put("nextSeq", nextSeq)
                .put("timedOut", events.isEmpty() && boundedWait > 0)
        }
    }

    fun unsubscribe(subscriptionId: String): JSONObject {
        val removed = lock.withLock {
            val item = subscriptions.remove(subscriptionId)
            condition.signalAll()
            item != null
        }
        return JSONObject()
            .put("ok", true)
            .put("subscriptionId", subscriptionId)
            .put("unsubscribed", removed)
    }

    fun currentSequence(): Long = sequence.get()

    /** Waits until an event newer than `sinceSeq` is published or the timeout elapses. */
    fun awaitSequenceAfter(sinceSeq: Long, timeoutMs: Long): Boolean {
        if (timeoutMs <= 0L) return sequence.get() > sinceSeq
        val deadline = System.currentTimeMillis() + timeoutMs
        lock.withLock {
            if (sequence.get() > sinceSeq) return true
            while (sequence.get() <= sinceSeq) {
                val remaining = deadline - System.currentTimeMillis()
                if (remaining <= 0L) return false
                try {
                    condition.await(remaining, java.util.concurrent.TimeUnit.MILLISECONDS)
                } catch (_: InterruptedException) {
                    Thread.currentThread().interrupt()
                    return false
                }
            }
            return true
        }
    }

    fun hasSubscribers(type: String): Boolean = lock.withLock {
        val normalized = normalizeType(type)
        subscriptions.values.any { it.matchesType(normalized) }
    }

    fun latest(limit: Int = 50): List<BridgeEvent> = lock.withLock {
        globalBuffer.toList().takeLast(limit.coerceIn(1, GLOBAL_BUFFER))
    }

    fun subscriptionCount(): Int = lock.withLock { subscriptions.size }

    fun clear() {
        lock.withLock {
            subscriptions.clear()
            globalBuffer.clear()
            lastSnapshotKeys = emptyMap()
            condition.signalAll()
        }
    }

    private fun selectEvents(subscription: Subscription, maxEvents: Int, sinceSeq: Long?): List<BridgeEvent> {
        val threshold = sinceSeq ?: subscription.lastDeliveredSeq
        return subscription.buffer.filter { it.seq > threshold }.take(maxEvents)
    }

    private fun cleanupSubscriptionsLocked() {
        // Remove expired idle subscriptions older than 30 minutes with empty buffers.
        val cutoff = System.currentTimeMillis() - 30 * 60 * 1000L
        val iterator = subscriptions.entries.iterator()
        while (iterator.hasNext()) {
            val item = iterator.next().value
            if (item.buffer.isEmpty() && item.createdAt < cutoff) iterator.remove()
        }
    }

    private fun parseTypes(raw: String?): Set<String> {
        if (raw.isNullOrBlank()) return emptySet()
        val tokens = raw.split(',').map { it.trim().lowercase() }.filter { it.isNotEmpty() }
        val result = LinkedHashSet<String>()
        for (token in tokens) {
            when (token) {
                "all", "*" -> return emptySet()
                "window", "window_change", "window_state" -> result += setOf("window_state_changed", "windows_changed")
                "foreground", "foreground_package", "package" -> result += "foreground_package_changed"
                "content", "content_change" -> result += "content_changed"
                "text", "text_change" -> result += "text_changed"
                "focus", "focus_change" -> result += "focus_changed"
                "scroll", "scrolled" -> result += "scrolled"
                "rotation", "rotate" -> result += "rotation_changed"
                "appeared", "node_appeared" -> result += "node_appeared"
                "disappeared", "node_disappeared" -> result += "node_disappeared"
                else -> result += normalizeType(token)
            }
        }
        return result
    }

    private fun normalizeType(type: String): String = type.trim().lowercase()

    private fun nodeKeyCounts(nodes: List<UiNode>): Map<String, Int> {
        val result = HashMap<String, Int>()
        for (node in nodes) {
            if (!node.visible || node.bounds.isEmpty) continue
            if (!node.semantic) continue
            val key = listOf(
                node.className ?: "",
                node.text ?: "",
                node.description ?: "",
                node.resource ?: "",
            ).joinToString("\u0001")
            result[key] = (result[key] ?: 0) + 1
        }
        return result
    }

    private class Subscription(
        val id: String,
        val types: Set<String>,
        val packageFilter: String?,
        val textFilter: String?,
        val debounceMs: Int,
        val maxBuffer: Int,
    ) {
        val buffer = ArrayDeque<BridgeEvent>()
        val recentKeys = HashMap<String, Long>()
        var lastDeliveredSeq: Long = 0L
        val createdAt: Long = System.currentTimeMillis()

        fun matchesType(type: String): Boolean = types.isEmpty() || type in types

        fun matches(event: BridgeEvent): Boolean {
            if (!matchesType(event.type)) return false
            if (packageFilter != null && event.packageName != packageFilter) return false
            if (textFilter != null) {
                val haystack = listOfNotNull(event.text, event.description, event.className).joinToString(" ").lowercase()
                if (!haystack.contains(textFilter)) return false
            }
            return true
        }
    }
}
