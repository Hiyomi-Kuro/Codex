package com.kaori.codex.ui

import com.kaori.codex.protocol.CodexErrorCode
import com.kaori.codex.protocol.CodexToolException
import org.json.JSONObject
import java.util.concurrent.ConcurrentHashMap

/** Result of validating and re-resolving an element reference against the current snapshot. */
data class RefResolution(
    val node: UiNode? = null,
    val frame: UiSnapshot? = null,
    val error: CodexToolException? = null,
)

/**
 * Bounded in-memory registry of UI snapshots and element references.
 * It never stores AccessibilityNodeInfo objects; a ref is resolved against a freshly
 * captured snapshot only when fingerprints and viewport metadata still match.
 */
object UiRefRegistry {
    private const val TTL_MS = 30_000L
    private const val MAX_FRAMES = 12
    private val frames = ConcurrentHashMap<String, FrameEntry>()
    private val order = java.util.concurrent.atomic.AtomicLong(0)

    /** Registers a freshly captured UI snapshot. Oldest entries are evicted when over the bound. */
    fun register(snapshot: UiSnapshot) {
        cleanup()
        frames[snapshot.frameId] = FrameEntry(snapshot, System.currentTimeMillis(), order.incrementAndGet())
        while (frames.size > MAX_FRAMES) {
            val oldest = frames.entries.minByOrNull { it.value.order } ?: break
            frames.remove(oldest.key)
        }
    }

    fun get(frameId: String): UiSnapshot? {
        cleanup()
        return frames[frameId]?.snapshot
    }

    fun latest(): UiSnapshot? {
        cleanup()
        return frames.values.maxByOrNull { it.order }?.snapshot
    }

    /** Returns the most recent snapshot older than `currentFrameId` for default diff behavior. */
    fun previous(currentFrameId: String?): UiSnapshot? {
        cleanup()
        val ordered = frames.values.sortedByDescending { it.order }
        if (currentFrameId == null) return ordered.getOrNull(1)?.snapshot
        val current = frames[currentFrameId]
        return ordered.firstOrNull { it.snapshot.frameId != currentFrameId && (current == null || it.order < current.order) }?.snapshot
    }

    fun frameCount(): Int {
        cleanup()
        return frames.size
    }

    /**
     * Resolves a ref against the supplied freshly captured snapshot.
     * Rejects missing/expired frames, viewport or package changes, fingerprint changes and node identity drift.
     */
    fun resolve(ref: String, frameId: String?, current: UiSnapshot): RefResolution {
        cleanup()
        val record = if (frameId != null) {
            frames[frameId]?.takeIf { it.snapshot.frameId == frameId }
                ?: return RefResolution(
                    error = CodexToolException(
                        CodexErrorCode.STALE_FRAME,
                        "Unknown or expired frameId: $frameId",
                        JSONObject().put("ref", ref).put("frameId", frameId).put("currentFrameId", current.frameId),
                    ),
                )
        } else {
            val latest = latest()
            val latestEntry = latest?.let { frames[it.frameId] }?.takeIf { entry ->
                entry.snapshot.nodes.any { it.ref == ref }
            }
            if (latestEntry == null) {
                return RefResolution(
                    error = CodexToolException(
                        CodexErrorCode.STALE_REFERENCE,
                        "Element reference $ref is stale: no recent snapshot contains it",
                        JSONObject().put("ref", ref).put("currentFrameId", current.frameId),
                    ),
                )
            }
            val latestIdentity = latestEntry.snapshot.nodes.first { it.ref == ref }.identity
            val conflicting = frames.values.any { entry ->
                entry.snapshot.frameId != latestEntry.snapshot.frameId &&
                    entry.snapshot.nodes.firstOrNull { it.ref == ref }?.let { it.identity != latestIdentity } == true
            }
            if (conflicting) {
                return RefResolution(
                    error = CodexToolException(
                        CodexErrorCode.STALE_REFERENCE,
                        "Element reference $ref exists in multiple frames with different targets; provide frameId",
                        JSONObject().put("ref", ref).put("currentFrameId", current.frameId),
                    ),
                )
            }
            latestEntry
        }
        val stored = record.snapshot
        fun stale(reason: String): RefResolution = RefResolution(
            error = CodexToolException(
                CodexErrorCode.STALE_REFERENCE,
                "Element reference $ref is stale: $reason",
                JSONObject()
                    .put("ref", ref)
                    .put("frameId", stored.frameId)
                    .put("currentFrameId", current.frameId)
                    .put("reason", reason),
            ),
        )
        if (stored.displayWidth != current.displayWidth ||
            stored.displayHeight != current.displayHeight ||
            stored.rotation != current.rotation
        ) {
            return stale("display size or rotation changed")
        }
        if (stored.packageName != current.packageName) {
            return stale("foreground package changed")
        }
        if (stored.windowId != current.windowId) {
            return stale("active window changed")
        }
        if (stored.windowLeft != current.windowLeft ||
            stored.windowTop != current.windowTop ||
            stored.windowRight != current.windowRight ||
            stored.windowBottom != current.windowBottom
        ) {
            return stale("window bounds changed")
        }
        if (stored.fingerprint != current.fingerprint) {
            return stale("UI changed since frame ${stored.frameId}")
        }
        val storedNode = stored.nodes.firstOrNull { it.ref == ref }
            ?: return stale("reference does not belong to frame ${stored.frameId}")
        val freshNode = current.nodeByIndex(storedNode.index)
            ?: return stale("node no longer exists")
        if (freshNode.ref != ref || freshNode.identity != storedNode.identity) {
            return stale("node identity no longer matches")
        }
        if (!current.isUsable(freshNode)) {
            return stale("node is no longer visible")
        }
        return RefResolution(node = freshNode, frame = stored)
    }

    /** Rejects an explicit frameId whose viewport/fingerprint no longer matches the current snapshot. */
    fun validateFrame(frameId: String, current: UiSnapshot): CodexToolException? {
        cleanup()
        val stored = frames[frameId]?.snapshot
            ?: return CodexToolException(
                CodexErrorCode.STALE_FRAME,
                "Unknown or expired frameId: $frameId",
                JSONObject().put("frameId", frameId),
            )
        if (stored.displayWidth != current.displayWidth ||
            stored.displayHeight != current.displayHeight ||
            stored.rotation != current.rotation ||
            stored.packageName != current.packageName ||
            stored.windowId != current.windowId ||
            stored.fingerprint != current.fingerprint
        ) {
            return CodexToolException(
                CodexErrorCode.STALE_FRAME,
                "Frame $frameId is stale: display, window, package or UI changed",
                JSONObject()
                    .put("frameId", frameId)
                    .put("currentFrameId", current.frameId)
                    .put("fingerprintBefore", stored.fingerprint)
                    .put("fingerprintAfter", current.fingerprint),
            )
        }
        return null
    }

    /** Drops all snapshots (used by tests and service teardown). */
    fun clear() {
        frames.clear()
    }

    private fun cleanup() {
        val cutoff = System.currentTimeMillis() - TTL_MS
        frames.entries.removeIf { it.value.createdAt < cutoff }
    }

    private data class FrameEntry(val snapshot: UiSnapshot, val createdAt: Long, val order: Long)
}
