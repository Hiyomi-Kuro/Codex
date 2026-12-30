package com.kaori.codex.protocol

import android.content.Context
import android.os.Build
import com.kaori.codex.bridge.CodexToolHandlers
import org.json.JSONArray
import org.json.JSONObject
import java.security.MessageDigest
import java.util.UUID

/** Central tool dispatcher: catalog lookup, schema validation, queueing and response envelope. */
object CodexToolRegistry {
    /** Executes a registered tool and returns a legacy-compatible response with unified envelope fields. */
    fun execute(
        context: Context,
        tool: String,
        rawArgs: Map<String, String>,
        requestId: String = "req-" + UUID.randomUUID(),
        timeoutMs: Long? = null,
    ): JSONObject {
        val startedAt = System.currentTimeMillis()
        val catalog = CodexToolCatalog.load(context)
        val spec = catalog.spec(tool)
            ?: return envelope(
                spec = null,
                tool = tool,
                requestId = requestId,
                startedAt = startedAt,
                response = CodexProtocol.error(
                    CodexErrorCode.UNKNOWN_TOOL,
                    "Unsupported tool: $tool",
                    extra = JSONObject().put("availableToolCount", catalog.tools.size),
                ),
                backendOverride = null,
            )
        if (spec.minSdk != null && Build.VERSION.SDK_INT < spec.minSdk) {
            return envelope(
                spec = spec,
                tool = tool,
                requestId = requestId,
                startedAt = startedAt,
                response = CodexProtocol.error(
                    CodexErrorCode.UNSUPPORTED_SDK,
                    "Tool $tool requires Android API ${spec.minSdk}+ (current ${Build.VERSION.SDK_INT})",
                ).put("executed", false).put("verified", false),
                backendOverride = null,
            )
        }
        val handler = CodexToolHandlers.handlerFor(tool)
            ?: return envelope(
                spec = spec,
                tool = tool,
                requestId = requestId,
                startedAt = startedAt,
                response = CodexProtocol.error(
                    CodexErrorCode.INTERNAL_ERROR,
                    "Tool is declared in the catalog but has no registered handler: $tool",
                ),
                backendOverride = null,
            )
        val validated = try {
            CodexSchemaValidator.validate(spec, rawArgs)
        } catch (exception: CodexToolException) {
            return envelope(
                spec = spec,
                tool = tool,
                requestId = requestId,
                startedAt = startedAt,
                response = CodexProtocol.error(exception.code, exception.message ?: exception.code.wire, exception.details),
                backendOverride = null,
            )
        } catch (exception: Exception) {
            return envelope(
                spec = spec,
                tool = tool,
                requestId = requestId,
                startedAt = startedAt,
                response = CodexProtocol.error(
                    CodexErrorCode.INVALID_ARGUMENT,
                    exception.message ?: "Invalid arguments",
                ),
                backendOverride = null,
            )
        }
        val effectiveTimeout = (timeoutMs ?: spec.timeoutMs)
            .coerceIn(CodexToolCatalog.MIN_TOOL_TIMEOUT_MS, CodexToolCatalog.MAX_TOOL_TIMEOUT_MS)
        val ctx = CodexRequestContext(
            requestId = requestId,
            tool = tool,
            timeoutMs = effectiveTimeout,
            startedAt = startedAt,
            rawArgsFingerprint = fingerprint(validated),
        )
        val response = try {
            CodexExecutionQueue.execute(spec, ctx) {
                try {
                    val result = handler.handle(context, CodexArgs(validated), ctx)
                    if (result.optBoolean("ok", false) || result.has("error")) {
                        result
                    } else {
                        result
                    }
                } catch (exception: CodexToolException) {
                    CodexProtocol.error(exception.code, exception.message ?: exception.code.wire, exception.details)
                } catch (exception: SecurityException) {
                    CodexProtocol.error(
                        CodexErrorCode.PERMISSION_DENIED,
                        exception.message ?: "Permission denied",
                    )
                } catch (exception: IllegalArgumentException) {
                    CodexProtocol.error(
                        CodexErrorCode.INVALID_ARGUMENT,
                        exception.message ?: "Invalid argument",
                    )
                } catch (exception: Exception) {
                    CodexProtocol.error(
                        CodexErrorCode.INTERNAL_ERROR,
                        exception.message ?: exception.javaClass.simpleName,
                    )
                }
            }
        } catch (exception: Exception) {
            CodexProtocol.error(
                CodexErrorCode.INTERNAL_ERROR,
                exception.message ?: exception.javaClass.simpleName,
            )
        }
        val backendOverride = response.optString("backend").takeIf { it.isNotBlank() }
        return envelope(
            spec = spec,
            tool = tool,
            requestId = requestId,
            startedAt = startedAt,
            response = response,
            backendOverride = backendOverride,
        )
    }

    /** Executes a tool from inside another handler (workflow/batch) with its own request ID. */
    fun executeChild(
        context: Context,
        tool: String,
        rawArgs: Map<String, String>,
        parentRequestId: String,
        stepIndex: Int,
        timeoutMs: Long? = null,
    ): JSONObject = execute(
        context = context,
        tool = tool,
        rawArgs = rawArgs,
        requestId = "$parentRequestId:${stepIndex}:${UUID.randomUUID().toString().take(8)}",
        timeoutMs = timeoutMs,
    )

    fun catalog(context: Context): CodexCatalog = CodexToolCatalog.load(context)

    fun cancel(requestId: String): JSONObject = CodexExecutionQueue.cancel(requestId)

    fun stats(): JSONObject = CodexStats.snapshot()

    fun capabilities(context: Context): JSONObject {
        val catalog = CodexToolCatalog.load(context)
        val errorCodes = JSONArray(CodexErrorCode.values().map { it.wire })
        val backends = JSONArray()
            .put("accessibility")
            .put("android")
            .put("storage")
            .put("adb")
            .put("shizuku")
            .put("mlkit")
            .put("workflow")
            .put("loopback")
        val features = JSONArray()
            .put("element_refs")
            .put("set_of_marks")
            .put("compact_ui_dump")
            .put("xpath_selectors")
            .put("ui_observe")
            .put("events")
            .put("workflow")
            .put("screen_capture")
            .put("screen_record")
            .put("screen_stream")
            .put("chunked_transfer")
            .put("idempotency")
            .put("loopback_server_optional")
        return JSONObject()
            .put("ok", true)
            .put("protocolVersion", CODEX_PROTOCOL_VERSION)
            .put("bridgeProtocolVersion", catalog.protocolVersion)
            .put("androidSdk", Build.VERSION.SDK_INT)
            .put("accessibilityConnected", com.kaori.codex.bridge.CodexAccessibilityService.connected() != null)
            .put("toolCount", catalog.tools.size)
            .put("errorCodes", errorCodes)
            .put("backends", backends)
            .put("features", features)
            .put("limits", JSONObject()
                .put("chunkBytes", 32 * 1024)
                .put("maxFileBytes", 8 * 1024 * 1024)
                .put("maxUiNodes", 600)
                .put("defaultToolTimeoutMs", CodexToolCatalog.DEFAULT_TOOL_TIMEOUT_MS)
                .put("maxToolTimeoutMs", CodexToolCatalog.MAX_TOOL_TIMEOUT_MS)
                .put("loopbackOnly", true))
    }

    /** Merges unified envelope fields into a legacy-compatible response without removing existing keys. */
    private fun envelope(
        spec: CodexToolSpec?,
        tool: String,
        requestId: String,
        startedAt: Long,
        response: JSONObject,
        backendOverride: String?,
    ): JSONObject {
        val durationMs = System.currentTimeMillis() - startedAt
        val ok = response.optBoolean("ok", false)
        val pending = response.optBoolean("pending", false)
        val result = JSONObject(response.toString())
        if (!result.has("errorCode") && !ok) {
            result.put("errorCode", CodexErrorCode.INTERNAL_ERROR.wire)
        }
        if (ok && !result.has("errorCode")) {
            result.put("errorCode", JSONObject.NULL)
        }
        val executed = when {
            result.has("executed") -> result.opt("executed")
            pending -> false
            ok -> true
            else -> false
        }
        val verified = when {
            result.has("verified") -> result.opt("verified")
            pending -> false
            spec != null && spec.mutating -> false
            else -> ok
        }
        val status = result.optString("status").takeIf { it.isNotBlank() }
            ?: when {
                pending -> "pending"
                ok -> "ok"
                else -> "error"
            }
        val backend = backendOverride
            ?: response.optString("backend").takeIf { it.isNotBlank() }
            ?: spec?.backends?.firstOrNull()
            ?: "bridge"
        val frameId = when {
            response.has("frameId") && !response.isNull("frameId") -> response.opt("frameId")
            response.optJSONObject("frame")?.has("id") == true -> response.optJSONObject("frame")?.opt("id")
            else -> JSONObject.NULL
        }
        val error = when {
            response.has("error") && !response.isNull("error") -> response.opt("error")
            ok -> JSONObject.NULL
            else -> "Tool failed"
        }
        result
            .put("requestId", requestId)
            .put("protocolVersion", CODEX_PROTOCOL_VERSION)
            .put("tool", tool)
            .put("ok", ok)
            .put("status", status)
            .put("executed", executed)
            .put("verified", verified)
            .put("durationMs", durationMs)
            .put("backend", backend)
            .put("frameId", frameId)
            .put("error", error)
        if (!result.has("errorCode")) {
            result.put("errorCode", if (ok) JSONObject.NULL else CodexErrorCode.INTERNAL_ERROR.wire)
        }
        CodexStats.recordTool(tool, ok, durationMs)
        return result
    }

    private fun fingerprint(args: Map<String, String>): String {
        val builder = StringBuilder()
        args.toSortedMap().forEach { (key, value) ->
            builder.append(key).append('=').append(value).append('\u0000')
        }
        val digest = MessageDigest.getInstance("SHA-256").digest(builder.toString().toByteArray(Charsets.UTF_8))
        return digest.joinToString("") { "%02x".format(it) }
    }
}
