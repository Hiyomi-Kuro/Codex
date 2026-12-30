package com.kaori.codex.screen

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Rect
import android.graphics.RectF
import android.os.Build
import android.util.Base64
import com.kaori.codex.bridge.CodexFileStore
import com.kaori.codex.bridge.NormalizedRegion
import com.kaori.codex.protocol.CodexErrorCode
import com.kaori.codex.protocol.CodexProtocol
import com.kaori.codex.ui.UiBounds
import com.kaori.codex.ui.UiNode
import com.kaori.codex.ui.UiSnapshot
import org.json.JSONArray
import org.json.JSONObject
import java.io.ByteArrayOutputStream
import java.util.UUID
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt

/** Image encoding/cropping utilities shared by capture, observe, recording and streams. */
object CodexImageUtils {
    fun encode(bitmap: Bitmap, format: String, quality: Int): ByteArray {
        val normalized = format.lowercase()
        val compressFormat = when (normalized) {
            "png" -> Bitmap.CompressFormat.PNG
            "jpeg", "jpg" -> Bitmap.CompressFormat.JPEG
            "webp" -> if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                Bitmap.CompressFormat.WEBP_LOSSY
            } else {
                @Suppress("DEPRECATION")
                Bitmap.CompressFormat.WEBP
            }
            else -> throw IllegalArgumentException("Unsupported image format: $format")
        }
        val output = ByteArrayOutputStream()
        bitmap.compress(compressFormat, quality.coerceIn(1, 100), output)
        return output.toByteArray()
    }

    fun decode(bytes: ByteArray): Bitmap =
        BitmapFactory.decodeByteArray(bytes, 0, bytes.size)
            ?: throw IllegalArgumentException("Data is not a supported image")

    fun pixelRect(region: NormalizedRegion, width: Int, height: Int): Rect {
        val left = (region.left * width).toInt().coerceIn(0, width - 1)
        val top = (region.top * height).toInt().coerceIn(0, height - 1)
        val right = (region.right * width).roundToInt().coerceIn(left + 1, width)
        val bottom = (region.bottom * height).roundToInt().coerceIn(top + 1, height)
        return Rect(left, top, right, bottom)
    }

    /**
     * Produces a cropped/resized copy of the source bitmap. The source bitmap is never recycled here.
     * If no transformation is required a copy is returned when `forceCopy` is true, otherwise the source.
     */
    fun transform(
        source: Bitmap,
        region: NormalizedRegion = NormalizedRegion(0f, 0f, 1f, 1f),
        requestedWidth: Int? = null,
        requestedHeight: Int? = null,
        maxDimension: Int? = null,
        forceCopy: Boolean = true,
    ): Bitmap {
        val crop = pixelRect(region, source.width, source.height)
        val croppedSource: Bitmap
        var temporaryCropped = false
        if (crop.left == 0 && crop.top == 0 && crop.right == source.width && crop.bottom == source.height) {
            croppedSource = source
        } else {
            croppedSource = Bitmap.createBitmap(source, crop.left, crop.top, crop.width(), crop.height())
            temporaryCropped = true
        }
        var targetWidth = requestedWidth ?: croppedSource.width
        var targetHeight = requestedHeight ?: croppedSource.height
        if (requestedWidth != null && requestedHeight == null) {
            targetHeight = max(1, (croppedSource.height * (requestedWidth.toDouble() / croppedSource.width)).roundToInt())
        } else if (requestedHeight != null && requestedWidth == null) {
            targetWidth = max(1, (croppedSource.width * (requestedHeight.toDouble() / croppedSource.height)).roundToInt())
        }
        if (maxDimension != null) {
            val largest = max(targetWidth, targetHeight)
            if (largest > maxDimension) {
                val scale = maxDimension.toDouble() / largest
                targetWidth = max(1, (targetWidth * scale).roundToInt())
                targetHeight = max(1, (targetHeight * scale).roundToInt())
            }
        }
        val needsScale = targetWidth != croppedSource.width || targetHeight != croppedSource.height
        if (!needsScale) {
            if (temporaryCropped) return croppedSource
            if (!forceCopy) return source
            return source.copy(Bitmap.Config.ARGB_8888, false)
        }
        val scaled = Bitmap.createScaledBitmap(croppedSource, targetWidth, targetHeight, true)
        if (temporaryCropped && croppedSource !== scaled) croppedSource.recycle()
        return scaled
    }
}

/** Pure Set-of-Marks candidate selection so overlap/deduplication rules are unit-testable. */
object MarkSelector {
    /** Selects at most `maxMarks` nodes to annotate, skipping duplicates, tiny nodes and redundant containers. */
    fun select(
        snapshot: UiSnapshot,
        maxMarks: Int = 80,
    ): List<UiNode> {
        val displayArea = snapshot.displayWidth.toLong() * snapshot.displayHeight.toLong()
        val candidates = snapshot.nodes.filter { node ->
            node.ref != null && node.visible && !node.bounds.isEmpty &&
                node.bounds.intersects(UiBounds(0, 0, snapshot.displayWidth, snapshot.displayHeight)) &&
                node.bounds.width >= 8 && node.bounds.height >= 8
        }
        val kept = ArrayList<UiNode>()
        val seenBoundsLabels = HashSet<String>()
        for (node in candidates) {
            if (kept.size >= maxMarks) break
            val labelKey = node.label.trim()
            val duplicateKey = listOf(
                node.bounds.left, node.bounds.top, node.bounds.right, node.bounds.bottom, labelKey,
            ).joinToString("|")
            if (!seenBoundsLabels.add(duplicateKey)) continue
            if (!node.interactive && displayArea > 0 && node.bounds.area.toDouble() / displayArea > 0.9) {
                // Skip full-screen layout containers that only group child controls.
                continue
            }
            if (!node.interactive && labelKey.isNotEmpty()) {
                val redundantContainer = candidates.any { other ->
                    other.index != node.index &&
                        other.label.trim() == labelKey &&
                        other.bounds.area < node.bounds.area &&
                        node.bounds.contains(other.bounds)
                }
                if (redundantContainer) continue
            }
            kept += node
        }
        return kept
    }
}

/** Draws Set-of-Marks bounding boxes and element references onto a copy of a screenshot. */
object CodexMarkAnnotator {
    fun annotate(
        source: Bitmap,
        snapshot: UiSnapshot,
        region: NormalizedRegion,
        maxMarks: Int = 80,
    ): JSONObject {
        val output = source.copy(Bitmap.Config.ARGB_8888, true)
        val canvas = Canvas(output)
        val crop = CodexImageUtils.pixelRect(region, snapshot.displayWidth, snapshot.displayHeight)
        val scaleX = output.width.toFloat() / crop.width().toFloat()
        val scaleY = output.height.toFloat() / crop.height().toFloat()
        val marks = MarkSelector.select(snapshot, maxMarks)
        val textSize = max(16f, minOf(output.width, output.height) / 42f).coerceAtMost(42f)
        val borderPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.STROKE
            strokeWidth = max(2f, minOf(output.width, output.height) / 360f)
        }
        val fillPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.FILL
            color = Color.argb(205, 18, 18, 18)
        }
        val textPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.WHITE
            this.textSize = textSize
            isFakeBoldText = true
        }
        val placedLabels = ArrayList<RectF>()
        var drawn = 0
        var labelsSkipped = 0
        for (node in marks) {
            val left = ((node.bounds.left - crop.left) * scaleX).coerceIn(0f, output.width.toFloat())
            val top = ((node.bounds.top - crop.top) * scaleY).coerceIn(0f, output.height.toFloat())
            val right = ((node.bounds.right - crop.left) * scaleX).coerceIn(0f, output.width.toFloat())
            val bottom = ((node.bounds.bottom - crop.top) * scaleY).coerceIn(0f, output.height.toFloat())
            if (right - left < 2f || bottom - top < 2f) continue
            borderPaint.color = if (node.interactive) Color.rgb(255, 176, 0) else Color.rgb(0, 180, 255)
            canvas.drawRect(left, top, right, bottom, borderPaint)
            val ref = node.ref ?: continue
            val textWidth = textPaint.measureText(ref)
            val labelWidth = textWidth + textSize * 0.7f
            val labelHeight = textSize * 1.35f
            val candidates = listOf(
                RectF(left, top, left + labelWidth, top + labelHeight),
                RectF(left, max(0f, top - labelHeight), left + labelWidth, max(labelHeight, top)),
                RectF(max(0f, right - labelWidth), top, right, top + labelHeight),
                RectF(left, min(output.height.toFloat(), bottom), left + labelWidth, min(output.height.toFloat(), bottom + labelHeight)),
            )
            val placed = candidates.firstOrNull { rect ->
                rect.left >= 0f && rect.top >= 0f && rect.right <= output.width &&
                    rect.bottom <= output.height && placedLabels.none { it.intersect(rect) }
            }
            if (placed == null) {
                labelsSkipped++
                continue
            }
            placedLabels += placed
            canvas.drawRoundRect(placed, textSize * 0.18f, textSize * 0.18f, fillPaint)
            canvas.drawText(ref, placed.left + textSize * 0.35f, placed.top + textSize * 1.05f, textPaint)
            drawn++
        }
        return JSONObject()
            .put("bitmap", output)
            .put("marks", marks.size)
            .put("labelsDrawn", drawn)
            .put("labelsSkippedForOverlap", labelsSkipped)
    }
}

/** Saves generated screenshots/recordings inside app storage and returns a chunk-download reference. */
object CodexMediaStore {
    fun defaultRelativePath(prefix: String, format: String): String {
        val extension = when (format.lowercase()) {
            "jpeg", "jpg" -> "jpg"
            else -> format.lowercase()
        }
        return "screenshots/$prefix-" + System.currentTimeMillis() + "-" + UUID.randomUUID().toString().take(6) + "." + extension
    }

    fun save(
        context: Context,
        bytes: ByteArray,
        relativePath: String,
        format: String,
        quality: Int,
        width: Int,
        height: Int,
        annotated: Boolean = false,
        marks: Int? = null,
        inline: Boolean = false,
        overwrite: Boolean = false,
    ): JSONObject {
        val write = CodexFileStore.writeMedia(context, relativePath, bytes, overwrite)
        if (!write.optBoolean("ok")) return write
        val result = JSONObject()
            .put("ok", true)
            .put("path", write.optString("path"))
            .put("size", bytes.size)
            .put("sha256", write.optString("sha256"))
            .put("width", width)
            .put("height", height)
            .put("format", format.lowercase())
            .put("quality", quality)
            .put("annotated", annotated)
            .put("chunked", true)
            .put("downloadTool", "file.read_chunk")
        marks?.let { result.put("marks", it) }
        if (inline && bytes.size <= INLINE_LIMIT_BYTES) {
            result.put("content64", Base64.encodeToString(bytes, Base64.NO_WRAP))
        }
        return result
    }

    fun error(message: String): JSONObject =
        CodexProtocol.error(CodexErrorCode.IO_ERROR, message)

    const val INLINE_LIMIT_BYTES = 32 * 1024
}
