package com.kaori.codex.screen

import android.content.Context
import android.graphics.Bitmap
import android.os.Build
import com.kaori.codex.bridge.AdbServerClient
import com.kaori.codex.bridge.CodexAccessibilityService
import com.kaori.codex.bridge.CodexDisplayGeometry
import com.kaori.codex.bridge.CodexScreenCapture
import com.kaori.codex.bridge.DisplayGeometry

/** A captured screenshot bitmap plus the consistent display geometry and backend used. */
data class CapturedBitmap(
    val bitmap: Bitmap,
    val geometry: DisplayGeometry,
    val backend: String,
)

/** Chooses the best available screen capture backend without bypassing system restrictions. */
object CodexScreenEngine {
    fun captureRaw(context: Context, service: CodexAccessibilityService?): CapturedBitmap {
        var accessibilityFailure: String? = null
        if (service != null && Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            try {
                val captured = CodexScreenCapture.capture(service)
                return CapturedBitmap(captured.bitmap, captured.geometry, "accessibility")
            } catch (exception: Exception) {
                accessibilityFailure = exception.message ?: exception.javaClass.simpleName
            }
        }
        try {
            return captureViaAdb(context, service)
        } catch (exception: Exception) {
            val adbFailure = exception.message ?: exception.javaClass.simpleName
            throw IllegalStateException(
                if (accessibilityFailure != null) {
                    "Accessibility capture failed ($accessibilityFailure); ADB fallback failed ($adbFailure)"
                } else {
                    "Screen capture unavailable: $adbFailure"
                },
            )
        }
    }

    fun captureViaAdb(context: Context, service: CodexAccessibilityService?): CapturedBitmap {
        val geometry = if (service != null) {
            service.displayGeometryNow()
        } else {
            CodexDisplayGeometry.read(context)
        }
        val result = AdbServerClient.exec(
            "screencap -p",
            timeoutMs = 8000,
            maxOutputBytes = 32 * 1024 * 1024,
        )
        check(result.exitCode == 0 && !result.timedOut) {
            "ADB screencap failed with exit code ${result.exitCode}${if (result.timedOut) " (timeout)" else ""}"
        }
        check(!result.truncated) { "ADB screencap output was truncated" }
        val bytes = normalizePng(result.stdout)
        val bitmap = CodexImageUtils.decode(bytes)
        if (!CodexDisplayGeometry.imageMatchesDisplay(bitmap.width, bitmap.height, geometry)) {
            bitmap.recycle()
            throw IllegalStateException(
                "Screenshot dimensions ${bitmap.width}x${bitmap.height} do not match display " +
                    "${geometry.width}x${geometry.height}",
            )
        }
        val after = if (service != null) service.displayGeometryNow() else CodexDisplayGeometry.read(context)
        if (!geometry.sameViewport(after)) {
            bitmap.recycle()
            throw IllegalStateException("Display changed while capturing the ADB screenshot")
        }
        return CapturedBitmap(bitmap, geometry, "adb")
    }

    private fun normalizePng(bytes: ByteArray): ByteArray {
        val header = byteArrayOf(0x89.toByte(), 0x50, 0x4E, 0x47)
        var start = -1
        for (index in 0..(bytes.size - 4)) {
            if (bytes[index] == header[0] && bytes[index + 1] == header[1] &&
                bytes[index + 2] == header[2] && bytes[index + 3] == header[3]
            ) {
                start = index
                break
            }
        }
        if (start <= 0) return bytes
        return bytes.copyOfRange(start, bytes.size)
    }
}
