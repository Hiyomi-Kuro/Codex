package com.kaori.codex.bridge

import android.app.ActivityManager
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.PackageManager
import android.os.BatteryManager
import android.os.Build
import android.os.Environment
import android.os.PowerManager
import android.os.StatFs
import android.os.SystemClock
import android.provider.Settings
import android.util.DisplayMetrics
import android.view.Surface
import android.view.WindowManager
import com.kaori.codex.protocol.CodexErrorCode
import com.kaori.codex.protocol.CodexProtocol
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.io.FileInputStream

/** Structured device information, Battery, storage, memory, CPU, thermal, uptime, build and permission tools. */
object CodexDeviceTools {
    fun info(context: Context): JSONObject {
        val metrics = DisplayMetrics()
        val windowManager = context.getSystemService(Context.WINDOW_SERVICE) as? WindowManager
        @Suppress("DEPRECATION")
        windowManager?.defaultDisplay?.getRealMetrics(metrics)
        @Suppress("DEPRECATION")
        val rotation = windowManager?.defaultDisplay?.rotation ?: Surface.ROTATION_0
        val service = CodexAccessibilityService.connected()
        val geometry = if (service != null) {
            runCatching { service.displayGeometryNow() }.getOrNull()
        } else {
            runCatching { CodexDisplayGeometry.read(context) }.getOrNull()
        }
        val foreground = if (service != null) {
            runCatching {
                CodexUiTools.collectTree(service, com.kaori.codex.accessibility.UiTreeOptions(assignRefs = false))?.snapshot?.packageName
            }.getOrNull()
        } else {
            null
        }
        return JSONObject()
            .put("ok", true)
            .put("package", "com.kaori.codex")
            .put("manufacturer", Build.MANUFACTURER)
            .put("model", Build.MODEL)
            .put("device", Build.DEVICE)
            .put("androidRelease", Build.VERSION.RELEASE)
            .put("sdk", Build.VERSION.SDK_INT)
            .put("width", metrics.widthPixels)
            .put("height", metrics.heightPixels)
            .put("density", metrics.density)
            .put("gestureWidth", geometry?.width ?: JSONObject.NULL)
            .put("gestureHeight", geometry?.height ?: JSONObject.NULL)
            .put("coordinateSpace", "display")
            .put("windowInsets", geometry?.let {
                JSONObject()
                    .put("left", it.windowLeft)
                    .put("top", it.windowTop)
                    .put("right", it.width - it.windowRight)
                    .put("bottom", it.height - it.windowBottom)
            } ?: JSONObject.NULL)
            .put("reportedWidth", metrics.widthPixels)
            .put("reportedHeight", metrics.heightPixels)
            .put("rotation", rotation)
            .put("foregroundPackage", foreground ?: JSONObject.NULL)
            .put("accessibilityConnected", service != null)
    }

    fun battery(context: Context): JSONObject {
        val intent = context.registerReceiver(null, IntentFilter(Intent.ACTION_BATTERY_CHANGED))
            ?: return CodexProtocol.error(CodexErrorCode.BACKEND_UNAVAILABLE, "Battery information unavailable")
        val level = intent.getIntExtra(BatteryManager.EXTRA_LEVEL, -1)
        val scale = intent.getIntExtra(BatteryManager.EXTRA_SCALE, -1)
        val temperature = intent.getIntExtra(BatteryManager.EXTRA_TEMPERATURE, Int.MIN_VALUE)
        val voltage = intent.getIntExtra(BatteryManager.EXTRA_VOLTAGE, Int.MIN_VALUE)
        val status = intent.getIntExtra(BatteryManager.EXTRA_STATUS, -1)
        val plugged = intent.getIntExtra(BatteryManager.EXTRA_PLUGGED, 0)
        val health = intent.getIntExtra(BatteryManager.EXTRA_HEALTH, -1)
        val technology = intent.getStringExtra(BatteryManager.EXTRA_TECHNOLOGY)
        val result = JSONObject()
            .put("ok", true)
            .put("level", level)
            .put("scale", scale)
            .put("percent", if (level >= 0 && scale > 0) level * 100.0 / scale else JSONObject.NULL)
            .put("status", status)
            .put("charging", status == BatteryManager.BATTERY_STATUS_CHARGING || status == BatteryManager.BATTERY_STATUS_FULL)
            .put("plugged", plugged)
            .put("health", health)
            .put("technology", technology ?: JSONObject.NULL)
        if (temperature != Int.MIN_VALUE) result.put("temperatureC", temperature / 10.0)
        if (voltage != Int.MIN_VALUE) result.put("voltageMv", voltage)
        return result
    }

    fun storage(context: Context): JSONObject {
        return try {
        fun stat(path: String): JSONObject {
            val stat = StatFs(path)
            return JSONObject()
                .put("path", path)
                .put("totalBytes", stat.totalBytes)
                .put("availableBytes", stat.availableBytes)
                .put("freeBytes", stat.freeBytes)
                .put("blockSize", stat.blockSizeLong)
        }
        val data = stat(Environment.getDataDirectory().path)
        val app = stat(context.filesDir.path)
        val cache = stat(context.cacheDir.path)
        val external = context.getExternalFilesDir(null)?.let { dir ->
            runCatching { stat(dir.path) }.getOrNull()
        }
        JSONObject()
            .put("ok", true)
            .put("data", data)
            .put("appFiles", app)
            .put("cache", cache)
            .put("externalFiles", external ?: JSONObject.NULL)
    } catch (exception: Exception) {
        CodexProtocol.error(CodexErrorCode.INTERNAL_ERROR, exception.message ?: exception.javaClass.simpleName)
    }
    }

    fun memory(context: Context): JSONObject {
        return try {
        val activityManager = context.getSystemService(Context.ACTIVITY_SERVICE) as? ActivityManager
            ?: return CodexProtocol.error(CodexErrorCode.BACKEND_UNAVAILABLE, "ActivityManager unavailable")
        val info = ActivityManager.MemoryInfo()
        activityManager.getMemoryInfo(info)
        val runtime = Runtime.getRuntime()
        JSONObject()
            .put("ok", true)
            .put("totalBytes", info.totalMem)
            .put("availableBytes", info.availMem)
            .put("usedBytes", (info.totalMem - info.availMem).coerceAtLeast(0))
            .put("thresholdBytes", info.threshold)
            .put("lowMemory", info.lowMemory)
            .put("appMaxHeapBytes", runtime.maxMemory())
            .put("appTotalHeapBytes", runtime.totalMemory())
            .put("appFreeHeapBytes", runtime.freeMemory())
            .put("lowRamDevice", activityManager.isLowRamDevice)
    } catch (exception: Exception) {
        CodexProtocol.error(CodexErrorCode.INTERNAL_ERROR, exception.message ?: exception.javaClass.simpleName)
    }
    }

    fun cpu(context: Context): JSONObject {
        return try {
        val abis = JSONArray()
        Build.SUPPORTED_ABIS.forEach { abis.put(it) }
        val cpuInfo = LinkedHashMap<String, String>()
        val file = File("/proc/cpuinfo")
        if (file.canRead()) {
            val text = file.inputStream().use { input ->
                val buffer = ByteArray(16 * 1024)
                val count = input.read(buffer)
                if (count <= 0) "" else String(buffer, 0, count, Charsets.UTF_8)
            }
            for (line in text.lineSequence()) {
                val separator = line.indexOf(':')
                if (separator <= 0) continue
                val key = line.substring(0, separator).trim()
                val value = line.substring(separator + 1).trim()
                if (key in setOf("model name", "Hardware", "Processor", "CPU implementer", "CPU architecture") &&
                    key !in cpuInfo && value.isNotBlank()
                ) {
                    cpuInfo[key] = value.take(160)
                }
                if (cpuInfo.size >= 8) break
            }
        }
        JSONObject()
            .put("ok", true)
            .put("cores", Runtime.getRuntime().availableProcessors())
            .put("abis", abis)
            .put("hardware", Build.HARDWARE)
            .put("board", Build.BOARD)
            .put("socManufacturer", if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) Build.SOC_MANUFACTURER else JSONObject.NULL)
            .put("socModel", if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) Build.SOC_MODEL else JSONObject.NULL)
            .put("cpuinfo", JSONObject(cpuInfo))
    } catch (exception: Exception) {
        CodexProtocol.error(CodexErrorCode.INTERNAL_ERROR, exception.message ?: exception.javaClass.simpleName)
    }
    }

    fun thermal(context: Context): JSONObject {
        return try {
        val powerManager = context.getSystemService(Context.POWER_SERVICE) as? PowerManager
        val result = JSONObject().put("ok", true)
        if (powerManager != null && Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            val status = powerManager.currentThermalStatus
            result.put("thermalStatus", status)
                .put("thermalStatusName", thermalStatusName(status))
        } else {
            result.put("thermalStatus", JSONObject.NULL)
                .put("thermalStatusName", JSONObject.NULL)
                .put("note", "PowerManager thermal status requires Android 10+")
        }
        if (powerManager != null && Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            runCatching { powerManager.getThermalHeadroom(0) }.getOrNull()?.let {
                result.put("thermalHeadroom", it)
            }
        }
        val battery = context.registerReceiver(null, IntentFilter(Intent.ACTION_BATTERY_CHANGED))
        val temperature = battery?.getIntExtra(BatteryManager.EXTRA_TEMPERATURE, Int.MIN_VALUE) ?: Int.MIN_VALUE
        if (temperature != Int.MIN_VALUE) result.put("batteryTemperatureC", temperature / 10.0)
        result
    } catch (exception: Exception) {
        CodexProtocol.error(CodexErrorCode.INTERNAL_ERROR, exception.message ?: exception.javaClass.simpleName)
    }
    }

    fun uptime(context: Context): JSONObject {
        return try {
        val procUptime = runCatching {
            File("/proc/uptime").readText().trim().split(Regex("\\s+")).firstOrNull()?.toDoubleOrNull()
        }.getOrNull()
        JSONObject()
            .put("ok", true)
            .put("elapsedRealtimeMs", SystemClock.elapsedRealtime())
            .put("uptimeMillis", SystemClock.uptimeMillis())
            .put("currentTimeMillis", System.currentTimeMillis())
            .put("procUptimeSeconds", procUptime ?: JSONObject.NULL)
    } catch (exception: Exception) {
        CodexProtocol.error(CodexErrorCode.INTERNAL_ERROR, exception.message ?: exception.javaClass.simpleName)
    }
    }

    fun system(context: Context): JSONObject {
        val abis = JSONArray()
        Build.SUPPORTED_ABIS.forEach { abis.put(it) }
        return runCatching {
            JSONObject()
                .put("ok", true)
                .put("manufacturer", Build.MANUFACTURER)
                .put("brand", Build.BRAND)
                .put("model", Build.MODEL)
                .put("device", Build.DEVICE)
                .put("product", Build.PRODUCT)
                .put("board", Build.BOARD)
                .put("hardware", Build.HARDWARE)
                .put("bootloader", Build.BOOTLOADER)
                .put("display", Build.DISPLAY)
                .put("fingerprint", Build.FINGERPRINT)
                .put("androidRelease", Build.VERSION.RELEASE)
                .put("sdk", Build.VERSION.SDK_INT)
                .put("securityPatch", if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) Build.VERSION.SECURITY_PATCH else JSONObject.NULL)
                .put("abis", abis)
                .put("is64Bit", Build.SUPPORTED_64_BIT_ABIS.isNotEmpty())
                .put("isEmulator", Build.FINGERPRINT.startsWith("generic") ||
                    Build.FINGERPRINT.lowercase().contains("emulator") ||
                    Build.MODEL.contains("Emulator") ||
                    Build.HARDWARE.contains("goldfish") ||
                    Build.HARDWARE.contains("ranchu"))
                .put("timezone", java.util.TimeZone.getDefault().id)
                .put("locale", java.util.Locale.getDefault().toString())
        }.getOrElse { exception ->
            CodexProtocol.error(CodexErrorCode.INTERNAL_ERROR, exception.message ?: exception.javaClass.simpleName)
        }
    }

    fun permissions(context: Context): JSONObject {
        return try {
        val packageInfo = context.packageManager.getPackageInfo(
            context.packageName,
            PackageManager.GET_PERMISSIONS,
        )
        val requested = packageInfo.requestedPermissions ?: emptyArray()
        val granted = JSONArray()
        val denied = JSONArray()
        for (permission in requested) {
            if (context.checkSelfPermission(permission) == PackageManager.PERMISSION_GRANTED) {
                granted.put(permission)
            } else {
                denied.put(permission)
            }
        }
        val notificationsGranted = if (Build.VERSION.SDK_INT >= 33) {
            context.checkSelfPermission(android.Manifest.permission.POST_NOTIFICATIONS) == PackageManager.PERMISSION_GRANTED
        } else {
            true
        }
        JSONObject()
            .put("ok", true)
            .put("package", context.packageName)
            .put("uid", android.os.Process.myUid())
            .put("requested", JSONArray(requested.toList()))
            .put("granted", granted)
            .put("denied", denied)
            .put("accessibilityConnected", CodexAccessibilityService.connected() != null)
            .put("notificationsGranted", notificationsGranted)
            .put("shizuku", runCatching { ShizukuSupport.status(context) }.getOrNull() ?: JSONObject.NULL)
            .put("adbServer", runCatching { AdbServerClient.status() }.getOrNull() ?: JSONObject.NULL)
    } catch (exception: Exception) {
        CodexProtocol.error(CodexErrorCode.INTERNAL_ERROR, exception.message ?: exception.javaClass.simpleName)
    }
    }

    private fun thermalStatusName(status: Int): String = when (status) {
        PowerManager.THERMAL_STATUS_NONE -> "none"
        PowerManager.THERMAL_STATUS_LIGHT -> "light"
        PowerManager.THERMAL_STATUS_MODERATE -> "moderate"
        PowerManager.THERMAL_STATUS_SEVERE -> "severe"
        PowerManager.THERMAL_STATUS_CRITICAL -> "critical"
        PowerManager.THERMAL_STATUS_EMERGENCY -> "emergency"
        PowerManager.THERMAL_STATUS_SHUTDOWN -> "shutdown"
        else -> "unknown"
    }
}