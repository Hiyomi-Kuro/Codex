package com.kaori.codex.screen

import com.kaori.codex.ui.UiBounds
import kotlin.math.abs
import kotlin.math.max

/** Result of comparing two ARGB images pixel by pixel. */
data class ImageDiffResult(
    val width: Int,
    val height: Int,
    val totalPixels: Int,
    val changedPixels: Int,
    val changedRatio: Double,
    val meanAbsoluteDifference: Double,
    val maxChannelDifference: Int,
    val boundingBox: UiBounds?,
)

/** Pure ARGB pixel comparison used by screen.diff. */
object CodexImageDiff {
    fun compare(
        before: IntArray,
        after: IntArray,
        width: Int,
        height: Int,
        threshold: Int = 16,
    ): ImageDiffResult {
        require(width > 0 && height > 0) { "Image dimensions must be positive" }
        require(before.size >= width * height && after.size >= width * height) {
            "Pixel arrays are smaller than the declared dimensions"
        }
        val boundedThreshold = threshold.coerceIn(0, 255)
        var changed = 0
        var totalDiff = 0L
        var maxDiff = 0
        var left = Int.MAX_VALUE
        var top = Int.MAX_VALUE
        var right = Int.MIN_VALUE
        var bottom = Int.MIN_VALUE
        val total = width * height
        for (index in 0 until total) {
            val first = before[index]
            val second = after[index]
            val dr = abs((first shr 16 and 0xff) - (second shr 16 and 0xff))
            val dg = abs((first shr 8 and 0xff) - (second shr 8 and 0xff))
            val db = abs((first and 0xff) - (second and 0xff))
            val delta = max(dr, max(dg, db))
            totalDiff += delta
            if (delta > maxDiff) maxDiff = delta
            if (delta > boundedThreshold) {
                changed++
                val x = index % width
                val y = index / width
                if (x < left) left = x
                if (x > right) right = x
                if (y < top) top = y
                if (y > bottom) bottom = y
            }
        }
        val box = if (changed == 0) null else UiBounds(left, top, right + 1, bottom + 1)
        return ImageDiffResult(
            width = width,
            height = height,
            totalPixels = total,
            changedPixels = changed,
            changedRatio = if (total == 0) 0.0 else changed.toDouble() / total.toDouble(),
            meanAbsoluteDifference = if (total == 0) 0.0 else totalDiff.toDouble() / total.toDouble(),
            maxChannelDifference = maxDiff,
            boundingBox = box,
        )
    }
}
