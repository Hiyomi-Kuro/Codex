package com.kaori.codex.bridge

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.os.Bundle
import android.os.Process
import android.os.SystemClock
import android.util.Base64
import android.util.Log
import com.kaori.codex.protocol.CODEX_PROTOCOL_VERSION
import com.kaori.codex.protocol.CodexErrorCode
import com.kaori.codex.protocol.CodexProtocol
import com.kaori.codex.protocol.CodexToolCatalog
import com.kaori.codex.protocol.CodexToolRegistry
import org.json.JSONArray
import org.json.JSONObject
import java.util.UUID
import java.util.concurrent.CancellationException
import java.util.concurrent.ExecutionException
import java.util.concurrent.FutureTask
import java.util.concurrent.TimeUnit
import java.util.concurrent.TimeoutException

/** Handles DUMP-protected broadcasts and routes tool calls through the modular registry. */
class CodexBridgeReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        val pendingResult = goAsync()
        val requestId = validRequestId(intent.getStringExtra("requestId"))
            ?: UUID.randomUUID().toString()
        val op = intent.getStringExtra("op") ?: "unknown"
        val toolName = intent.getStringExtra("tool")?.takeIf { it.isNotBlank() }
        val operation = if (op == "tool" && toolName != null) toolName else op
        val timeoutMillis = computeTimeoutMillis(context, intent, op, toolName)
        runCatching {
            CodexRequestStore.markPending(context, requestId, operation)
        }
        val task = FutureTask<JSONObject> { dispatch(context, intent, requestId, timeoutMillis) }
        val dispatchThread = Thread(task, "CodexBridgeDispatch")
        dispatchThread.isDaemon = true
        dispatchThread.start()
        val worker = Thread({
            val startedAt = SystemClock.elapsedRealtime()
            val response = try {
                task.get(timeoutMillis, TimeUnit.MILLISECONDS)
            } catch (_: TimeoutException) {
                task.cancel(true)
                CodexToolRegistry.cancel(requestId)
                CodexProtocol.error(
                    CodexErrorCode.TIMEOUT,
                    "Bridge request timed out after " + timeoutMillis + "ms",
                    extra = JSONObject()
                        .put("status", "timeout")
                        .put("executed", JSONObject.NULL)
                        .put("verified", false)
                        .put("outcomeUnknown", true),
                )
            } catch (_: CancellationException) {
                CodexToolRegistry.cancel(requestId)
                CodexProtocol.error(
                    CodexErrorCode.CANCELLED,
                    "Bridge request was cancelled",
                    extra = JSONObject().put("status", "cancelled"),
                )
            } catch (interrupted: InterruptedException) {
                Thread.currentThread().interrupt()
                task.cancel(true)
                CodexToolRegistry.cancel(requestId)
                CodexProtocol.error(
                    CodexErrorCode.CANCELLED,
                    "Bridge request wait was interrupted",
                    extra = JSONObject().put("status", "cancelled"),
                )
            } catch (execution: ExecutionException) {
                Log.e(TAG, "Bridge request failed", execution.cause)
                CodexProtocol.error(
                    CodexErrorCode.INTERNAL_ERROR,
                    execution.cause?.message ?: "Bridge request failed",
                )
            } catch (exception: Exception) {
                Log.e(TAG, "Bridge request failed", exception)
                CodexProtocol.error(
                    CodexErrorCode.INTERNAL_ERROR,
                    exception.message ?: exception.javaClass.simpleName,
                )
            }
            val status = when {
                response.optString("status").isNotEmpty() -> response.optString("status")
                response.optBoolean("pending", false) -> "pending"
                response.optBoolean("ok", false) -> "ok"
                else -> "error"
            }
            response.put("requestId", requestId)
                .put("protocolVersion", CODEX_PROTOCOL_VERSION)
                .put("tool", operation)
                .put("status", status)
                .put("durationMs", SystemClock.elapsedRealtime() - startedAt)
            if (!response.has("executed")) response.put("executed", response.optBoolean("ok", false))
            if (!response.has("verified")) response.put("verified", false)
            if (!response.has("error")) response.put("error", JSONObject.NULL)
            if (!response.has("frameId")) response.put("frameId", JSONObject.NULL)
            if (!response.has("backend")) response.put("backend", "bridge")
            if (!response.has("errorCode")) {
                response.put("errorCode", if (response.optBoolean("ok", false)) JSONObject.NULL else CodexErrorCode.INTERNAL_ERROR.wire)
            }
            runCatching { CodexRequestStore.complete(context, requestId, response) }
            CodexHealth.record(operation, response)
            try {
                pendingResult.setResultCode(if (response.optBoolean("ok", false)) 0 else 1)
                pendingResult.setResultData(encoded(response))
            } finally {
                pendingResult.finish()
            }
        }, "CodexBridge")
        worker.isDaemon = true
        worker.start()
    }

    private fun computeTimeoutMillis(
        context: Context,
        intent: Intent,
        op: String,
        tool: String?,
    ): Long {
        val requested = intent.getLongExtra("timeoutMs", 0L).takeIf { it > 0L }
        if (requested != null) return requested.coerceIn(MIN_REQUEST_TIMEOUT_MS, MAX_REQUEST_TIMEOUT_MS)
        val specTimeout = if (op == "tool" && tool != null) {
            runCatching { CodexToolCatalog.load(context).spec(tool)?.timeoutMs }.getOrNull()
        } else {
            null
        }
        val base = maxOf(DEFAULT_REQUEST_TIMEOUT_MS, (specTimeout ?: 0L) + 1500L)
        return base.coerceIn(MIN_REQUEST_TIMEOUT_MS, MAX_REQUEST_TIMEOUT_MS)
    }

    private fun dispatch(context: Context, intent: Intent, requestId: String, timeoutMillis: Long): JSONObject {
        return when (intent.getStringExtra("op")) {
            "ping" -> ping()
            "tools" -> tools(context)
            "trace" -> trace(intent)
            "tool" -> dispatchTool(context, intent, requestId, timeoutMillis)
            else -> CodexProtocol.error(
                CodexErrorCode.UNSUPPORTED_OPERATION,
                "Missing or unsupported bridge operation",
            ).put("executed", false).put("verified", false)
        }
    }

    private fun dispatchTool(
        context: Context,
        intent: Intent,
        requestId: String,
        timeoutMillis: Long,
    ): JSONObject {
        val tool = intent.getStringExtra("tool")?.takeIf { it.isNotBlank() }
            ?: return CodexProtocol.error(CodexErrorCode.INVALID_ARGUMENT, "Missing tool name")
        val args = try {
            decodeArguments(intent)
        } catch (exception: Exception) {
            return CodexProtocol.error(
                CodexErrorCode.INVALID_ARGUMENT,
                exception.message ?: "Invalid arguments",
            )
        }
        return CodexToolRegistry.execute(
            context = context,
            tool = tool,
            rawArgs = args,
            requestId = requestId,
            timeoutMs = timeoutMillis,
        )
    }

    private fun ping(): JSONObject = JSONObject()
        .put("ok", true)
        .put("bridge", "codex")
        .put("package", "com.kaori.codex")
        .put("uid", Process.myUid())
        .put("protocolVersion", CODEX_PROTOCOL_VERSION)
        .put("accessibilityConnected", CodexAccessibilityService.connected() != null)

    private fun tools(context: Context): JSONObject {
        val catalog = CodexToolCatalog.load(context)
        val names = JSONArray()
        catalog.names().forEach(names::put)
        return JSONObject()
            .put("ok", true)
            .put("protocolVersion", CODEX_PROTOCOL_VERSION)
            .put("toolCount", catalog.tools.size)
            .put("tools", names)
            .put("catalog", catalog.toJson(includeSchema = true))
    }

    private fun trace(intent: Intent): JSONObject {
        val received = !decodeBase64(intent.getStringExtra("message64")).isNullOrEmpty()
        return JSONObject()
            .put("ok", true)
            .put("trace", "recorded")
            .put("messageReceived", received)
    }

    private fun decodeArguments(intent: Intent): Map<String, String> {
        val result = LinkedHashMap<String, String>()
        val extras: Bundle = intent.extras ?: return result
        extras.getString("argsJson64")?.let { encoded ->
            val jsonText = decodeBase64(encoded)
                ?: throw IllegalArgumentException("Invalid argsJson64")
            val json = JSONObject(jsonText)
            val keys = json.keys()
            while (keys.hasNext()) {
                val key = keys.next()
                val value = json.opt(key)
                if (value == null || value === JSONObject.NULL) continue
                result[key] = if (value is String) value else value.toString()
            }
        }
        extras.getString("args64")?.let { encoded ->
            val jsonText = decodeBase64(encoded) ?: return@let
            val json = JSONObject(jsonText)
            val keys = json.keys()
            while (keys.hasNext()) {
                val key = keys.next()
                val value = json.opt(key)
                if (value == null || value === JSONObject.NULL) continue
                result[key] = if (value is String) value else value.toString()
            }
        }
        for (key in extras.keySet()) {
            if (!key.startsWith("arg64.")) continue
            val name = key.removePrefix("arg64.")
            val value = extras.getString(key) ?: continue
            decodedArgument(value)?.let { result[name] = it }
        }
        return result
    }

    private fun decodedArgument(encoded: String): String? {
        if (encoded.isEmpty()) return ""
        val bytes = Base64.decode(encoded, Base64.DEFAULT)
        return String(bytes, Charsets.UTF_8)
    }

    private fun decodeBase64(value: String?): String? {
        if (value.isNullOrEmpty()) {
            return null
        }
        return String(Base64.decode(value, Base64.DEFAULT), Charsets.UTF_8)
    }

    private fun encoded(response: JSONObject): String =
        Base64.encodeToString(response.toString().toByteArray(Charsets.UTF_8), Base64.NO_WRAP)

    private fun validRequestId(value: String?): String? {
        return value?.takeIf { it.length in 1..96 && it.matches(Regex("[A-Za-z0-9._-]+")) }
    }

    private companion object {
        const val TAG = "CodexBridge"
        const val MIN_REQUEST_TIMEOUT_MS = 1000L
        const val DEFAULT_REQUEST_TIMEOUT_MS = 8000L
        const val MAX_REQUEST_TIMEOUT_MS = 65000L
    }
}
