package com.kaori.codex.bridge

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.res.Configuration
import android.hardware.display.DisplayManager
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import java.net.NetworkInterface
import android.net.wifi.WifiManager
import android.os.Build
import android.provider.Settings
import android.util.DisplayMetrics
import android.view.Display
import android.view.WindowManager
import com.kaori.codex.protocol.CodexErrorCode
import com.kaori.codex.protocol.CodexProtocol
import org.json.JSONArray
import org.json.JSONObject
import java.net.Inet4Address
import java.net.Inet6Address

/** Network status, display management and clipboard tools. */
object CodexNetworkTools {
    fun status(context: Context): JSONObject {
        return try {
        val cm = context.getSystemService(ConnectivityManager::class.java)
            ?: return CodexProtocol.error(CodexErrorCode.BACKEND_UNAVAILABLE, "ConnectivityManager unavailable")
        val network = cm.activeNetwork
        val caps = network?.let { cm.getNetworkCapabilities(it) }
        val link = network?.let { cm.getLinkProperties(it) }
        val transports = JSONArray()
        if (caps != null) {
            if (caps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI)) transports.put("wifi")
            if (caps.hasTransport(NetworkCapabilities.TRANSPORT_CELLULAR)) transports.put("cellular")
            if (caps.hasTransport(NetworkCapabilities.TRANSPORT_ETHERNET)) transports.put("ethernet")
            if (caps.hasTransport(NetworkCapabilities.TRANSPORT_VPN)) transports.put("vpn")
            if (caps.hasTransport(NetworkCapabilities.TRANSPORT_BLUETOOTH)) transports.put("bluetooth")
            if (caps.hasTransport(NetworkCapabilities.TRANSPORT_USB)) transports.put("usb")
        }
        val dnsList: List<String> = link?.dnsServers?.map { it.hostAddress ?: it.toString() } ?: emptyList()
        JSONObject()
            .put("ok", true)
            .put("connected", caps != null)
            .put("hasActiveNetwork", network != null)
            .put("transports", transports)
            .put("validated", caps?.hasCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED) ?: false)
            .put("internetCapable", caps?.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET) ?: false)
            .put("metered", cm.isActiveNetworkMetered)
            .put("interfaceName", link?.interfaceName ?: JSONObject.NULL)
            .put("dnsServers", JSONArray(dnsList))
            .put("domains", link?.domains ?: JSONObject.NULL)
            .put("type", when {
                transports.toString().contains("wifi") -> "wifi"
                transports.toString().contains("cellular") -> "cellular"
                transports.toString().contains("ethernet") -> "ethernet"
                transports.toString().contains("vpn") -> "vpn"
                network != null -> "other"
                else -> "none"
            })
    } catch (exception: SecurityException) {
        CodexProtocol.error(CodexErrorCode.PERMISSION_DENIED, exception.message ?: "Network permission denied")
    } catch (exception: Exception) {
        CodexProtocol.error(CodexErrorCode.INTERNAL_ERROR, exception.message ?: exception.javaClass.simpleName)
    }
    }

    fun interfaces(context: Context): JSONObject {
        return try {
        val list = JSONArray()
        val interfaces = NetworkInterface.getNetworkInterfaces()
            ?: return CodexProtocol.error(CodexErrorCode.BACKEND_UNAVAILABLE, "Network interfaces unavailable")
        var count = 0
        while (interfaces.hasMoreElements() && count < 32) {
            val networkInterface = interfaces.nextElement()
            count++
            val addresses = JSONArray()
            val addressEnumeration = networkInterface.inetAddresses
            var addressCount = 0
            while (addressEnumeration.hasMoreElements() && addressCount < 16) {
                val address = addressEnumeration.nextElement()
                addressCount++
                val kind = when (address) {
                    is Inet4Address -> "ipv4"
                    is Inet6Address -> "ipv6"
                    else -> "other"
                }
                addresses.put(JSONObject()
                    .put("address", address.hostAddress ?: address.toString())
                    .put("family", kind)
                    .put("loopback", address.isLoopbackAddress)
                    .put("linkLocal", address.isLinkLocalAddress)
                    .put("siteLocal", address.isSiteLocalAddress))
            }
            list.put(JSONObject()
                .put("name", networkInterface.name)
                .put("displayName", networkInterface.displayName ?: JSONObject.NULL)
                .put("up", runCatching { networkInterface.isUp }.getOrDefault(false))
                .put("loopback", runCatching { networkInterface.isLoopback }.getOrDefault(false))
                .put("pointToPoint", runCatching { networkInterface.isPointToPoint }.getOrDefault(false))
                .put("virtual", runCatching { networkInterface.isVirtual }.getOrDefault(false))
                .put("mtu", runCatching { networkInterface.mtu }.getOrDefault(0))
                .put("addresses", addresses))
        }
        JSONObject()
            .put("ok", true)
            .put("count", count)
            .put("interfaces", list)
    } catch (exception: Exception) {
        CodexProtocol.error(CodexErrorCode.INTERNAL_ERROR, exception.message ?: exception.javaClass.simpleName)
    }
    }

    fun wifiInfo(context: Context): JSONObject {
        return try {
        val wifiManager = context.applicationContext.getSystemService(Context.WIFI_SERVICE) as? WifiManager
            ?: return CodexProtocol.error(CodexErrorCode.BACKEND_UNAVAILABLE, "WifiManager unavailable")
        @Suppress("DEPRECATION")
        val connection = wifiManager.connectionInfo
        @Suppress("DEPRECATION")
        val enabled = wifiManager.isWifiEnabled
        val ssid = connection?.ssid?.takeIf { it.isNotBlank() && !it.equals("<unknown ssid>", ignoreCase = true) }
        val bssid = connection?.bssid?.takeIf { it.isNotBlank() && it != "02:00:00:00:00:00" }
        val ip = connection?.ipAddress?.takeIf { it != 0 }?.let {
            listOf(it and 0xff, it shr 8 and 0xff, it shr 16 and 0xff, it shr 24 and 0xff).joinToString(".")
        }
        JSONObject()
            .put("ok", true)
            .put("wifiEnabled", enabled)
            .put("ssid", ssid ?: JSONObject.NULL)
            .put("bssid", bssid ?: JSONObject.NULL)
            .put("rssi", connection?.rssi ?: JSONObject.NULL)
            .put("linkSpeedMbps", connection?.linkSpeed ?: JSONObject.NULL)
            .put("frequencyMhz", connection?.frequency ?: JSONObject.NULL)
            .put("ipAddress", ip ?: JSONObject.NULL)
            .put("networkId", connection?.networkId ?: JSONObject.NULL)
            .put("ssidRedacted", ssid == null)
            .put("notes", JSONArray(listOf(
                "Android may redact SSID/BSSID when location permission or foreground/network permission is unavailable",
            )))
    } catch (exception: SecurityException) {
        CodexProtocol.error(CodexErrorCode.PERMISSION_DENIED, exception.message ?: "Wi-Fi permission denied")
    } catch (exception: Exception) {
        CodexProtocol.error(CodexErrorCode.INTERNAL_ERROR, exception.message ?: exception.javaClass.simpleName)
    }
    }

    fun connectivity(context: Context): JSONObject {
        return try {
        val cm = context.getSystemService(ConnectivityManager::class.java)
            ?: return CodexProtocol.error(CodexErrorCode.BACKEND_UNAVAILABLE, "ConnectivityManager unavailable")
        val network = cm.activeNetwork
        val caps = network?.let { cm.getNetworkCapabilities(it) }
        val link = network?.let { cm.getLinkProperties(it) }
        val capabilityList = ArrayList<String>()
        if (caps != null) {
            if (caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)) capabilityList += "INTERNET"
            if (caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED)) capabilityList += "VALIDATED"
            if (caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_NOT_METERED)) capabilityList += "NOT_METERED"
            if (caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_NOT_ROAMING)) capabilityList += "NOT_ROAMING"
            if (caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_NOT_VPN)) capabilityList += "NOT_VPN"
            if (caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_CAPTIVE_PORTAL)) capabilityList += "CAPTIVE_PORTAL"
        }
        JSONObject()
            .put("ok", true)
            .put("hasActiveNetwork", network != null)
            .put("validated", caps?.hasCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED) ?: false)
            .put("internetCapable", caps?.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET) ?: false)
            .put("metered", cm.isActiveNetworkMetered)
            .put("capabilities", JSONArray(capabilityList))
            .put("linkProperties", link?.let {
                JSONObject()
                    .put("interfaceName", it.interfaceName ?: JSONObject.NULL)
                    .put("domains", it.domains ?: JSONObject.NULL)
                    .put("dnsServers", JSONArray(it.dnsServers.map { server -> server.hostAddress ?: server.toString() }))
                    .put("linkAddresses", JSONArray(it.linkAddresses.take(8).map { address -> address.toString() }))
                    .put("mtu", it.mtu)
            } ?: JSONObject.NULL)
    } catch (exception: Exception) {
        CodexProtocol.error(CodexErrorCode.INTERNAL_ERROR, exception.message ?: exception.javaClass.simpleName)
    }
    }
}

/** Display geometry, rotation, brightness and density tools. */
object CodexDisplayTools {
    fun info(context: Context): JSONObject {
        val info = CodexScreenTools.info(context)
        if (!info.optBoolean("ok")) return info
        val brightness = readBrightness(context)
        info.put("brightness", brightness.optInt("brightness", -1))
            .put("brightnessMode", brightness.optInt("mode", -1))
            .put("brightnessModeName", brightness.optString("modeName"))
        return info
    }

    fun list(context: Context): JSONObject {
        return try {
        val manager = context.getSystemService(DisplayManager::class.java)
            ?: return CodexProtocol.error(CodexErrorCode.BACKEND_UNAVAILABLE, "DisplayManager unavailable")
        val displays = JSONArray()
        manager.displays.take(16).forEach { display ->
            val modes = JSONArray()
            runCatching {
                display.supportedModes.take(20).forEach { mode ->
                    modes.put(JSONObject()
                        .put("width", mode.physicalWidth)
                        .put("height", mode.physicalHeight)
                        .put("refreshRate", mode.refreshRate.toDouble()))
                }
            }
            val currentMode = display.mode
            displays.put(JSONObject()
                .put("id", display.displayId)
                .put("name", display.name)
                .put("state", runCatching { display.state }.getOrDefault(Display.STATE_UNKNOWN))
                .put("rotation", display.rotation)
                .put("width", currentMode.physicalWidth)
                .put("height", currentMode.physicalHeight)
                .put("refreshRate", currentMode.refreshRate.toDouble())
                .put("flags", runCatching { display.flags }.getOrDefault(0))
                .put("supportedModes", modes))
        }
        JSONObject()
            .put("ok", true)
            .put("count", displays.length())
            .put("displays", displays)
    } catch (exception: Exception) {
        CodexProtocol.error(CodexErrorCode.INTERNAL_ERROR, exception.message ?: exception.javaClass.simpleName)
    }
    }

    fun rotation(context: Context): JSONObject {
        val geometry = currentGeometry(context)
        val accelerometer = runCatching {
            Settings.System.getInt(context.contentResolver, Settings.System.ACCELEROMETER_ROTATION, 0)
        }.getOrNull()
        val userRotation = runCatching {
            Settings.System.getInt(context.contentResolver, Settings.System.USER_ROTATION, 0)
        }.getOrNull()
        return JSONObject()
            .put("ok", true)
            .put("rotation", geometry.rotation)
            .put("rotationName", rotationName(geometry.rotation))
            .put("orientation", if (geometry.width >= geometry.height) "landscape" else "portrait")
            .put("width", geometry.width)
            .put("height", geometry.height)
            .put("accelerometerRotation", accelerometer ?: JSONObject.NULL)
            .put("userRotation", userRotation ?: JSONObject.NULL)
    }

    fun setRotation(context: Context, args: Map<String, String>): JSONObject {
        return try {
        val rotation = args["rotation"]?.toIntOrNull()
            ?: return CodexProtocol.error(CodexErrorCode.INVALID_ARGUMENT, "Missing rotation argument")
        if (rotation !in 0..3) {
            return CodexProtocol.error(CodexErrorCode.INVALID_ARGUMENT, "rotation must be 0..3")
        }
        val autoRotate = args["autoRotate"]?.lowercase()?.toBooleanStrictOrNull() ?: false
        val commands = ArrayList<String>()
        if (autoRotate) {
            commands += "settings put system accelerometer_rotation 1"
            commands += "settings put system user_rotation $rotation"
        } else {
            commands += "settings put system accelerometer_rotation 0"
            commands += "settings put system user_rotation $rotation"
        }
        for (command in commands) {
            val exec = AdbServerClient.exec(command, timeoutMs = 5000, maxOutputBytes = 8192)
            if (exec.exitCode != 0 || exec.timedOut) {
                return CodexProtocol.error(
                    CodexErrorCode.BACKEND_UNAVAILABLE,
                    "ADB settings command failed: ${exec.outputText.trim().take(512)}",
                ).put("executed", false).put("verified", false)
            }
        }
        try {
            Thread.sleep(200)
        } catch (_: InterruptedException) {
            Thread.currentThread().interrupt()
        }
        val storedAccelerometer = runCatching {
            Settings.System.getInt(context.contentResolver, Settings.System.ACCELEROMETER_ROTATION, -1)
        }.getOrDefault(-1)
        val storedRotation = runCatching {
            Settings.System.getInt(context.contentResolver, Settings.System.USER_ROTATION, -1)
        }.getOrDefault(-1)
        val observed = currentGeometry(context).rotation
        val verified = storedRotation == rotation &&
            storedAccelerometer == (if (autoRotate) 1 else 0)
        JSONObject()
            .put("ok", true)
            .put("action", "display.set_rotation")
            .put("backend", "adb")
            .put("executed", true)
            .put("verified", verified)
            .put("requestedRotation", rotation)
            .put("observedRotation", observed)
            .put("autoRotate", autoRotate)
            .put("storedUserRotation", storedRotation)
            .put("storedAccelerometerRotation", storedAccelerometer)
            .put("reason", if (verified) "Rotation settings stored" else "Rotation setting readback did not match")
    } catch (exception: Exception) {
        CodexProtocol.error(CodexErrorCode.BACKEND_UNAVAILABLE, exception.message ?: exception.javaClass.simpleName)
    }
    }

    fun brightness(context: Context): JSONObject = readBrightness(context).put("ok", true)

    fun setBrightness(context: Context, args: Map<String, String>): JSONObject {
        val brightness = args["brightness"]?.toIntOrNull()
            ?: return CodexProtocol.error(CodexErrorCode.INVALID_ARGUMENT, "Missing brightness argument")
        if (brightness !in 0..255) {
            return CodexProtocol.error(CodexErrorCode.INVALID_ARGUMENT, "brightness must be between 0 and 255")
        }
        val exec = AdbServerClient.exec(
            "settings put system screen_brightness $brightness",
            timeoutMs = 5000,
            maxOutputBytes = 8192,
        )
        if (exec.exitCode != 0 || exec.timedOut) {
            return CodexProtocol.error(
                CodexErrorCode.BACKEND_UNAVAILABLE,
                "ADB settings command failed: ${exec.outputText.trim().take(512)}",
            ).put("executed", false).put("verified", false)
        }
        val readback = runCatching {
            Settings.System.getInt(context.contentResolver, Settings.System.SCREEN_BRIGHTNESS, -1)
        }.getOrDefault(-1)
        val mode = runCatching {
            Settings.System.getInt(context.contentResolver, Settings.System.SCREEN_BRIGHTNESS_MODE, -1)
        }.getOrDefault(-1)
        val verified = readback == brightness
        return JSONObject()
            .put("ok", true)
            .put("action", "display.set_brightness")
            .put("backend", "adb")
            .put("executed", true)
            .put("verified", verified)
            .put("requested", brightness)
            .put("readback", readback)
            .put("mode", mode)
            .put("modeName", brightnessModeName(mode))
            .put("reason", if (verified) "System brightness setting stored" else "Brightness readback did not match")
    }

    fun density(context: Context): JSONObject {
        val metrics = DisplayMetrics()
        @Suppress("DEPRECATION")
        val windowManager = context.getSystemService(Context.WINDOW_SERVICE) as? WindowManager
        @Suppress("DEPRECATION")
        windowManager?.defaultDisplay?.getRealMetrics(metrics)
        return JSONObject()
            .put("ok", true)
            .put("densityDpi", metrics.densityDpi)
            .put("density", metrics.density)
            .put("scaledDensity", metrics.scaledDensity)
            .put("xdpi", metrics.xdpi)
            .put("ydpi", metrics.ydpi)
            .put("widthPixels", metrics.widthPixels)
            .put("heightPixels", metrics.heightPixels)
    }

    fun resolution(context: Context): JSONObject {
        val geometry = currentGeometry(context)
        val metrics = DisplayMetrics()
        @Suppress("DEPRECATION")
        val windowManager = context.getSystemService(Context.WINDOW_SERVICE) as? WindowManager
        @Suppress("DEPRECATION")
        windowManager?.defaultDisplay?.getRealMetrics(metrics)
        return JSONObject()
            .put("ok", true)
            .put("width", geometry.width)
            .put("height", geometry.height)
            .put("reportedWidth", metrics.widthPixels)
            .put("reportedHeight", metrics.heightPixels)
            .put("rotation", geometry.rotation)
            .put("rotationName", rotationName(geometry.rotation))
            .put("coordinateSpace", "display")
    }

    private fun currentGeometry(context: Context): DisplayGeometry {
        val service = CodexAccessibilityService.connected()
        return if (service != null) {
            runCatching { service.displayGeometryNow() }.getOrDefault(CodexDisplayGeometry.read(context))
        } else {
            CodexDisplayGeometry.read(context)
        }
    }

    private fun readBrightness(context: Context): JSONObject {
        val brightness = runCatching {
            Settings.System.getInt(context.contentResolver, Settings.System.SCREEN_BRIGHTNESS, -1)
        }.getOrDefault(-1)
        val mode = runCatching {
            Settings.System.getInt(context.contentResolver, Settings.System.SCREEN_BRIGHTNESS_MODE, -1)
        }.getOrDefault(-1)
        return JSONObject()
            .put("brightness", brightness)
            .put("mode", mode)
            .put("modeName", brightnessModeName(mode))
            .put("max", 255)
    }

    private fun brightnessModeName(mode: Int): String = when (mode) {
        Settings.System.SCREEN_BRIGHTNESS_MODE_AUTOMATIC -> "automatic"
        Settings.System.SCREEN_BRIGHTNESS_MODE_MANUAL -> "manual"
        else -> "unknown"
    }

    private fun rotationName(rotation: Int): String = when (rotation) {
        0 -> "0"
        1 -> "90"
        2 -> "180"
        3 -> "270"
        else -> "unknown"
    }
}

/** Clipboard access honoring Android 10+ background restrictions. */
object CodexClipboardTools {
    fun read(context: Context): JSONObject {
        return try {
        val manager = context.getSystemService(Context.CLIPBOARD_SERVICE) as? ClipboardManager
            ?: return CodexProtocol.error(CodexErrorCode.BACKEND_UNAVAILABLE, "ClipboardManager unavailable")
        if (!manager.hasPrimaryClip()) {
            return JSONObject()
                .put("ok", true)
                .put("executed", true)
                .put("verified", true)
                .put("hasPrimaryClip", false)
                .put("text", JSONObject.NULL)
                .put("backend", "android_clipboard")
                .put("note", "Primary clip is empty or clipboard access is restricted in the background")
        }
        val clip = manager.primaryClip
            ?: return CodexProtocol.error(
                CodexErrorCode.RESTRICTED,
                "Clipboard content is restricted on Android 10+ when the app is not focused or the default IME",
            ).put("executed", false).put("verified", false)
        val item = if (clip.itemCount > 0) clip.getItemAt(0) else null
        val text = item?.coerceToText(context)?.toString()
        JSONObject()
            .put("ok", true)
            .put("executed", true)
            .put("verified", true)
            .put("hasPrimaryClip", true)
            .put("label", clip.description?.label?.toString() ?: JSONObject.NULL)
            .put("text", text ?: JSONObject.NULL)
            .put("hasText", text != null)
            .put("backend", "android_clipboard")
            .put("note", "Android 10+ restricts background clipboard reads; a restricted result is reported instead of cached data")
    } catch (exception: SecurityException) {
        CodexProtocol.error(
            CodexErrorCode.RESTRICTED,
            exception.message ?: "Clipboard access denied by Android",
        ).put("executed", false).put("verified", false)
    } catch (exception: Exception) {
        CodexProtocol.error(CodexErrorCode.INTERNAL_ERROR, exception.message ?: exception.javaClass.simpleName)
    }
    }

    fun write(context: Context, args: Map<String, String>): JSONObject {
        return try {
        val text = args["text"] ?: return CodexProtocol.error(CodexErrorCode.INVALID_ARGUMENT, "Missing text argument")
        val manager = context.getSystemService(Context.CLIPBOARD_SERVICE) as? ClipboardManager
            ?: return CodexProtocol.error(CodexErrorCode.BACKEND_UNAVAILABLE, "ClipboardManager unavailable")
        val clip = ClipData.newPlainText("codex", text)
        manager.setPrimaryClip(clip)
        val stored = runCatching { manager.hasPrimaryClip() }.getOrDefault(false)
        JSONObject()
            .put("ok", true)
            .put("action", "clipboard.write")
            .put("executed", true)
            .put("verified", false)
            .put("written", true)
            .put("hasPrimaryClip", stored)
            .put("backend", "android_clipboard")
            .put("reason", "Clipboard write dispatched; Android may restrict clipboard readback while in background")
    } catch (exception: Exception) {
        CodexProtocol.error(CodexErrorCode.INTERNAL_ERROR, exception.message ?: exception.javaClass.simpleName)
    }
    }

    fun clear(context: Context): JSONObject {
        return try {
        val manager = context.getSystemService(Context.CLIPBOARD_SERVICE) as? ClipboardManager
            ?: return CodexProtocol.error(CodexErrorCode.BACKEND_UNAVAILABLE, "ClipboardManager unavailable")
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
            manager.clearPrimaryClip()
        } else {
            manager.setPrimaryClip(ClipData.newPlainText("", ""))
        }
        JSONObject()
            .put("ok", true)
            .put("action", "clipboard.clear")
            .put("executed", true)
            .put("verified", true)
            .put("cleared", true)
            .put("backend", "android_clipboard")
    } catch (exception: Exception) {
        CodexProtocol.error(CodexErrorCode.INTERNAL_ERROR, exception.message ?: exception.javaClass.simpleName)
    }
    }
}