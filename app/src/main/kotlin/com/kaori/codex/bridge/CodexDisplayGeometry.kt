package com.kaori.codex.bridge

import android.content.Context
import android.content.res.Configuration
import android.graphics.Rect
import android.util.DisplayMetrics
import android.view.WindowManager

/** Describes the display and foreground window coordinate space used by one OCR frame. */
data class DisplayGeometry(
    val width: Int,
    val height: Int,
    val rotation: Int,
    val windowLeft: Int,
    val windowTop: Int,
    val windowRight: Int,
    val windowBottom: Int,
    val packageName: String?,
    val reportedWidth: Int = width,
    val reportedHeight: Int = height,
) {
    init {
        require(width > 0 && height > 0) { "Display dimensions must be positive" }
        require(rotation in 0..3) { "Display rotation must be 0, 1, 2, or 3" }
        require(windowLeft in 0..width && windowTop in 0..height) {
            "Window origin must be inside the display"
        }
        require(windowRight in windowLeft..width && windowBottom in windowTop..height) {
            "Window bounds must be inside the display"
        }
        require(reportedWidth > 0 && reportedHeight > 0) {
            "Reported display dimensions must be positive"
        }
    }

    /** Returns the width of the foreground window in current display pixels. */
    fun windowWidth(): Int = windowRight - windowLeft

    /** Returns the height of the foreground window in current display pixels. */
    fun windowHeight(): Int = windowBottom - windowTop

    /** Compares every coordinate-space value that can invalidate normalized coordinates. */
    fun sameViewport(other: DisplayGeometry): Boolean =
        width == other.width &&
            height == other.height &&
            rotation == other.rotation &&
            windowLeft == other.windowLeft &&
            windowTop == other.windowTop &&
            windowRight == other.windowRight &&
            windowBottom == other.windowBottom &&
            packageName == other.packageName
}

/** Reads the current display and foreground accessibility-window geometry on the main thread. */
object CodexDisplayGeometry {
    /** Chooses current gesture dimensions from reported metrics and the active window orientation. */
    fun currentSize(
        reportedWidth: Int,
        reportedHeight: Int,
        orientation: Int,
        windowBounds: Rect? = null,
    ): DisplaySize {
        val windowIsLandscape = windowBounds?.takeIf { !it.isEmpty && it.width() != it.height() }
            ?.let { it.width() > it.height() }
        val landscape = windowIsLandscape ?: when (orientation) {
            Configuration.ORIENTATION_LANDSCAPE -> true
            Configuration.ORIENTATION_PORTRAIT -> false
            else -> null
        }
        return CodexCoordinateMath.currentSize(
            reportedWidth,
            reportedHeight,
            landscape,
        )
    }

    /** Returns whether a captured Bitmap can be mapped without an unverified rotation transform. */
    fun imageMatchesDisplay(imageWidth: Int, imageHeight: Int, geometry: DisplayGeometry): Boolean =
        CodexCoordinateMath.imageMatchesDisplay(imageWidth, imageHeight, geometry)

    /** Reads current display geometry without an accessibility service (full-screen window bounds). */
    fun read(context: Context): DisplayGeometry {
        val metrics = DisplayMetrics()
        @Suppress("DEPRECATION")
        val display = (context.getSystemService(WindowManager::class.java) as? WindowManager)?.defaultDisplay
        @Suppress("DEPRECATION")
        display?.getRealMetrics(metrics)
        @Suppress("DEPRECATION")
        val rotation = display?.rotation ?: 0
        val size = currentSize(
            metrics.widthPixels,
            metrics.heightPixels,
            context.resources.configuration.orientation,
            null,
        )
        return DisplayGeometry(
            width = size.width,
            height = size.height,
            rotation = rotation,
            windowLeft = 0,
            windowTop = 0,
            windowRight = size.width,
            windowBottom = size.height,
            packageName = null,
            reportedWidth = metrics.widthPixels,
            reportedHeight = metrics.heightPixels,
        )
    }

    /** Reads current rotated display dimensions, insets, and foreground package. */
    fun read(service: CodexAccessibilityService): DisplayGeometry {
        val metrics = DisplayMetrics()
        @Suppress("DEPRECATION")
        val display = (service.getSystemService(WindowManager::class.java) as? WindowManager)?.defaultDisplay
        @Suppress("DEPRECATION")
        display?.getRealMetrics(metrics)
        @Suppress("DEPRECATION")
        val rotation = display?.rotation ?: 0
        val root = service.rootInActiveWindow
        val rootBounds = Rect()
        root?.getBoundsInScreen(rootBounds)
        val size = currentSize(
            metrics.widthPixels,
            metrics.heightPixels,
            service.resources.configuration.orientation,
            rootBounds,
        )
        val windowLeft = if (rootBounds.isEmpty) 0 else rootBounds.left.coerceIn(0, size.width)
        val windowTop = if (rootBounds.isEmpty) 0 else rootBounds.top.coerceIn(0, size.height)
        val windowRight = if (rootBounds.isEmpty) {
            size.width
        } else {
            rootBounds.right.coerceIn(windowLeft, size.width)
        }
        val windowBottom = if (rootBounds.isEmpty) {
            size.height
        } else {
            rootBounds.bottom.coerceIn(windowTop, size.height)
        }
        return DisplayGeometry(
            width = size.width,
            height = size.height,
            rotation = rotation,
            windowLeft = windowLeft,
            windowTop = windowTop,
            windowRight = windowRight,
            windowBottom = windowBottom,
            packageName = root?.packageName?.toString(),
            reportedWidth = metrics.widthPixels,
            reportedHeight = metrics.heightPixels,
        )
    }
}

