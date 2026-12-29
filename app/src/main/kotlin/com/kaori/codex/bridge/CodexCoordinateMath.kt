package com.kaori.codex.bridge

/** Integer rectangle in one screenshot or display pixel coordinate space. */
data class PixelRect(
    val left: Int,
    val top: Int,
    val right: Int,
    val bottom: Int,
)

/** Normalized rectangle in the display coordinate space used by gestures. */
data class NormalizedBounds(
    val left: Float,
    val top: Float,
    val right: Float,
    val bottom: Float,
)

/** Pure coordinate math shared by Android adapters and JVM tests. */
internal object CodexCoordinateMath {
    /** Chooses current gesture dimensions from reported metrics and orientation evidence. */
    fun currentSize(
        reportedWidth: Int,
        reportedHeight: Int,
        landscape: Boolean?,
        windowWidth: Int? = null,
        windowHeight: Int? = null,
    ): DisplaySize {
        require(reportedWidth > 0 && reportedHeight > 0) {
            "Reported display dimensions must be positive"
        }
        val windowIsLandscape = if (
            windowWidth != null && windowHeight != null &&
            windowWidth > 0 && windowHeight > 0 && windowWidth != windowHeight
        ) {
            windowWidth > windowHeight
        } else {
            null
        }
        val useLandscape = windowIsLandscape ?: landscape ?: (reportedWidth > reportedHeight)
        return if (reportedWidth == reportedHeight) {
            DisplaySize(reportedWidth, reportedHeight)
        } else if (useLandscape) {
            DisplaySize(maxOf(reportedWidth, reportedHeight), minOf(reportedWidth, reportedHeight))
        } else {
            DisplaySize(minOf(reportedWidth, reportedHeight), maxOf(reportedWidth, reportedHeight))
        }
    }

    /** Returns whether a screenshot can be mapped without an unverified transform. */
    fun imageMatchesDisplay(imageWidth: Int, imageHeight: Int, geometry: DisplayGeometry): Boolean =
        imageWidth == geometry.width && imageHeight == geometry.height

    /** Maps a cropped/scaled analysis box back to normalized display coordinates. */
    fun normalizedBounds(
        bounds: PixelRect,
        sourceRect: PixelRect,
        scale: Float,
        displayWidth: Int,
        displayHeight: Int,
    ): NormalizedBounds {
        require(scale.isFinite() && scale > 0f) { "OCR analysis scale must be positive" }
        require(displayWidth > 0 && displayHeight > 0) {
            "Display dimensions must be positive"
        }
        val left = sourceRect.left + bounds.left / scale
        val top = sourceRect.top + bounds.top / scale
        val right = sourceRect.left + bounds.right / scale
        val bottom = sourceRect.top + bounds.bottom / scale
        require(listOf(left, top, right, bottom).all(Float::isFinite)) {
            "OCR coordinate mapping produced a non-finite value"
        }
        return NormalizedBounds(
            (left / displayWidth).coerceIn(0f, 1f),
            (top / displayHeight).coerceIn(0f, 1f),
            (right / displayWidth).coerceIn(0f, 1f),
            (bottom / displayHeight).coerceIn(0f, 1f),
        )
    }
}

/** Current display dimensions in the coordinate system used by gestures and screenshots. */
data class DisplaySize(val width: Int, val height: Int)
