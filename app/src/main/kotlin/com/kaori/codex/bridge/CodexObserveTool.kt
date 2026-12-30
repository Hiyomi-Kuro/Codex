package com.kaori.codex.bridge

import android.graphics.Bitmap
import android.os.Build
import com.kaori.codex.accessibility.UiTreeOptions
import com.kaori.codex.protocol.CodexErrorCode
import com.kaori.codex.protocol.CodexProtocol
import com.kaori.codex.protocol.CodexStats
import com.kaori.codex.protocol.CodexToolException
import com.kaori.codex.screen.CodexImageUtils
import com.kaori.codex.screen.CodexMarkAnnotator
import com.kaori.codex.screen.CodexMediaStore
import com.kaori.codex.screen.CodexScreenEngine
import com.kaori.codex.ui.CodexSelector
import com.kaori.codex.ui.UiRefRegistry
import com.kaori.codex.ui.UiSnapshot
import org.json.JSONArray
import org.json.JSONObject
import java.util.UUID

/** Unified observation tool combining accessibility, screenshot, OCR, refs and Set-of-Marks annotations. */
object CodexObserveTool {
    fun observe(
        service: CodexAccessibilityService,
        args: Map<String, String>,
    ): JSONObject {
        return try {
        val wantAccessibility = args["accessibility"]?.lowercase()?.toBooleanStrictOrNull() ?: true
        val wantScreenshot = args["screenshot"]?.lowercase()?.toBooleanStrictOrNull() ?: false
        val annotationsRequested = args["annotations"]?.lowercase()?.toBooleanStrictOrNull() ?: false
        val ocrMode = (args["ocr"] ?: "false").lowercase()
        val wantOcrRequested = ocrMode !in setOf("false", "off", "none", "")
        if (wantOcrRequested) {
            validateOcrMode(ocrMode)
        }
        val format = (args["format"] ?: "png").lowercase()
        if (format !in setOf("png", "jpeg", "jpg", "webp")) {
            return CodexProtocol.error(CodexErrorCode.INVALID_ARGUMENT, "Unsupported image format: $format")
        }
        val quality = (args["quality"]?.toIntOrNull() ?: 90).coerceIn(1, 100)
        val requestedWidth = args["width"]?.toIntOrNull()?.also {
            require(it in 16..8192) { "width must be between 16 and 8192" }
        }
        val requestedHeight = args["height"]?.toIntOrNull()?.also {
            require(it in 16..8192) { "height must be between 16 and 8192" }
        }
        val maxDimension = args["maxDimension"]?.toIntOrNull()?.also {
            require(it in 16..8192) { "maxDimension must be between 16 and 8192" }
        }
        val region = CodexOcrGeometry.region(args)
        var wantOcr = wantOcrRequested
        var precomputedOcr: JSONObject? = null
        val compact = args["compact"]?.lowercase()?.toBooleanStrictOrNull() ?: false
        val inline = args["inline"]?.lowercase()?.toBooleanStrictOrNull() ?: false
        val options = UiTreeOptions(
            maxDepth = 32,
            maxNodes = 600,
            assignRefs = true,
        )
        val generatedFrameId = "frame-" + UUID.randomUUID().toString().take(12)
        val firstTree = CodexUiTools.collectTree(service, options, generatedFrameId)
            ?: return CodexProtocol.error(CodexErrorCode.ACCESSIBILITY_UNAVAILABLE, "No active accessibility window")
        val firstSnapshot = firstTree.snapshot
        CodexUiTools.foregroundError(firstSnapshot, args)?.let { return it }
        if (wantOcr && ocrMode == "auto") {
            val accessibleTextCount = firstSnapshot.nodes.count { it.visible && !it.text.isNullOrBlank() }
            if (accessibleTextCount >= 3) {
                wantOcr = false
                precomputedOcr = JSONObject()
                    .put("ok", true)
                    .put("skipped", true)
                    .put("reason", "accessibility_text_sufficient")
                    .put("accessibleTextNodes", accessibleTextCount)
                    .put("frameId", firstSnapshot.frameId)
            }
        }
        val needBitmap = wantScreenshot || annotationsRequested || wantOcr
        val expectedGeometry = geometryOf(firstSnapshot)
        var snapshot = firstSnapshot
        var frame: CachedFrame? = null
        var frameReused = false
        var captureError: String? = null
        var cachedBitmapFrameId: String? = null
        if (needBitmap) {
            val reusable = CodexFrameCache.reusable(expectedGeometry, firstSnapshot.fingerprint)
            if (reusable != null) {
                frame = reusable
                frameReused = true
                cachedBitmapFrameId = reusable.frameId
                snapshot = firstSnapshot.copy(frameId = reusable.frameId)
                CodexStats.recordCacheHit("ui.frame")
            } else {
                CodexStats.recordCacheMiss("ui.frame")
                try {
                    val captured = CodexScreenEngine.captureRaw(service, service)
                    try {
                        require(captured.geometry.sameViewport(expectedGeometry)) {
                            "Captured screenshot coordinate space does not match the accessibility snapshot"
                        }
                        val verifyTree = CodexUiTools.collectTree(service, options, "check-" + UUID.randomUUID().toString().take(8))
                            ?: throw IllegalStateException("Accessibility window disappeared during capture")
                        val verify = verifyTree.snapshot
                        require(verify.fingerprint == firstSnapshot.fingerprint) {
                            "UI fingerprint changed while capturing the observation frame"
                        }
                        require(verify.packageName == firstSnapshot.packageName &&
                            verify.windowId == firstSnapshot.windowId &&
                            verify.rotation == firstSnapshot.rotation &&
                            verify.displayWidth == firstSnapshot.displayWidth &&
                            verify.displayHeight == firstSnapshot.displayHeight
                        ) {
                            "Window, package or rotation changed while capturing the observation frame"
                        }
                        snapshot = firstSnapshot
                        frame = CodexFrameCache.store(
                            snapshot.frameId,
                            captured.bitmap,
                            expectedGeometry,
                            snapshot.fingerprint,
                            captured.backend,
                        )
                    } catch (exception: Exception) {
                        if (!captured.bitmap.isRecycled) captured.bitmap.recycle()
                        throw exception
                    }
                } catch (exception: Exception) {
                    captureError = exception.message ?: exception.javaClass.simpleName
                    if (!wantAccessibility) {
                        return CodexProtocol.error(
                            CodexErrorCode.BACKEND_UNAVAILABLE,
                            "Screen capture failed: $captureError",
                        )
                    }
                }
            }
        }
        CodexUiTools.registerSnapshot(snapshot)
        val result = JSONObject()
            .put("ok", true)
            .put("action", "observe")
            .put("executed", true)
            .put("verified", true)
            .put("frameId", snapshot.frameId)
            .put("fingerprint", snapshot.fingerprint)
            .put("timestamp", snapshot.capturedAt)
            .put("rotation", snapshot.rotation)
            .put("package", snapshot.packageName ?: JSONObject.NULL)
            .put("windowId", snapshot.windowId)
            .put("windowClass", snapshot.className ?: JSONObject.NULL)
            .put("coordinateSpace", "display")
            .put("displaySize", JSONObject()
                .put("width", snapshot.displayWidth)
                .put("height", snapshot.displayHeight))
            .put("windowBounds", JSONObject()
                .put("left", snapshot.windowLeft)
                .put("top", snapshot.windowTop)
                .put("right", snapshot.windowRight)
                .put("bottom", snapshot.windowBottom))
            .put("windowInsets", JSONObject()
                .put("left", snapshot.windowLeft)
                .put("top", snapshot.windowTop)
                .put("right", snapshot.displayWidth - snapshot.windowRight)
                .put("bottom", snapshot.displayHeight - snapshot.windowBottom))
            .put("frame", JSONObject()
                .put("id", snapshot.frameId)
                .put("width", snapshot.displayWidth)
                .put("height", snapshot.displayHeight)
                .put("rotation", snapshot.rotation)
                .put("coordinateSpace", "display")
                .put("package", snapshot.packageName ?: JSONObject.NULL))
            .put("foreground", JSONObject()
                .put("package", snapshot.packageName ?: JSONObject.NULL)
                .put("windowClass", snapshot.className ?: JSONObject.NULL)
                .put("windowId", snapshot.windowId))
            .put("refCount", snapshot.refNodes().size)
            .put("truncated", snapshot.truncated)
            .put("frameReused", frameReused)
            .put("cachedBitmapFrameId", cachedBitmapFrameId ?: JSONObject.NULL)
        if (captureError != null) {
            result.put("partial", true).put("screenshotError", captureError)
        }
        if (wantAccessibility) {
            result.put("accessibility", formatAccessibility(snapshot, args, compact))
        } else {
            result.put("accessibility", JSONObject.NULL)
        }
        val ocrResult = when {
            precomputedOcr != null -> JSONObject(precomputedOcr.toString()).put("frameId", snapshot.frameId)
            wantOcr -> {
                if (frame == null) {
                    CodexProtocol.error(
                        CodexErrorCode.BACKEND_UNAVAILABLE,
                        captureError ?: "Screenshot frame is unavailable for OCR",
                    )
                } else {
                    runOcr(service, frame, snapshot, region, args, ocrMode)
                }
            }
            else -> JSONObject.NULL
        }
        result.put("ocr", ocrResult)
        var screenshot: JSONObject? = null
        var annotations: JSONObject? = null
        if (frame != null && (wantScreenshot || annotationsRequested)) {
            if (wantScreenshot) {
                screenshot = renderMedia(
                    service = service,
                    frame = frame,
                    snapshot = snapshot,
                    region = region,
                    format = format,
                    quality = quality,
                    requestedWidth = requestedWidth,
                    requestedHeight = requestedHeight,
                    maxDimension = maxDimension,
                    annotated = false,
                    inline = inline,
                    requestedPath = args["path"]?.takeIf { it.isNotBlank() },
                )
            }
            if (annotationsRequested) {
                annotations = renderMedia(
                    service = service,
                    frame = frame,
                    snapshot = snapshot,
                    region = region,
                    format = format,
                    quality = quality,
                    requestedWidth = requestedWidth,
                    requestedHeight = requestedHeight,
                    maxDimension = maxDimension,
                    annotated = true,
                    inline = inline,
                    requestedPath = args["path"]?.takeIf { it.isNotBlank() },
                )
            }
        } else if (wantScreenshot || annotationsRequested) {
            val error = CodexProtocol.error(
                CodexErrorCode.BACKEND_UNAVAILABLE,
                captureError ?: "Screenshot frame is unavailable",
            )
            if (wantScreenshot) screenshot = error
            if (annotationsRequested) annotations = error
        }
        result.put("screenshot", screenshot ?: JSONObject.NULL)
            .put("annotations", annotations ?: JSONObject.NULL)
        result
    } catch (exception: CodexToolException) {
        CodexUiTools.codexError(exception)
    } catch (exception: IllegalArgumentException) {
        CodexProtocol.error(CodexErrorCode.INVALID_ARGUMENT, exception.message ?: "Invalid argument")
    } catch (exception: Exception) {
        CodexProtocol.error(CodexErrorCode.INTERNAL_ERROR, exception.message ?: exception.javaClass.simpleName)
    }
    }

    private fun validateOcrMode(mode: String) {
        if (mode !in setOf("true", "auto", "zh", "en", "ja")) {
            throw CodexToolException(
                CodexErrorCode.INVALID_ARGUMENT,
                "ocr must be false, true, auto, zh, en, or ja",
            )
        }
    }

    private fun geometryOf(snapshot: UiSnapshot): DisplayGeometry = DisplayGeometry(
        width = snapshot.displayWidth,
        height = snapshot.displayHeight,
        rotation = snapshot.rotation,
        windowLeft = snapshot.windowLeft,
        windowTop = snapshot.windowTop,
        windowRight = snapshot.windowRight,
        windowBottom = snapshot.windowBottom,
        packageName = snapshot.packageName,
    )

    private fun formatAccessibility(
        snapshot: UiSnapshot,
        args: Map<String, String>,
        compact: Boolean,
    ): JSONObject {
        val selector = if (CodexSelector.hasSelector(args)) CodexSelector.parse(args) else null
        val interactiveOnly = args["interactiveOnly"]?.lowercase()?.toBooleanStrictOrNull() ?: false
        val includeInvisible = args["includeInvisible"]?.lowercase()?.toBooleanStrictOrNull() ?: false
        val limit = (args["limit"]?.toIntOrNull() ?: 600).coerceIn(1, 600)
        val offset = (args["offset"]?.toIntOrNull() ?: 0).coerceAtLeast(0)
        val fields = args["fields"]?.split(',')?.map { it.trim() }?.filter { it.isNotEmpty() }?.toSet()
        val filtered = snapshot.nodes.filter { node ->
            if (!includeInvisible && !snapshot.isUsable(node)) return@filter false
            if (interactiveOnly && !node.interactive) return@filter false
            selector == null || selector.matches(snapshot, node)
        }
        val page = filtered.drop(offset).take(limit)
        val result = JSONObject()
            .put("frameId", snapshot.frameId)
            .put("fingerprint", snapshot.fingerprint)
            .put("package", snapshot.packageName ?: JSONObject.NULL)
            .put("windowId", snapshot.windowId)
            .put("compact", compact)
            .put("offset", offset)
            .put("limit", limit)
            .put("total", filtered.size)
            .put("count", page.size)
            .put("truncated", snapshot.truncated || offset + page.size < filtered.size)
        if (compact) {
            val lines = JSONArray()
            page.forEach { lines.put(it.compactLine()) }
            result.put("compact", lines)
            result.put("text", page.joinToString("\n") { it.compactLine() })
        } else {
            val nodes = JSONArray()
            page.forEach { nodes.put(CodexUiTools.nodeJson(it, snapshot, fields)) }
            result.put("nodes", nodes)
        }
        return result
    }

    private fun runOcr(
        service: CodexAccessibilityService,
        frame: CachedFrame,
        snapshot: UiSnapshot,
        region: NormalizedRegion,
        args: Map<String, String>,
        mode: String,
    ): JSONObject {
        val language = when (mode) {
            "true", "auto" -> "zh"
            else -> mode
        }
        if (mode == "auto") {
            val accessibleTextCount = snapshot.nodes.count { it.visible && !it.text.isNullOrBlank() }
            if (accessibleTextCount >= 3) {
                return JSONObject()
                    .put("ok", true)
                    .put("skipped", true)
                    .put("reason", "accessibility_text_sufficient")
                    .put("accessibleTextNodes", accessibleTextCount)
                    .put("frameId", snapshot.frameId)
            }
        }
        val ocrArgs = HashMap<String, String>()
        for (key in listOf("left", "top", "right", "bottom", "maxDimension", "expectedText", "expectedNotText")) {
            args[key]?.let { ocrArgs[key] = it }
        }
        ocrArgs["language"] = language
        val key = CodexFrameCache.ocrKey(ocrArgs)
        frame.ocrCache[key]?.let { cached ->
            CodexStats.recordCacheHit("ui.ocr")
            return JSONObject(cached.toString())
                .put("cached", true)
                .put("frameId", snapshot.frameId)
        }
        CodexStats.recordCacheMiss("ui.ocr")
        val result = CodexOcr.analyze(frame.bitmap, frame.geometry, ocrArgs, snapshot.frameId, region)
        if (result.optBoolean("ok")) {
            frame.ocrCache[key] = JSONObject(result.toString())
        }
        return result
    }

    private fun renderMedia(
        service: CodexAccessibilityService,
        frame: CachedFrame,
        snapshot: UiSnapshot,
        region: NormalizedRegion,
        format: String,
        quality: Int,
        requestedWidth: Int?,
        requestedHeight: Int?,
        maxDimension: Int?,
        annotated: Boolean,
        inline: Boolean,
        requestedPath: String?,
    ): JSONObject {
        val cacheKey = listOf(
            annotated, region.left, region.top, region.right, region.bottom,
            requestedWidth, requestedHeight, maxDimension, format, quality, inline, requestedPath,
        ).joinToString("|")
        frame.mediaCache[cacheKey]?.let { cached ->
            val path = cached.optString("path")
            val exists = path.isNotBlank() &&
                CodexFileStore.exists(service, mapOf("path" to path)).optBoolean("exists")
            if (exists) {
                CodexStats.recordCacheHit("screen.media")
                return JSONObject(cached.toString()).put("cached", true)
            }
        }
        CodexStats.recordCacheMiss("screen.media")
        var working: Bitmap? = null
        var annotatedResult: JSONObject? = null
        var annotatedBitmap: Bitmap? = null
        return try {
            working = CodexImageUtils.transform(
                frame.bitmap,
                region,
                requestedWidth,
                requestedHeight,
                maxDimension,
                forceCopy = true,
            )
            val outputBitmap: Bitmap = if (annotated) {
                val annotation = CodexMarkAnnotator.annotate(working, snapshot, region)
                annotatedResult = annotation
                (annotation.remove("bitmap") as? Bitmap)?.also { annotatedBitmap = it }
                    ?: throw IllegalStateException("Set-of-Marks annotation produced no bitmap")
            } else {
                working
            }
            val bytes = CodexImageUtils.encode(outputBitmap, format, quality)
            val destination = if (requestedPath != null) {
                if (annotated) {
                    val dot = requestedPath.lastIndexOf('.')
                    if (dot > requestedPath.lastIndexOf('/')) {
                        requestedPath.substring(0, dot) + "-marks" + requestedPath.substring(dot)
                    } else {
                        requestedPath + "-marks"
                    }
                } else {
                    requestedPath
                }
            } else {
                CodexMediaStore.defaultRelativePath(if (annotated) "annotated" else "screen", format)
            }
            val saved = CodexMediaStore.save(
                context = service,
                bytes = bytes,
                relativePath = destination,
                format = if (format == "jpg") "jpeg" else format,
                quality = quality,
                width = outputBitmap.width,
                height = outputBitmap.height,
                annotated = annotated,
                marks = annotatedResult?.optInt("marks"),
                inline = inline,
                overwrite = true,
            )
            if (!saved.optBoolean("ok")) {
                return saved
            }
            saved.put("cached", false)
            annotatedResult?.let { annotation ->
                saved.put("marks", annotation.optInt("marks"))
                    .put("labelsDrawn", annotation.optInt("labelsDrawn"))
                    .put("labelsSkippedForOverlap", annotation.optInt("labelsSkippedForOverlap"))
            }
            frame.mediaCache[cacheKey] = JSONObject(saved.toString())
            saved
        } finally {
            if (annotatedBitmap != null && annotatedBitmap !== working && !annotatedBitmap!!.isRecycled) {
                annotatedBitmap!!.recycle()
            }
            if (working != null && !working!!.isRecycled) working!!.recycle()
        }
    }
}