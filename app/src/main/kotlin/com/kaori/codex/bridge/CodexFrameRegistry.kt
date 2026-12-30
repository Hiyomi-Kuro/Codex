package com.kaori.codex.bridge

import java.util.UUID
import java.util.concurrent.ConcurrentHashMap

/** Keeps OCR/UI frame metadata in memory so stale normalized coordinates can be rejected. */
object CodexFrameRegistry {
    /** Registers an OCR/template frame without retaining any pixels and returns its short-lived opaque ID. */
    fun register(geometry: DisplayGeometry): String {
        cleanup()
        val frameId = UUID.randomUUID().toString()
        frames[frameId] = Entry(geometry, System.currentTimeMillis())
        return frameId
    }

    /** Registers a raw capture frame using a caller-provided ID (geometry validation only). */
    fun registerWithId(frameId: String, geometry: DisplayGeometry) {
        cleanup()
        frames[frameId] = Entry(geometry, System.currentTimeMillis())
    }

    /** Registers a UI observation frame bound to its accessibility fingerprint and window ID. */
    fun registerUi(geometry: DisplayGeometry, fingerprint: String, windowId: Int): String {
        val id = UUID.randomUUID().toString()
        registerUiWithId(id, geometry, fingerprint, windowId)
        return id
    }

    /** Registers a UI frame using a caller-provided frame ID shared with the UI snapshot registry. */
    fun registerUiWithId(frameId: String, geometry: DisplayGeometry, fingerprint: String, windowId: Int) {
        cleanup()
        frames[frameId] = Entry(
            geometry = geometry,
            createdAt = System.currentTimeMillis(),
            fingerprint = fingerprint,
            windowId = windowId,
        )
    }

    /** Rejects frame metadata that no longer matches the current display or foreground window. */
    fun validate(args: Map<String, String>, current: DisplayGeometry): String? =
        validate(args, current, null, null)

    /** Validates frame geometry/package and, for UI frames, the accessibility fingerprint and window ID. */
    fun validate(
        args: Map<String, String>,
        current: DisplayGeometry,
        currentFingerprint: String?,
        currentWindowId: Int?,
    ): String? {
        cleanup()
        val frameId = args["frameId"] ?: args["ocrFrameId"]
        val registered = frameId?.let { frames[it] }
            ?: if (frameId != null) {
                return "Unknown or expired OCR frameId"
            } else {
                null
            }
        val expected = registered?.geometry ?: metadata(args) ?: return null
        if (!sameCoordinateSpace(expected, current) ||
            (expected.packageName != null && expected.packageName != current.packageName)
        ) {
            return "OCR frame is stale: display rotation, size, window bounds, or foreground package changed"
        }
        if (registered != null) {
            if (registered.fingerprint != null &&
                currentFingerprint != null &&
                registered.fingerprint != currentFingerprint
            ) {
                return "Frame is stale: foreground UI changed since the frame was captured"
            }
            if (registered.windowId != null &&
                currentWindowId != null &&
                registered.windowId != currentWindowId
            ) {
                return "Frame is stale: active accessibility window changed"
            }
        }
        return null
    }

    /** Validates a UI frame and returns a structured reason when it is expired or stale. */
    fun validateStrict(
        frameId: String,
        current: DisplayGeometry,
        currentFingerprint: String?,
        currentWindowId: Int?,
    ): String? = validate(
        mapOf("frameId" to frameId),
        current,
        currentFingerprint,
        currentWindowId,
    )

    private fun metadata(args: Map<String, String>): DisplayGeometry? {
        if (FRAME_KEYS.none(args::containsKey)) {
            return null
        }
        val width = args["frameWidth"]?.toIntOrNull()
            ?: throw IllegalArgumentException("Invalid OCR frameWidth")
        val height = args["frameHeight"]?.toIntOrNull()
            ?: throw IllegalArgumentException("Invalid OCR frameHeight")
        val rotation = args["frameRotation"]?.toIntOrNull()
            ?: throw IllegalArgumentException("Invalid OCR frameRotation")
        require(width > 0 && height > 0) { "Invalid OCR frame dimensions" }
        require(rotation in 0..3) { "Invalid OCR frameRotation" }
        val windowLeft = args["frameWindowLeft"]?.toIntOrNull() ?: 0
        val windowTop = args["frameWindowTop"]?.toIntOrNull() ?: 0
        val windowRight = args["frameWindowRight"]?.toIntOrNull() ?: width
        val windowBottom = args["frameWindowBottom"]?.toIntOrNull() ?: height
        require(windowLeft in 0..width && windowTop in 0..height) {
            "Invalid OCR frame window origin"
        }
        require(windowRight in windowLeft..width && windowBottom in windowTop..height) {
            "Invalid OCR frame window bounds"
        }
        return DisplayGeometry(
            width,
            height,
            rotation,
            windowLeft,
            windowTop,
            windowRight,
            windowBottom,
            args["framePackage"],
        )
    }

    private fun sameCoordinateSpace(expected: DisplayGeometry, current: DisplayGeometry): Boolean =
        expected.width == current.width &&
            expected.height == current.height &&
            expected.rotation == current.rotation &&
            expected.windowLeft == current.windowLeft &&
            expected.windowTop == current.windowTop &&
            expected.windowRight == current.windowRight &&
            expected.windowBottom == current.windowBottom

    private fun cleanup() {
        val cutoff = System.currentTimeMillis() - FRAME_TTL_MS
        frames.entries.removeIf { it.value.createdAt < cutoff }
        if (frames.size > MAX_FRAMES) {
            frames.entries.sortedBy { it.value.createdAt }
                .take(frames.size - MAX_FRAMES)
                .forEach { frames.remove(it.key) }
        }
    }

    private data class Entry(
        val geometry: DisplayGeometry,
        val createdAt: Long,
        val fingerprint: String? = null,
        val windowId: Int? = null,
    )

    private val frames = ConcurrentHashMap<String, Entry>()
    private val FRAME_KEYS = setOf(
        "frameWidth",
        "frameHeight",
        "frameRotation",
        "frameWindowLeft",
        "frameWindowTop",
        "frameWindowRight",
        "frameWindowBottom",
        "framePackage",
    )
    private const val FRAME_TTL_MS = 30_000L
    private const val MAX_FRAMES = 256
}
