package com.kaori.codex.bridge

import android.graphics.Bitmap
import org.json.JSONObject
import java.util.concurrent.ConcurrentHashMap

/** One short-lived captured frame. Holds one bitmap for reuse within the same valid frame. */
class CachedFrame(
    val frameId: String,
    val bitmap: Bitmap,
    val geometry: DisplayGeometry,
    val fingerprint: String,
    val createdAt: Long,
    val backend: String = "accessibility",
) {
    val ocrCache = ConcurrentHashMap<String, JSONObject>()
    val mediaCache = ConcurrentHashMap<String, JSONObject>()
}

/** Bounded single-frame cache that recycles replaced bitmaps and never outlives its validity window. */
object CodexFrameCache {
    private const val TTL_MS = 10_000L
    private val lock = Any()
    private var current: CachedFrame? = null

    /** Returns the current cached frame if its ID/fingerprint/geometry still match and TTL is fresh. */
    fun reusable(
        geometry: DisplayGeometry,
        fingerprint: String,
        frameId: String? = null,
    ): CachedFrame? = synchronized(lock) {
        val cached = current ?: return null
        if (System.currentTimeMillis() - cached.createdAt > TTL_MS) {
            invalidateLocked()
            return null
        }
        if (frameId != null && cached.frameId != frameId) return null
        if (cached.fingerprint != fingerprint) return null
        if (!cached.geometry.sameViewport(geometry)) return null
        cached
    }

    /** Stores a new frame, recycling any previously cached bitmap. */
    fun store(
        frameId: String,
        bitmap: Bitmap,
        geometry: DisplayGeometry,
        fingerprint: String,
        backend: String = "accessibility",
    ): CachedFrame = synchronized(lock) {
        val existing = current
        if (existing != null && existing.frameId == frameId &&
            existing.fingerprint == fingerprint && existing.bitmap === bitmap
        ) {
            return existing
        }
        if (existing != null && existing.bitmap !== bitmap && !existing.bitmap.isRecycled) {
            existing.bitmap.recycle()
        }
        val frame = CachedFrame(frameId, bitmap, geometry, fingerprint, System.currentTimeMillis(), backend)
        current = frame
        frame
    }

    fun get(frameId: String): CachedFrame? = synchronized(lock) {
        val cached = current ?: return null
        if (cached.frameId != frameId) return null
        if (System.currentTimeMillis() - cached.createdAt > TTL_MS) {
            invalidateLocked()
            return null
        }
        cached
    }

    fun latest(): CachedFrame? = synchronized(lock) { current }

    fun invalidate() = synchronized(lock) { invalidateLocked() }

    private fun invalidateLocked() {
        current?.bitmap?.let { if (!it.isRecycled) it.recycle() }
        current = null
    }

    fun ocrKey(args: Map<String, String>): String = listOf(
        args["language"] ?: "zh",
        args["maxDimension"] ?: "1600",
        args["left"] ?: "0",
        args["top"] ?: "0",
        args["right"] ?: "1",
        args["bottom"] ?: "1",
        args["expectedText"] ?: "",
        args["expectedNotText"] ?: "",
    ).joinToString("|")
}
