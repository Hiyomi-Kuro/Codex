package com.kaori.codex.bridge

import android.content.Context
import android.graphics.Bitmap
import android.os.Build
import android.util.DisplayMetrics
import android.view.WindowManager
import com.kaori.codex.accessibility.UiTreeOptions
import com.kaori.codex.protocol.CodexErrorCode
import com.kaori.codex.protocol.CodexProtocol
import com.kaori.codex.protocol.CodexStats
import com.kaori.codex.screen.CodexImageDiff
import com.kaori.codex.screen.CodexImageUtils
import com.kaori.codex.screen.CodexMarkAnnotator
import com.kaori.codex.screen.CodexMediaStore
import com.kaori.codex.screen.CodexScreenEngine
import com.kaori.codex.ui.UiSnapshot
import org.json.JSONObject
import java.util.UUID

/** Implements generic screen capture, crop, thumbnail, info and diff tools. */
object CodexScreenTools {
    fun capture(context: Context, args: Map<String, String>): JSONObject {
        return try {
        val service = CodexAccessibilityService.connected()
        val format = validateFormat(args["format"] ?: "png")
        val quality = (args["quality"]?.toIntOrNull() ?: 90).coerceIn(1, 100)
        val requestedWidth = positiveDimension(args["width"], "width")
        val requestedHeight = positiveDimension(args["height"], "height")
        val maxDimension = positiveDimension(args["maxDimension"], "maxDimension")
        val region = CodexOcrGeometry.region(args)
        val inline = args["inline"]?.lowercase()?.toBooleanStrictOrNull() ?: false
        val annotations = args["annotations"]?.lowercase()?.toBooleanStrictOrNull() ?: false
        val useCache = args["useCache"]?.lowercase()?.toBooleanStrictOrNull() ?: true
        val requestedPath = args["path"]?.takeIf { it.isNotBlank() }
        if (annotations && service == null) {
            return CodexUiTools.unavailable("screen.capture")
        }
        var snapshot: UiSnapshot? = null
        var frame: CachedFrame? = null
        var frameId: String
        var backend: String
        var cachedFrame = false
        if (service != null) {
            val generatedFrameId = "frame-" + UUID.randomUUID().toString().take(12)
            val tree = CodexUiTools.collectTree(service, UiTreeOptions(assignRefs = annotations), generatedFrameId)
                ?: return CodexUiTools.unavailable("screen.capture")
            val first = tree.snapshot
            CodexUiTools.foregroundError(first, args)?.let { return it }
            val geometry = geometryOf(first)
            val reusable = if (useCache) CodexFrameCache.reusable(geometry, first.fingerprint) else null
            if (reusable != null) {
                frame = reusable
                cachedFrame = true
                frameId = reusable.frameId
                snapshot = first.copy(frameId = frameId)
                backend = reusable.backend
                CodexStats.recordCacheHit("screen.capture")
            } else {
                CodexStats.recordCacheMiss("screen.capture")
                val captured = CodexScreenEngine.captureRaw(context, service)
                try {
                    require(captured.geometry.sameViewport(geometry)) {
                        "Captured screenshot coordinate space does not match the accessibility snapshot"
                    }
                    val verifyTree = CodexUiTools.collectTree(service, UiTreeOptions(assignRefs = false), "check-" + UUID.randomUUID().toString().take(8))
                        ?: throw IllegalStateException("Accessibility window disappeared during capture")
                    require(verifyTree.snapshot.fingerprint == first.fingerprint) {
                        "UI fingerprint changed while capturing the screenshot"
                    }
                    frameId = first.frameId
                    snapshot = first
                    backend = captured.backend
                    frame = CodexFrameCache.store(frameId, captured.bitmap, geometry, first.fingerprint, captured.backend)
                } catch (exception: Exception) {
                    if (!captured.bitmap.isRecycled) captured.bitmap.recycle()
                    throw exception
                }
            }
            CodexUiTools.registerSnapshot(snapshot!!)
        } else {
            val captured = CodexScreenEngine.captureRaw(context, null)
            frameId = "frame-" + UUID.randomUUID().toString().take(12)
            backend = captured.backend
            CodexFrameRegistry.registerWithId(frameId, captured.geometry)
            frame = CachedFrame(frameId, captured.bitmap, captured.geometry, "", System.currentTimeMillis(), captured.backend)
        }
        val activeFrame = frame!!
        val mediaKey = mediaKey(region, requestedWidth, requestedHeight, maxDimension, format, quality, inline, annotations, requestedPath)
        val cachedMedia = if (useCache) activeFrame.mediaCache[mediaKey]?.let { cached ->
            val path = cached.optString("path")
            if (path.isNotBlank() && CodexFileStore.exists(context, mapOf("path" to path)).optBoolean("exists")) {
                CodexStats.recordCacheHit("screen.media")
                JSONObject(cached.toString()).put("cached", true)
            } else {
                CodexStats.recordCacheMiss("screen.media")
                null
            }
        } else {
            null
        }
        val media = cachedMedia ?: render(
            context = context,
            source = activeFrame.bitmap,
            snapshot = snapshot,
            region = region,
            width = requestedWidth,
            height = requestedHeight,
            maxDimension = maxDimension,
            format = format,
            quality = quality,
            inline = inline,
            annotations = annotations,
            requestedPath = requestedPath,
        ).also { if (it.optBoolean("ok")) activeFrame.mediaCache[mediaKey] = JSONObject(it.toString()) }
        if (!media.optBoolean("ok")) return media
        media
            .put("action", "screen.capture")
            .put("backend", backend)
            .put("frameId", frameId)
            .put("frameReused", cachedFrame)
            .put("executed", true)
            .put("verified", true)
            .put("displaySize", JSONObject().put("width", activeFrame.geometry.width).put("height", activeFrame.geometry.height))
            .put("rotation", activeFrame.geometry.rotation)
            .put("coordinateSpace", "display")
            .put("requestedRegion", JSONObject()
                .put("left", region.left)
                .put("top", region.top)
                .put("right", region.right)
                .put("bottom", region.bottom))
            .put("package", snapshot?.packageName ?: activeFrame.geometry.packageName ?: JSONObject.NULL)
    } catch (exception: IllegalArgumentException) {
        CodexProtocol.error(CodexErrorCode.INVALID_ARGUMENT, exception.message ?: "Invalid argument")
    } catch (exception: Exception) {
        CodexProtocol.error(
            if (exception.message?.contains("unavailable", ignoreCase = true) == true ||
                exception.message?.contains("failed", ignoreCase = true) == true
            ) CodexErrorCode.BACKEND_UNAVAILABLE else CodexErrorCode.INTERNAL_ERROR,
            exception.message ?: exception.javaClass.simpleName,
        )
    }
    }

    fun crop(context: Context, args: Map<String, String>): JSONObject {
        return try {
        val format = validateFormat(args["format"] ?: "png")
        val quality = (args["quality"]?.toIntOrNull() ?: 90).coerceIn(1, 100)
        val width = positiveDimension(args["width"], "width")
        val height = positiveDimension(args["height"], "height")
        val maxDimension = positiveDimension(args["maxDimension"], "maxDimension")
        val region = CodexOcrGeometry.region(args)
        val inline = args["inline"]?.lowercase()?.toBooleanStrictOrNull() ?: false
        val sourcePath = args["sourcePath"]?.takeIf { it.isNotBlank() }
        val requestedPath = args["path"]?.takeIf { it.isNotBlank() }
        val sourceBitmap: Bitmap
        val ownSource: Boolean
        if (sourcePath != null) {
            sourceBitmap = CodexImageUtils.decode(CodexFileStore.readBytes(context, sourcePath))
            ownSource = true
        } else {
            val captured = CodexScreenEngine.captureRaw(context, CodexAccessibilityService.connected())
            sourceBitmap = captured.bitmap
            ownSource = true
        }
        try {
            val result = render(
                context = context,
                source = sourceBitmap,
                snapshot = null,
                region = region,
                width = width,
                height = height,
                maxDimension = maxDimension,
                format = format,
                quality = quality,
                inline = inline,
                annotations = false,
                requestedPath = requestedPath,
                defaultPrefix = "crop",
            )
            if (result.optBoolean("ok")) {
                result.put("action", "screen.crop")
                    .put("source", if (sourcePath != null) "file" else "capture")
                    .put("sourcePath", sourcePath ?: JSONObject.NULL)
                    .put("executed", true)
                    .put("verified", true)
                    .put("coordinateSpace", "display")
            } else {
                result
            }
        } finally {
            if (ownSource && !sourceBitmap.isRecycled) sourceBitmap.recycle()
        }
    } catch (exception: IllegalArgumentException) {
        CodexProtocol.error(CodexErrorCode.INVALID_ARGUMENT, exception.message ?: "Invalid argument")
    } catch (exception: Exception) {
        CodexProtocol.error(CodexErrorCode.BACKEND_UNAVAILABLE, exception.message ?: exception.javaClass.simpleName)
    }
    }

    fun thumbnail(context: Context, args: Map<String, String>): JSONObject {
        val mutable = LinkedHashMap(args)
        if (!mutable.containsKey("maxDimension")) mutable["maxDimension"] = "512"
        if (!mutable.containsKey("format")) mutable["format"] = "jpeg"
        if (!mutable.containsKey("quality")) mutable["quality"] = "80"
        return crop(context, mutable).put("action", "screen.thumbnail")
    }

    fun info(context: Context): JSONObject {
        val service = CodexAccessibilityService.connected()
        val geometry = try {
            if (service != null) service.displayGeometryNow() else CodexDisplayGeometry.read(context)
        } catch (exception: Exception) {
            CodexDisplayGeometry.read(context)
        }
        val metrics = DisplayMetrics()
        @Suppress("DEPRECATION")
        val windowManager = context.getSystemService(Context.WINDOW_SERVICE) as? WindowManager
        @Suppress("DEPRECATION")
        windowManager?.defaultDisplay?.getRealMetrics(metrics)
        val adbReachable = runCatching { AdbServerClient.status().optBoolean("ok") }.getOrDefault(false)
        return JSONObject()
            .put("ok", true)
            .put("action", "screen.info")
            .put("executed", true)
            .put("verified", true)
            .put("displaySize", JSONObject().put("width", geometry.width).put("height", geometry.height))
            .put("reportedMetrics", JSONObject().put("width", metrics.widthPixels).put("height", metrics.heightPixels))
            .put("rotation", geometry.rotation)
            .put("density", metrics.density)
            .put("densityDpi", metrics.densityDpi)
            .put("xdpi", metrics.xdpi)
            .put("ydpi", metrics.ydpi)
            .put("refreshRate", runCatching {
                @Suppress("DEPRECATION")
                windowManager?.defaultDisplay?.refreshRate ?: JSONObject.NULL
            }.getOrDefault(JSONObject.NULL))
            .put("windowInsets", JSONObject()
                .put("left", geometry.windowLeft)
                .put("top", geometry.windowTop)
                .put("right", geometry.width - geometry.windowRight)
                .put("bottom", geometry.height - geometry.windowBottom))
            .put("coordinateSpace", "display")
            .put("accessibilityConnected", service != null)
            .put("capabilities", JSONObject()
                .put("accessibilityScreenshot", service != null && Build.VERSION.SDK_INT >= Build.VERSION_CODES.R)
                .put("accessibilityScreenshotMinSdk", 30)
                .put("adbScreencap", adbReachable)
                .put("adbScreenrecord", adbReachable && Build.VERSION.SDK_INT >= 19)
                .put("loopbackStream", true)
                .put("secureSurfaceBypass", false)
                .put("notes", "FLAG_SECURE, protected content and system capture consent restrictions are never bypassed"))
    }

    fun diff(context: Context, args: Map<String, String>): JSONObject {
        return try {
        val threshold = (args["threshold"]?.toIntOrNull() ?: 16).coerceIn(0, 255)
        val beforePath = args["beforePath"]?.takeIf { it.isNotBlank() }
        val beforeFrameId = args["beforeFrameId"]?.takeIf { it.isNotBlank() }
        val afterPath = args["afterPath"]?.takeIf { it.isNotBlank() }
        var beforeBitmap: Bitmap? = null
        var ownedBefore = false
        var afterBitmap: Bitmap? = null
        var ownedAfter = false
        try {
            when {
                beforePath != null -> {
                    beforeBitmap = CodexImageUtils.decode(CodexFileStore.readBytes(context, beforePath))
                    ownedBefore = true
                }
                beforeFrameId != null -> {
                    beforeBitmap = CodexFrameCache.get(beforeFrameId)?.bitmap
                        ?: return CodexProtocol.error(
                            CodexErrorCode.STALE_FRAME,
                            "Unknown or expired beforeFrameId: $beforeFrameId",
                        )
                }
                else -> return CodexProtocol.error(
                    CodexErrorCode.INVALID_ARGUMENT,
                    "beforePath or beforeFrameId is required",
                )
            }
            if (afterPath != null) {
                afterBitmap = CodexImageUtils.decode(CodexFileStore.readBytes(context, afterPath))
                ownedAfter = true
            } else {
                val captured = CodexScreenEngine.captureRaw(context, CodexAccessibilityService.connected())
                afterBitmap = captured.bitmap
                ownedAfter = true
            }
            if (beforeBitmap!!.width != afterBitmap!!.width || beforeBitmap.height != afterBitmap.height) {
                return CodexProtocol.error(
                    CodexErrorCode.INVALID_ARGUMENT,
                    "Images have different dimensions: ${beforeBitmap.width}x${beforeBitmap.height} vs " +
                        "${afterBitmap.width}x${afterBitmap.height}",
                )
            }
            val width = beforeBitmap.width
            val height = beforeBitmap.height
            val beforePixels = IntArray(width * height)
            val afterPixels = IntArray(width * height)
            beforeBitmap.getPixels(beforePixels, 0, width, 0, 0, width, height)
            afterBitmap.getPixels(afterPixels, 0, width, 0, 0, width, height)
            val diff = CodexImageDiff.compare(beforePixels, afterPixels, width, height, threshold)
            JSONObject()
                .put("ok", true)
                .put("action", "screen.diff")
                .put("executed", true)
                .put("verified", true)
                .put("width", diff.width)
                .put("height", diff.height)
                .put("threshold", threshold)
                .put("totalPixels", diff.totalPixels)
                .put("changedPixels", diff.changedPixels)
                .put("changedRatio", diff.changedRatio)
                .put("meanAbsoluteDifference", diff.meanAbsoluteDifference)
                .put("maxChannelDifference", diff.maxChannelDifference)
                .put("identical", diff.changedPixels == 0)
                .put("boundingBox", diff.boundingBox?.let { bounds ->
                    JSONObject()
                        .put("left", bounds.left)
                        .put("top", bounds.top)
                        .put("right", bounds.right)
                        .put("bottom", bounds.bottom)
                        .put("normalized", bounds.normalized(width, height))
                } ?: JSONObject.NULL)
        } finally {
            if (ownedBefore && beforeBitmap != null && !beforeBitmap.isRecycled) beforeBitmap.recycle()
            if (ownedAfter && afterBitmap != null && !afterBitmap.isRecycled) afterBitmap.recycle()
        }
    } catch (exception: IllegalArgumentException) {
        CodexProtocol.error(CodexErrorCode.INVALID_ARGUMENT, exception.message ?: "Invalid argument")
    } catch (exception: Exception) {
        CodexProtocol.error(CodexErrorCode.BACKEND_UNAVAILABLE, exception.message ?: exception.javaClass.simpleName)
    }
    }

    internal fun render(
        context: Context,
        source: Bitmap,
        snapshot: UiSnapshot?,
        region: NormalizedRegion,
        width: Int?,
        height: Int?,
        maxDimension: Int?,
        format: String,
        quality: Int,
        inline: Boolean,
        annotations: Boolean,
        requestedPath: String?,
        defaultPrefix: String = "screen",
    ): JSONObject {
        if (annotations && snapshot == null) {
            return CodexProtocol.error(
                CodexErrorCode.ACCESSIBILITY_UNAVAILABLE,
                "annotations require an accessibility snapshot",
            )
        }
        var working: Bitmap? = null
        var marked: Bitmap? = null
        var annotationInfo: JSONObject? = null
        return try {
            working = CodexImageUtils.transform(
                source,
                region,
                width,
                height,
                maxDimension,
                forceCopy = true,
            )
            val output: Bitmap = if (annotations) {
                val annotation = CodexMarkAnnotator.annotate(working, snapshot!!, region)
                annotationInfo = annotation
                marked = annotation.remove("bitmap") as? Bitmap
                marked ?: throw IllegalStateException("Annotation produced no bitmap")
            } else {
                working
            }
            val bytes = CodexImageUtils.encode(output, format, quality)
            val destination = requestedPath ?: CodexMediaStore.defaultRelativePath(defaultPrefix, format)
            val saved = CodexMediaStore.save(
                context = context,
                bytes = bytes,
                relativePath = destination,
                format = if (format == "jpg") "jpeg" else format,
                quality = quality,
                width = output.width,
                height = output.height,
                annotated = annotations,
                marks = annotationInfo?.optInt("marks"),
                inline = inline,
                overwrite = true,
            )
            if (!saved.optBoolean("ok")) {
                return saved
            }
            saved.put("cached", false)
            annotationInfo?.let { info ->
                saved.put("marks", info.optInt("marks"))
                    .put("labelsDrawn", info.optInt("labelsDrawn"))
                    .put("labelsSkippedForOverlap", info.optInt("labelsSkippedForOverlap"))
            }
            saved
        } finally {
            if (marked != null && marked !== working && !marked!!.isRecycled) marked!!.recycle()
            if (working != null && !working!!.isRecycled) working!!.recycle()
        }
    }

    private fun mediaKey(
        region: NormalizedRegion,
        width: Int?,
        height: Int?,
        maxDimension: Int?,
        format: String,
        quality: Int,
        inline: Boolean,
        annotations: Boolean,
        path: String?,
    ): String = listOf(
        region.left, region.top, region.right, region.bottom,
        width, height, maxDimension, format, quality, inline, annotations, path,
    ).joinToString("|")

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

    private fun validateFormat(raw: String): String {
        val normalized = raw.lowercase()
        require(normalized in setOf("png", "jpeg", "jpg", "webp")) { "Unsupported image format: $raw" }
        return normalized
    }

    private fun positiveDimension(raw: String?, name: String): Int? {
        if (raw.isNullOrBlank()) return null
        val value = raw.toIntOrNull() ?: throw IllegalArgumentException("$name must be an integer")
        require(value in 16..8192) { "$name must be between 16 and 8192" }
        return value
    }
}