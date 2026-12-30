package com.kaori.codex.protocol

import org.json.JSONArray
import org.json.JSONObject
import java.util.concurrent.atomic.AtomicBoolean

/** Version of the backward-compatible Codex bridge JSON protocol. */
const val CODEX_PROTOCOL_VERSION = "1.0"

/** Structured bridge error codes returned in addition to the legacy `error` string. */
enum class CodexErrorCode(val wire: String) {
    INVALID_ARGUMENT("invalid_argument"),
    UNKNOWN_TOOL("unknown_tool"),
    UNSUPPORTED_OPERATION("unsupported_operation"),
    UNSUPPORTED_SDK("unsupported_sdk"),
    ACCESSIBILITY_UNAVAILABLE("accessibility_unavailable"),
    ACCESSIBILITY_ERROR("accessibility_error"),
    STALE_FRAME("stale_frame"),
    STALE_REFERENCE("stale_reference"),
    NOT_FOUND("not_found"),
    AMBIGUOUS_SELECTOR("ambiguous_selector"),
    NOT_EDITABLE("not_editable"),
    NOT_ACTIONABLE("not_actionable"),
    BACKEND_UNAVAILABLE("backend_unavailable"),
    PERMISSION_DENIED("permission_denied"),
    RESTRICTED("restricted"),
    TIMEOUT("timeout"),
    CANCELLED("cancelled"),
    CONFLICT("conflict"),
    BUSY("busy"),
    LIMIT_EXCEEDED("limit_exceeded"),
    ASSERTION_FAILED("assertion_failed"),
    WORKFLOW_ERROR("workflow_error"),
    IO_ERROR("io_error"),
    INTERNAL_ERROR("internal_error"),
}

/** Exception carrying a structured protocol error code. */
class CodexToolException(
    val code: CodexErrorCode,
    message: String,
    val details: JSONObject? = null,
) : RuntimeException(message)

/** Shared error object helpers. */
object CodexProtocol {
    /** Builds a legacy-compatible failure response with a structured error code. */
    fun error(
        code: CodexErrorCode,
        message: String,
        details: JSONObject? = null,
        extra: JSONObject? = null,
    ): JSONObject {
        val result = JSONObject()
            .put("ok", false)
            .put("error", message)
            .put("errorCode", code.wire)
        details?.let { result.put("details", it) }
        extra?.let { extra.keys().forEach { key -> result.put(key, extra.opt(key)) } }
        return result
    }

    /** Extracts an `errorCode` from a legacy failure object, falling back to `internal_error`. */
    fun errorCodeOf(response: JSONObject): String =
        response.optString("errorCode").takeIf { it.isNotBlank() }
            ?: if (response.optBoolean("ok")) "" else CodexErrorCode.INTERNAL_ERROR.wire

    /** Returns a shallow copy without internal transport-only keys. */
    fun cleanCopy(source: JSONObject): JSONObject = JSONObject(source.toString())
}

/** Per-request execution state shared across queue and handlers. */
class CodexRequestContext(
    val requestId: String,
    val tool: String,
    val timeoutMs: Long,
    val startedAt: Long,
    val cancelled: AtomicBoolean = AtomicBoolean(false),
    val rawArgsFingerprint: String = "",
) {
    /** Wall-clock deadline in milliseconds since epoch. */
    val deadlineAt: Long = System.currentTimeMillis() + timeoutMs

    fun remainingMs(): Long = deadlineAt - System.currentTimeMillis()

    fun isCancelled(): Boolean = cancelled.get()

    fun cancel() {
        cancelled.set(true)
    }

    /** Throws when the request was cancelled or exceeded its deadline. */
    fun ensureActive() {
        if (isCancelled()) {
            throw CodexToolException(CodexErrorCode.CANCELLED, "Request was cancelled")
        }
        if (remainingMs() <= 0) {
            throw CodexToolException(CodexErrorCode.TIMEOUT, "Request deadline exceeded")
        }
    }
}

/** Typed accessors over the flat string argument map used by Broadcast extras. */
class CodexArgs(private val values: Map<String, String>) {
    fun raw(): Map<String, String> = values

    fun has(name: String): Boolean = values.containsKey(name) && values[name] != null

    fun optional(name: String): String? = values[name]?.takeIf { it.isNotEmpty() }

    fun string(name: String): String? = optional(name)?.trim()?.takeIf { it.isNotEmpty() }

    fun requireString(name: String): String =
        string(name) ?: throw CodexToolException(CodexErrorCode.INVALID_ARGUMENT, "Missing $name argument")

    fun int(name: String, default: Int? = null): Int? {
        val text = string(name) ?: return default
        return text.toIntOrNull()
            ?: throw CodexToolException(CodexErrorCode.INVALID_ARGUMENT, "$name must be an integer")
    }

    fun requireInt(name: String): Int =
        int(name) ?: throw CodexToolException(CodexErrorCode.INVALID_ARGUMENT, "Missing $name argument")

    fun long(name: String, default: Long? = null): Long? {
        val text = string(name) ?: return default
        return text.toLongOrNull()
            ?: throw CodexToolException(CodexErrorCode.INVALID_ARGUMENT, "$name must be an integer")
    }

    fun requireLong(name: String): Long =
        long(name) ?: throw CodexToolException(CodexErrorCode.INVALID_ARGUMENT, "Missing $name argument")

    fun double(name: String, default: Double? = null): Double? {
        val text = string(name) ?: return default
        val value = text.toDoubleOrNull()
            ?: throw CodexToolException(CodexErrorCode.INVALID_ARGUMENT, "$name must be a number")
        if (!value.isFinite()) {
            throw CodexToolException(CodexErrorCode.INVALID_ARGUMENT, "$name must be finite")
        }
        return value
    }

    fun float(name: String, default: Float? = null): Float? = double(name, default?.toDouble())?.toFloat()

    fun bool(name: String, default: Boolean? = null): Boolean? {
        val text = string(name)?.lowercase() ?: return default
        return when (text) {
            "true", "1", "yes", "on" -> true
            "false", "0", "no", "off" -> false
            else -> throw CodexToolException(
                CodexErrorCode.INVALID_ARGUMENT,
                "$name must be a boolean",
            )
        }
    }

    fun jsonObject(name: String): JSONObject? {
        val text = string(name) ?: return null
        return try {
            JSONObject(text)
        } catch (exception: Exception) {
            throw CodexToolException(
                CodexErrorCode.INVALID_ARGUMENT,
                "$name must be a JSON object: ${exception.message}",
            )
        }
    }

    fun jsonArray(name: String): JSONArray? {
        val text = string(name) ?: return null
        return try {
            JSONArray(text)
        } catch (exception: Exception) {
            throw CodexToolException(
                CodexErrorCode.INVALID_ARGUMENT,
                "$name must be a JSON array: ${exception.message}",
            )
        }
    }

    fun enum(name: String, allowed: Set<String>, default: String? = null): String? {
        val value = string(name)?.lowercase() ?: return default
        if (value !in allowed) {
            throw CodexToolException(
                CodexErrorCode.INVALID_ARGUMENT,
                "$name must be one of ${allowed.joinToString(", ")}",
            )
        }
        return value
    }
}

/** Small JSON conversion helpers shared by bridge modules. */
object CodexJson {
    fun toMap(value: JSONObject?): Map<String, Any?> {
        if (value == null) return emptyMap()
        val map = LinkedHashMap<String, Any?>()
        val keys = value.keys()
        while (keys.hasNext()) {
            val key = keys.next()
            map[key] = unwrap(value.opt(key))
        }
        return map
    }

    fun unwrap(value: Any?): Any? = when (value) {
        null, JSONObject.NULL -> null
        is JSONObject -> toMap(value)
        is JSONArray -> (0 until value.length()).map { unwrap(value.opt(it)) }
        else -> value
    }

    fun wrap(value: Any?): Any = when (value) {
        null -> JSONObject.NULL
        is JSONObject, is JSONArray -> value
        is Map<*, *> -> JSONObject().also { target ->
            value.forEach { (key, item) -> target.put(key.toString(), wrap(item)) }
        }
        is Iterable<*> -> JSONArray().also { target ->
            value.forEach { target.put(wrap(it)) }
        }
        is Array<*> -> JSONArray().also { target ->
            value.forEach { target.put(wrap(it)) }
        }
        is Boolean, is Number, is String -> value
        else -> value.toString()
    }

    fun stringMap(value: JSONObject?): Map<String, String> {
        if (value == null) return emptyMap()
        val result = LinkedHashMap<String, String>()
        val keys = value.keys()
        while (keys.hasNext()) {
            val key = keys.next()
            val item = value.opt(key)
            if (item != null && item !== JSONObject.NULL) {
                result[key] = if (item is String) item else item.toString()
            }
        }
        return result
    }
}

/** Handler signature for one registered tool. */
fun interface CodexToolHandler {
    fun handle(
        context: android.content.Context,
        args: CodexArgs,
        request: CodexRequestContext,
    ): JSONObject
}
