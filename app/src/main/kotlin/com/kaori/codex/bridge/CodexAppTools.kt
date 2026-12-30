package com.kaori.codex.bridge

import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.pm.ApplicationInfo
import android.content.pm.PackageInstaller
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import com.kaori.codex.protocol.CodexErrorCode
import com.kaori.codex.protocol.CodexJson
import com.kaori.codex.protocol.CodexProtocol
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream

/** Structured application management tools using PackageManager, Intents, PackageInstaller and ADB. */
object CodexAppTools {
    private val PACKAGE_PATTERN = Regex("[A-Za-z][A-Za-z0-9_]*(\\.[A-Za-z0-9_]+)+")
    private const val MAX_APK_BYTES = 512L * 1024 * 1024

    fun list(context: Context, args: Map<String, String>): JSONObject {
        return try {
        val pm = context.packageManager
        val query = args["query"]?.takeIf { it.isNotBlank() }?.lowercase()
        val includeSystem = args["includeSystem"]?.lowercase()?.toBooleanStrictOrNull() ?: true
        val launchableOnly = args["launchableOnly"]?.lowercase()?.toBooleanStrictOrNull() ?: false
        val limit = (args["limit"]?.toIntOrNull() ?: 100).coerceIn(1, 500)
        val offset = (args["offset"]?.toIntOrNull() ?: 0).coerceAtLeast(0)
        val entries = ArrayList<JSONObject>()
        val apps = pm.getInstalledApplications(0)
        for (app in apps) {
            val isSystem = (app.flags and ApplicationInfo.FLAG_SYSTEM) != 0
            if (!includeSystem && isSystem) continue
            if (query != null && !app.packageName.lowercase().contains(query)) {
                // Package filter can reject cheaply before loading label/launch intent.
                val label = runCatching { app.loadLabel(pm).toString() }.getOrDefault(app.packageName)
                if (!label.lowercase().contains(query)) continue
            }
            val launchIntent = runCatching { pm.getLaunchIntentForPackage(app.packageName) }.getOrNull()
            if (launchableOnly && launchIntent == null) continue
            val label = runCatching { app.loadLabel(pm).toString() }.getOrDefault(app.packageName)
            if (query != null && !app.packageName.lowercase().contains(query) &&
                !label.lowercase().contains(query)
            ) continue
            val packageInfo = runCatching { pm.getPackageInfo(app.packageName, 0) }.getOrNull()
            entries += JSONObject()
                .put("package", app.packageName)
                .put("label", label)
                .put("versionName", packageInfo?.versionName ?: JSONObject.NULL)
                .put("versionCode", packageInfo?.let { versionCode(it) } ?: JSONObject.NULL)
                .put("system", isSystem)
                .put("enabled", app.enabled)
                .put("launchable", launchIntent != null)
        }
        entries.sortBy { it.optString("package") }
        val page = entries.drop(offset).take(limit)
        JSONObject()
            .put("ok", true)
            .put("total", entries.size)
            .put("offset", offset)
            .put("limit", limit)
            .put("count", page.size)
            .put("apps", JSONArray(page))
    } catch (exception: Exception) {
        CodexProtocol.error(CodexErrorCode.INTERNAL_ERROR, exception.message ?: exception.javaClass.simpleName)
    }
    }

    fun info(context: Context, args: Map<String, String>): JSONObject {
        return try {
        val packageName = requirePackage(args)
        val pm = context.packageManager
        val app = pm.getApplicationInfo(packageName, 0)
        val packageInfo = pm.getPackageInfo(packageName, 0)
        val launchIntent = pm.getLaunchIntentForPackage(packageName)
        JSONObject()
            .put("ok", true)
            .put("package", packageName)
            .put("label", runCatching { app.loadLabel(pm).toString() }.getOrDefault(packageName))
            .put("versionName", packageInfo.versionName ?: JSONObject.NULL)
            .put("versionCode", versionCode(packageInfo))
            .put("system", (app.flags and ApplicationInfo.FLAG_SYSTEM) != 0)
            .put("updatedSystemApp", (app.flags and ApplicationInfo.FLAG_UPDATED_SYSTEM_APP) != 0)
            .put("enabled", app.enabled)
            .put("uid", app.uid)
            .put("targetSdk", app.targetSdkVersion)
            .put("processName", app.processName ?: JSONObject.NULL)
            .put("firstInstallTime", packageInfo.firstInstallTime)
            .put("lastUpdateTime", packageInfo.lastUpdateTime)
            .put("launchActivity", launchIntent?.component?.className ?: JSONObject.NULL)
            .put("launchable", launchIntent != null)
    } catch (exception: IllegalArgumentException) {
        CodexProtocol.error(CodexErrorCode.INVALID_ARGUMENT, exception.message ?: "Invalid package")
    } catch (exception: PackageManager.NameNotFoundException) {
        CodexProtocol.error(CodexErrorCode.NOT_FOUND, "Package not found: ${args["package"]}")
    } catch (exception: Exception) {
        CodexProtocol.error(CodexErrorCode.INTERNAL_ERROR, exception.message ?: exception.javaClass.simpleName)
    }
    }

    fun current(service: CodexAccessibilityService?, args: Map<String, String>): JSONObject {
        if (service == null) return CodexUiTools.unavailable("app.current")
        return try {
            val tree = CodexUiTools.collectTree(service, com.kaori.codex.accessibility.UiTreeOptions(assignRefs = false))
                ?: return CodexUiTools.unavailable("app.current")
            val snapshot = tree.snapshot
            JSONObject()
                .put("ok", true)
                .put("package", snapshot.packageName ?: JSONObject.NULL)
                .put("windowClass", snapshot.className ?: JSONObject.NULL)
                .put("windowId", snapshot.windowId)
                .put("fingerprint", snapshot.fingerprint)
                .put("bounds", JSONObject()
                    .put("left", snapshot.windowLeft)
                    .put("top", snapshot.windowTop)
                    .put("right", snapshot.windowRight)
                    .put("bottom", snapshot.windowBottom))
                .put("executed", true)
                .put("verified", true)
        } catch (exception: Exception) {
            CodexProtocol.error(CodexErrorCode.INTERNAL_ERROR, exception.message ?: exception.javaClass.simpleName)
        }
    }

    fun activities(context: Context, args: Map<String, String>): JSONObject {
        return try {
        val pm = context.packageManager
        val limit = (args["limit"]?.toIntOrNull() ?: 100).coerceIn(1, 500)
        val offset = (args["offset"]?.toIntOrNull() ?: 0).coerceAtLeast(0)
        val packageName = args["package"]?.takeIf { it.isNotBlank() }
        val items = ArrayList<JSONObject>()
        if (packageName != null) {
            require(packageName.matches(PACKAGE_PATTERN)) { "Invalid package name" }
            val info = pm.getPackageInfo(packageName, PackageManager.GET_ACTIVITIES)
            info.activities?.forEach { activity ->
                items += JSONObject()
                    .put("package", packageName)
                    .put("activity", activity.name)
                    .put("exported", activity.exported)
                    .put("enabled", activity.enabled)
            }
        } else {
            val query = Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_LAUNCHER)
            pm.queryIntentActivities(query, 0).forEach { resolved ->
                items += JSONObject()
                    .put("package", resolved.activityInfo.packageName)
                    .put("activity", resolved.activityInfo.name)
                    .put("label", resolved.loadLabel(pm).toString())
                    .put("enabled", resolved.activityInfo.enabled)
            }
        }
        items.sortWith(compareBy({ it.optString("package") }, { it.optString("activity") }))
        val page = items.drop(offset).take(limit)
        JSONObject()
            .put("ok", true)
            .put("package", packageName ?: JSONObject.NULL)
            .put("total", items.size)
            .put("offset", offset)
            .put("limit", limit)
            .put("count", page.size)
            .put("activities", JSONArray(page))
    } catch (exception: PackageManager.NameNotFoundException) {
        CodexProtocol.error(CodexErrorCode.NOT_FOUND, "Package not found: ${args["package"]}")
    } catch (exception: IllegalArgumentException) {
        CodexProtocol.error(CodexErrorCode.INVALID_ARGUMENT, exception.message ?: "Invalid argument")
    } catch (exception: Exception) {
        CodexProtocol.error(CodexErrorCode.INTERNAL_ERROR, exception.message ?: exception.javaClass.simpleName)
    }
    }

    fun launch(context: Context, args: Map<String, String>): JSONObject {
        return try {
        val requested = args["app"]?.takeIf { it.isNotBlank() }
        val requestedPackage = args["package"]?.takeIf { it.isNotBlank() }
        val explicitActivity = args["activity"]?.takeIf { it.isNotBlank() }
        val action = args["action"]?.takeIf { it.isNotBlank() }
        val data = args["data"]?.takeIf { it.isNotBlank() }
        val extras = args["extras"]?.takeIf { it.isNotBlank() }?.let { JSONObject(it) }
        val pm = context.packageManager
        var packageName: String? = requestedPackage ?: requested?.takeIf { it.matches(PACKAGE_PATTERN) }
        var launchIntent: Intent? = null
        if (packageName != null && explicitActivity != null) {
            val component = android.content.ComponentName(packageName, normalizeActivityName(packageName, explicitActivity))
            launchIntent = Intent(action ?: Intent.ACTION_MAIN).setComponent(component)
        } else if (packageName != null && (action != null || data != null)) {
            launchIntent = Intent(action ?: Intent.ACTION_VIEW).apply {
                if (data != null) setData(Uri.parse(data))
                setPackage(packageName)
            }
        } else if (packageName != null) {
            launchIntent = pm.getLaunchIntentForPackage(packageName)
            if (launchIntent == null && explicitActivity == null) {
                val launcherQuery = Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_LAUNCHER)
                val match = pm.queryIntentActivities(launcherQuery, PackageManager.MATCH_DEFAULT_ONLY)
                    .firstOrNull { it.activityInfo.packageName == packageName }
                if (match != null) {
                    launchIntent = Intent(launcherQuery).setClassName(
                        match.activityInfo.packageName,
                        match.activityInfo.name,
                    )
                }
            }
        }
        if (launchIntent == null && requested != null) {
            val launcherQuery = Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_LAUNCHER)
            val match = pm.queryIntentActivities(launcherQuery, PackageManager.MATCH_DEFAULT_ONLY).firstOrNull {
                pm.getApplicationLabel(it.activityInfo.applicationInfo).toString().equals(requested, ignoreCase = true)
            }
            if (match != null) {
                packageName = match.activityInfo.packageName
                launchIntent = Intent(launcherQuery).setClassName(
                    match.activityInfo.packageName,
                    match.activityInfo.name,
                )
            }
        }
        if (packageName == null) {
            return CodexProtocol.error(CodexErrorCode.INVALID_ARGUMENT, "Missing app or package argument")
        }
        val intent = launchIntent ?: return CodexProtocol.error(
            CodexErrorCode.NOT_FOUND,
            "App not found or has no launch activity: ${requested ?: packageName}",
        )
        if (data != null && intent.data == null) intent.data = Uri.parse(data)
        if (action != null && intent.action == null) intent.action = action
        extras?.let { obj ->
            val keys = obj.keys()
            while (keys.hasNext()) {
                val key = keys.next()
                val value = obj.opt(key)
                if (value is String || value is Number || value is Boolean) intent.putExtra(key, value.toString())
            }
        }
        intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        context.startActivity(intent)
        val waitMs = (args["waitMs"]?.toLongOrNull() ?: 600L).coerceIn(0L, 30_000L)
        val service = CodexAccessibilityService.connected()
        var verified = false
        var foregroundPackage: String? = null
        if (service != null) {
            val deadline = System.currentTimeMillis() + waitMs
            while (true) {
                val snapshot = CodexUiTools.collectTree(
                    service,
                    com.kaori.codex.accessibility.UiTreeOptions(assignRefs = false),
                )?.snapshot
                foregroundPackage = snapshot?.packageName
                if (foregroundPackage == packageName) {
                    verified = true
                    break
                }
                if (System.currentTimeMillis() >= deadline) break
                try {
                    Thread.sleep(100)
                } catch (_: InterruptedException) {
                    Thread.currentThread().interrupt()
                    break
                }
            }
            if (waitMs == 0L) verified = foregroundPackage == packageName
        }
        JSONObject()
            .put("ok", true)
            .put("action", "app.launch")
            .put("executed", true)
            .put("verified", verified)
            .put("package", packageName)
            .put("activity", intent.component?.className ?: JSONObject.NULL)
            .put("foregroundPackage", foregroundPackage ?: JSONObject.NULL)
            .put("backend", "android")
            .put("reason", if (verified) {
                "Foreground package matches the launched package"
            } else if (service == null) {
                "Accessibility unavailable; launch dispatch cannot be visually confirmed"
            } else {
                "Launch intent dispatched; target package was not observed in the foreground before waitMs"
            })
    } catch (exception: IllegalArgumentException) {
        CodexProtocol.error(CodexErrorCode.INVALID_ARGUMENT, exception.message ?: "Invalid launch argument")
    } catch (exception: Exception) {
        CodexProtocol.error(CodexErrorCode.BACKEND_UNAVAILABLE, exception.message ?: exception.javaClass.simpleName)
    }
    }

    fun stop(context: Context, args: Map<String, String>): JSONObject {
        return try {
        val packageName = requirePackage(args)
        if (packageName == context.packageName) {
            return CodexProtocol.error(CodexErrorCode.PERMISSION_DENIED, "Refusing to force-stop the bridge app itself")
        }
        val service = CodexAccessibilityService.connected()
        val before = service?.let {
            CodexUiTools.collectTree(it, com.kaori.codex.accessibility.UiTreeOptions(assignRefs = false))?.snapshot?.packageName
        }
        val exec = AdbServerClient.exec("am force-stop $packageName", timeoutMs = 5000, maxOutputBytes = 16 * 1024)
        val ok = exec.exitCode == 0 && !exec.timedOut
        if (!ok) {
            return CodexProtocol.error(
                CodexErrorCode.BACKEND_UNAVAILABLE,
                "ADB force-stop failed",
                extra = JSONObject()
                    .put("exitCode", exec.exitCode ?: JSONObject.NULL)
                    .put("output", exec.outputText.take(2048)),
            ).put("executed", false).put("verified", false)
        }
        val waitMs = (args["waitMs"]?.toLongOrNull() ?: 300L).coerceIn(0L, 5000L)
        var after: String? = null
        if (service != null) {
            val deadline = System.currentTimeMillis() + waitMs
            while (true) {
                after = CodexUiTools.collectTree(service, com.kaori.codex.accessibility.UiTreeOptions(assignRefs = false))?.snapshot?.packageName
                if (after != packageName) break
                if (System.currentTimeMillis() >= deadline) break
                try {
                    Thread.sleep(100)
                } catch (_: InterruptedException) {
                    Thread.currentThread().interrupt()
                    break
                }
            }
        }
        val verified = service != null && after != packageName
        JSONObject()
            .put("ok", true)
            .put("action", "app.stop")
            .put("executed", true)
            .put("verified", verified)
            .put("package", packageName)
            .put("backend", "adb")
            .put("beforePackage", before ?: JSONObject.NULL)
            .put("foregroundPackage", after ?: JSONObject.NULL)
            .put("reason", if (verified) "Target package is no longer foreground" else "force-stop dispatched; foreground result not confirmed")
    } catch (exception: IllegalArgumentException) {
        CodexProtocol.error(CodexErrorCode.INVALID_ARGUMENT, exception.message ?: "Invalid package")
    } catch (exception: Exception) {
        CodexProtocol.error(CodexErrorCode.BACKEND_UNAVAILABLE, exception.message ?: exception.javaClass.simpleName)
    }
    }

    fun restart(context: Context, args: Map<String, String>): JSONObject {
        val packageName = args["package"]?.takeIf { it.isNotBlank() }
            ?: args["app"]?.takeIf { it.matches(PACKAGE_PATTERN) }
            ?: return CodexProtocol.error(CodexErrorCode.INVALID_ARGUMENT, "package is required")
        val stopResult = stop(context, mapOf("package" to packageName, "waitMs" to "300"))
        if (!stopResult.optBoolean("ok")) return stopResult.put("action", "app.restart")
        val launchResult = launch(
            context,
            mapOf("package" to packageName, "waitMs" to (args["waitMs"] ?: "800")),
        )
        return JSONObject()
            .put("ok", launchResult.optBoolean("ok"))
            .put("action", "app.restart")
            .put("package", packageName)
            .put("executed", stopResult.optBoolean("executed") && launchResult.optBoolean("executed"))
            .put("verified", launchResult.optBoolean("verified"))
            .put("stop", stopResult)
            .put("launch", launchResult)
            .apply { if (!launchResult.optBoolean("ok")) put("error", launchResult.optString("error")) }
    }

    fun install(context: Context, args: Map<String, String>, requestId: String): JSONObject {
        return try {
        val path = args["path"]?.takeIf { it.isNotBlank() }
            ?: return CodexProtocol.error(CodexErrorCode.INVALID_ARGUMENT, "Missing path argument")
        val file = CodexFileStore.fileFor(context, path)
        require(file.isFile) { "APK file not found: $path" }
        require(file.length() in 1..MAX_APK_BYTES) { "APK size is outside the allowed range" }
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.LOLLIPOP) {
            return CodexProtocol.error(CodexErrorCode.UNSUPPORTED_SDK, "PackageInstaller requires Android 5+")
        }
        val installer = context.packageManager.packageInstaller
        val params = PackageInstaller.SessionParams(PackageInstaller.SessionParams.MODE_FULL_INSTALL).apply {
            setSize(file.length())
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                setRequireUserAction(PackageInstaller.SessionParams.USER_ACTION_NOT_REQUIRED)
            }
        }
        val sessionId = installer.createSession(params)
        val session = installer.openSession(sessionId)
        try {
            FileInputStream(file).use { input ->
                session.openWrite("base.apk", 0, file.length()).use { output ->
                    val buffer = ByteArray(64 * 1024)
                    while (true) {
                        val count = input.read(buffer)
                        if (count < 0) break
                        output.write(buffer, 0, count)
                    }
                    session.fsync(output)
                }
            }
            val intent = Intent(context, CodexInstallStatusReceiver::class.java)
                .setAction(ACTION_INSTALL_STATUS)
                .putExtra(EXTRA_REQUEST_ID, requestId)
            val pendingFlags = PendingIntent.FLAG_UPDATE_CURRENT or
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) PendingIntent.FLAG_MUTABLE else 0
            val pendingIntent = PendingIntent.getBroadcast(context, sessionId, intent, pendingFlags)
            session.commit(pendingIntent.intentSender)
            CodexInstallTracker.register(context, sessionId, requestId, path)
            JSONObject()
                .put("ok", true)
                .put("action", "app.install")
                .put("pending", true)
                .put("status", "pending_confirmation")
                .put("sessionId", sessionId)
                .put("requestId", requestId)
                .put("path", path)
                .put("size", file.length())
                .put("executed", true)
                .put("verified", false)
                .put("backend", "package_installer")
                .put("reason", "Install session committed; Android confirmation may be required. Poll app.install_status.")
        } finally {
            runCatching { session.close() }
        }
    } catch (exception: IllegalArgumentException) {
        CodexProtocol.error(CodexErrorCode.INVALID_ARGUMENT, exception.message ?: "Invalid install argument")
    } catch (exception: SecurityException) {
        CodexProtocol.error(
            CodexErrorCode.PERMISSION_DENIED,
            exception.message ?: "Install permission denied",
        )
    } catch (exception: Exception) {
        CodexProtocol.error(CodexErrorCode.IO_ERROR, exception.message ?: exception.javaClass.simpleName)
    }
    }

    fun installStatus(context: Context, args: Map<String, String>): JSONObject {
        val sessionId = args["sessionId"]?.toIntOrNull()
        val requestId = args["requestId"]?.takeIf { it.isNotBlank() }
        if (sessionId == null && requestId == null) {
            return CodexProtocol.error(CodexErrorCode.INVALID_ARGUMENT, "sessionId or requestId is required")
        }
        val record = CodexInstallTracker.find(context, sessionId, requestId)
            ?: return CodexProtocol.error(CodexErrorCode.NOT_FOUND, "Unknown install session")
        return JSONObject(record.toString())
            .put("ok", true)
            .put("action", "app.install_status")
            .put("installed", record.optString("status") == "success")
    }

    fun uninstall(context: Context, args: Map<String, String>): JSONObject {
        val packageName = args["package"]?.takeIf { it.matches(PACKAGE_PATTERN) }
            ?: return CodexProtocol.error(CodexErrorCode.INVALID_ARGUMENT, "Missing or invalid package argument")
        if (packageName == context.packageName) {
            return CodexProtocol.error(CodexErrorCode.PERMISSION_DENIED, "Refusing to request self-uninstall")
        }
        val intent = Intent(Intent.ACTION_UNINSTALL_PACKAGE, Uri.parse("package:$packageName"))
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        return try {
            context.startActivity(intent)
            JSONObject()
                .put("ok", true)
                .put("action", "app.uninstall")
                .put("package", packageName)
                .put("userConfirmationRequired", true)
                .put("executed", true)
                .put("verified", false)
                .put("backend", "android")
        } catch (exception: Exception) {
            CodexProtocol.error(CodexErrorCode.BACKEND_UNAVAILABLE, exception.message ?: exception.javaClass.simpleName)
        }
    }

    fun openUrl(context: Context, args: Map<String, String>): JSONObject {
        return try {
        val url = args["url"]?.takeIf { it.isNotBlank() }
            ?: return CodexProtocol.error(CodexErrorCode.INVALID_ARGUMENT, "Missing url argument")
        val uri = Uri.parse(url)
        val scheme = uri.scheme?.lowercase()
        if (scheme !in setOf("http", "https", "mailto", "tel", "content")) {
            return CodexProtocol.error(CodexErrorCode.INVALID_ARGUMENT, "Unsupported URL scheme: $scheme")
        }
        val intent = Intent(Intent.ACTION_VIEW, uri).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        args["package"]?.takeIf { it.isNotBlank() }?.let {
            require(it.matches(PACKAGE_PATTERN)) { "Invalid package name" }
            intent.setPackage(it)
        }
        context.startActivity(intent)
        JSONObject()
            .put("ok", true)
            .put("action", "app.open_url")
            .put("url", url)
            .put("executed", true)
            .put("verified", false)
            .put("backend", "android")
    } catch (exception: IllegalArgumentException) {
        CodexProtocol.error(CodexErrorCode.INVALID_ARGUMENT, exception.message ?: "Invalid URL")
    } catch (exception: Exception) {
        CodexProtocol.error(CodexErrorCode.BACKEND_UNAVAILABLE, exception.message ?: exception.javaClass.simpleName)
    }
    }

    fun startActivity(context: Context, args: Map<String, String>): JSONObject {
        return try {
        val packageName = args["package"]?.takeIf { it.isNotBlank() }
        val activity = args["activity"]?.takeIf { it.isNotBlank() }
        val action = args["action"]?.takeIf { it.isNotBlank() }
        val data = args["data"]?.takeIf { it.isNotBlank() }
        val categories = args["categories"]?.takeIf { it.isNotBlank() }?.let { JSONArray(it) }
        val extras = args["extras"]?.takeIf { it.isNotBlank() }?.let { JSONObject(it) }
        if (packageName == null && activity == null && action == null) {
            return CodexProtocol.error(CodexErrorCode.INVALID_ARGUMENT, "package, activity, or action is required")
        }
        if (packageName != null && !packageName.matches(PACKAGE_PATTERN)) {
            return CodexProtocol.error(CodexErrorCode.INVALID_ARGUMENT, "Invalid package name")
        }
        val intent = Intent()
        if (action != null) intent.action = action
        if (data != null) intent.data = Uri.parse(data)
        if (packageName != null) intent.setPackage(packageName)
        if (activity != null) {
            if (activity.startsWith(".")) {
                val pkg = packageName
                    ?: return CodexProtocol.error(CodexErrorCode.INVALID_ARGUMENT, "Relative activity requires package")
                intent.setClassName(pkg, pkg + activity)
            } else if (packageName != null && !activity.contains('/')) {
                intent.setClassName(packageName, activity)
            } else {
                intent.component = android.content.ComponentName.unflattenFromString(activity)
                    ?: return CodexProtocol.error(CodexErrorCode.INVALID_ARGUMENT, "Invalid activity component")
            }
        }
        if (categories != null) {
            for (index in 0 until categories.length()) {
                val category = categories.optString(index)
                if (category.isNotBlank()) intent.addCategory(category)
            }
        }
        extras?.let { obj ->
            val keys = obj.keys()
            while (keys.hasNext()) {
                val key = keys.next()
                val value = obj.opt(key)
                if (value is String || value is Number || value is Boolean) intent.putExtra(key, value.toString())
            }
        }
        intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        context.startActivity(intent)
        JSONObject()
            .put("ok", true)
            .put("action", "app.start_activity")
            .put("executed", true)
            .put("verified", false)
            .put("package", packageName ?: JSONObject.NULL)
            .put("component", intent.component?.flattenToShortString() ?: JSONObject.NULL)
            .put("backend", "android")
    } catch (exception: IllegalArgumentException) {
        CodexProtocol.error(CodexErrorCode.INVALID_ARGUMENT, exception.message ?: "Invalid intent argument")
    } catch (exception: Exception) {
        CodexProtocol.error(CodexErrorCode.BACKEND_UNAVAILABLE, exception.message ?: exception.javaClass.simpleName)
    }
    }

    fun clearCache(context: Context, args: Map<String, String>): JSONObject {
        val packageName = try {
            requirePackage(args)
        } catch (exception: IllegalArgumentException) {
            return CodexProtocol.error(CodexErrorCode.INVALID_ARGUMENT, exception.message ?: "Invalid package")
        }
        val exec = AdbServerClient.exec(
            "pm clear --cache-only $packageName",
            timeoutMs = 8000,
            maxOutputBytes = 16 * 1024,
        )
        val output = exec.outputText.trim()
        val storedSuccess = output.contains("Success", ignoreCase = true)
        if (exec.exitCode != 0 || exec.timedOut || !storedSuccess) {
            return CodexProtocol.error(
                if (output.contains("Unknown option", ignoreCase = true)) {
                    CodexErrorCode.UNSUPPORTED_OPERATION
                } else {
                    CodexErrorCode.BACKEND_UNAVAILABLE
                },
                "pm clear --cache-only failed: ${output.ifBlank { "exit code ${exec.exitCode}" }}",
                extra = JSONObject()
                    .put("exitCode", exec.exitCode ?: JSONObject.NULL)
                    .put("timedOut", exec.timedOut)
                    .put("output", output.take(2048)),
            ).put("executed", false).put("verified", false)
        }
        return JSONObject()
            .put("ok", true)
            .put("action", "app.clear_cache")
            .put("package", packageName)
            .put("executed", true)
            .put("verified", true)
            .put("backend", "adb")
            .put("output", output)
    }

    fun clearData(context: Context, args: Map<String, String>): JSONObject {
        val confirm = args["confirm"]?.lowercase()?.toBooleanStrictOrNull() ?: false
        if (!confirm) {
            return CodexProtocol.error(
                CodexErrorCode.PERMISSION_DENIED,
                "app.clear_data requires confirm=true",
            ).put("executed", false).put("verified", false)
        }
        val packageName = try {
            requirePackage(args)
        } catch (exception: IllegalArgumentException) {
            return CodexProtocol.error(CodexErrorCode.INVALID_ARGUMENT, exception.message ?: "Invalid package")
        }
        if (packageName == context.packageName) {
            return CodexProtocol.error(CodexErrorCode.PERMISSION_DENIED, "Refusing to clear the bridge app's own data")
        }
        val exec = AdbServerClient.exec("pm clear $packageName", timeoutMs = 8000, maxOutputBytes = 16 * 1024)
        val output = exec.outputText.trim()
        val ok = exec.exitCode == 0 && !exec.timedOut && output.contains("Success", ignoreCase = true)
        if (!ok) {
            return CodexProtocol.error(
                CodexErrorCode.BACKEND_UNAVAILABLE,
                "pm clear failed: ${output.ifBlank { "exit code ${exec.exitCode}" }}",
                extra = JSONObject().put("output", output.take(2048)),
            ).put("executed", false).put("verified", false)
        }
        return JSONObject()
            .put("ok", true)
            .put("action", "app.clear_data")
            .put("package", packageName)
            .put("executed", true)
            .put("verified", true)
            .put("backend", "adb")
            .put("output", output)
    }

    private fun requirePackage(args: Map<String, String>): String {
        val packageName = args["package"]?.takeIf { it.isNotBlank() }
            ?: throw IllegalArgumentException("Missing package argument")
        require(packageName.matches(PACKAGE_PATTERN)) { "Invalid package name" }
        return packageName
    }

    private fun versionCode(packageInfo: android.content.pm.PackageInfo): Long =
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
            packageInfo.longVersionCode
        } else {
            @Suppress("DEPRECATION")
            packageInfo.versionCode.toLong()
        }

    private fun normalizeActivityName(packageName: String, activity: String): String = when {
        activity.startsWith(".") -> packageName + activity
        !activity.contains('.') -> "$packageName.$activity"
        else -> activity
    }

    const val ACTION_INSTALL_STATUS = "com.kaori.codex.INSTALL_STATUS"
    const val EXTRA_REQUEST_ID = "codex_request_id"
}

/** Tracks PackageInstaller session outcomes across receiver callbacks. */
object CodexInstallTracker {
    private const val FILE_NAME = "codex-installs.json"
    private const val TTL_MS = 24 * 60 * 60 * 1000L
    private val lock = Any()

    fun register(context: Context, sessionId: Int, requestId: String, path: String) = synchronized(lock) {
        val root = read(context)
        cleanup(root)
        root.put(sessionId.toString(), JSONObject()
            .put("sessionId", sessionId)
            .put("requestId", requestId)
            .put("path", path)
            .put("status", "pending")
            .put("createdAt", System.currentTimeMillis())
            .put("updatedAt", System.currentTimeMillis()))
        write(context, root)
    }

    fun update(context: Context, sessionId: Int, status: String, message: String?, packageName: String?) =
        synchronized(lock) {
            val root = read(context)
            val existing = root.optJSONObject(sessionId.toString()) ?: JSONObject()
            existing.put("sessionId", sessionId)
                .put("status", status)
                .put("message", message ?: JSONObject.NULL)
                .put("packageName", packageName ?: existing.opt("packageName") ?: JSONObject.NULL)
                .put("updatedAt", System.currentTimeMillis())
            root.put(sessionId.toString(), existing)
            write(context, root)
        }

    fun find(context: Context, sessionId: Int?, requestId: String?): JSONObject? = synchronized(lock) {
        val root = read(context)
        if (sessionId != null) return root.optJSONObject(sessionId.toString())
        val keys = root.keys()
        while (keys.hasNext()) {
            val item = root.optJSONObject(keys.next()) ?: continue
            if (requestId != null && item.optString("requestId") == requestId) return item
        }
        null
    }

    private fun read(context: Context): JSONObject {
        return try {
        val file = File(context.filesDir, FILE_NAME)
        if (file.isFile) JSONObject(file.readText(Charsets.UTF_8)) else JSONObject()
    } catch (_: Exception) {
        JSONObject()
    }
    }

    private fun write(context: Context, root: JSONObject) {
        val temporary = File(context.filesDir, ".$FILE_NAME.tmp")
        FileOutputStream(temporary).use { it.write(root.toString().toByteArray(Charsets.UTF_8)) }
        val target = File(context.filesDir, FILE_NAME)
        if (target.exists()) target.delete()
        temporary.renameTo(target)
    }

    private fun cleanup(root: JSONObject) {
        val cutoff = System.currentTimeMillis() - TTL_MS
        val iterator = root.keys()
        val remove = ArrayList<String>()
        while (iterator.hasNext()) {
            val key = iterator.next()
            if (root.optJSONObject(key)?.optLong("createdAt", 0L) ?: 0L < cutoff) remove += key
        }
        remove.forEach { root.remove(it) }
    }
}

/** Receives PackageInstaller commit status broadcasts and continues any confirmation activity. */
class CodexInstallStatusReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        if (intent.action != CodexAppTools.ACTION_INSTALL_STATUS) return
        val sessionId = intent.getIntExtra(PackageInstaller.EXTRA_SESSION_ID, -1)
        if (sessionId < 0) return
        val status = intent.getIntExtra(PackageInstaller.EXTRA_STATUS, PackageInstaller.STATUS_FAILURE)
        val message = intent.getStringExtra(PackageInstaller.EXTRA_STATUS_MESSAGE)
        val packageName = intent.getStringExtra(PackageInstaller.EXTRA_PACKAGE_NAME)
        if (status == PackageInstaller.STATUS_PENDING_USER_ACTION) {
            @Suppress("DEPRECATION")
            val confirmation = intent.getParcelableExtra<Intent>(Intent.EXTRA_INTENT)
            CodexInstallTracker.update(context, sessionId, "pending_user_action", message, packageName)
            if (confirmation != null) {
                runCatching {
                    context.startActivity(confirmation.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
                }
            }
            return
        }
        val label = when (status) {
            PackageInstaller.STATUS_SUCCESS -> "success"
            PackageInstaller.STATUS_FAILURE_ABORTED -> "aborted"
            PackageInstaller.STATUS_FAILURE_BLOCKED -> "blocked"
            PackageInstaller.STATUS_FAILURE_CONFLICT -> "conflict"
            PackageInstaller.STATUS_FAILURE_INCOMPATIBLE -> "incompatible"
            PackageInstaller.STATUS_FAILURE_INVALID -> "invalid"
            PackageInstaller.STATUS_FAILURE_STORAGE -> "storage_error"
            else -> "failure"
        }
        CodexInstallTracker.update(context, sessionId, label, message, packageName)
    }
}