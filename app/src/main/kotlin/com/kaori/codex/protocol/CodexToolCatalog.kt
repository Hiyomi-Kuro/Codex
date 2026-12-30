package com.kaori.codex.protocol

import android.content.Context
import org.json.JSONArray
import org.json.JSONObject
import java.util.concurrent.ConcurrentHashMap

/** Declarative metadata for one registered bridge tool. */
data class CodexToolSpec(
    val name: String,
    val category: String,
    val summary: String,
    val description: String,
    val params: JSONObject,
    val returns: JSONObject,
    val defaults: JSONObject,
    val backends: List<String>,
    val minSdk: Int?,
    val timeoutMs: Long,
    val mutating: Boolean,
    val cancellable: Boolean,
    val idempotent: Boolean,
    val lane: String,
    val tags: List<String>,
) {
    fun toJson(): JSONObject = JSONObject()
        .put("name", name)
        .put("category", category)
        .put("summary", summary)
        .put("description", description)
        .put("params", params)
        .put("returns", returns)
        .put("defaults", defaults)
        .put("backends", JSONArray(backends))
        .put("minSdk", minSdk ?: JSONObject.NULL)
        .put("timeoutMs", timeoutMs)
        .put("mutating", mutating)
        .put("cancellable", cancellable)
        .put("idempotent", idempotent)
        .put("lane", lane)
        .put("tags", JSONArray(tags))
}

/** Loads and caches the tool catalog stored in app assets. */
object CodexToolCatalog {
    private const val ASSET_NAME = "tool-catalog.json"
    private val cached = ConcurrentHashMap<String, CodexCatalog>()

    fun load(context: Context): CodexCatalog {
        val key = context.packageName
        cached[key]?.let { return it }
        val text = context.assets.open(ASSET_NAME).bufferedReader(Charsets.UTF_8).use { it.readText() }
        return parse(text).also { cached[key] = it }
    }

    fun parse(text: String): CodexCatalog {
        val root = JSONObject(text)
        val tools = root.optJSONArray("tools") ?: JSONArray()
        val specs = LinkedHashMap<String, CodexToolSpec>()
        for (index in 0 until tools.length()) {
            val item = tools.optJSONObject(index) ?: continue
            val spec = parseSpec(item)
            require(!specs.containsKey(spec.name)) { "Duplicate tool in catalog: ${spec.name}" }
            specs[spec.name] = spec
        }
        return CodexCatalog(root.optString("protocolVersion", CODEX_PROTOCOL_VERSION), specs)
    }

    private fun parseSpec(item: JSONObject): CodexToolSpec {
        val name = item.optString("name").takeIf { it.isNotBlank() }
            ?: throw IllegalArgumentException("Catalog tool entry is missing name")
        return CodexToolSpec(
            name = name,
            category = item.optString("category", name.substringBefore('.')),
            summary = item.optString("summary", name),
            description = item.optString("description", item.optString("summary", name)),
            params = item.optJSONObject("params") ?: JSONObject().put("type", "object"),
            returns = item.optJSONObject("returns") ?: JSONObject().put("type", "object"),
            defaults = item.optJSONObject("defaults") ?: JSONObject(),
            backends = item.optJSONArray("backends")?.let { array ->
                (0 until array.length()).mapNotNull { array.optString(it).takeIf(String::isNotBlank) }
            } ?: listOf("android"),
            minSdk = item.optInt("minSdk").takeIf { item.has("minSdk") && !item.isNull("minSdk") },
            timeoutMs = item.optLong("timeoutMs", DEFAULT_TOOL_TIMEOUT_MS)
                .coerceIn(MIN_TOOL_TIMEOUT_MS, MAX_TOOL_TIMEOUT_MS),
            mutating = item.optBoolean("mutating", false),
            cancellable = item.optBoolean("cancellable", false),
            idempotent = item.optBoolean("idempotent", !item.optBoolean("mutating", false)),
            lane = item.optString("lane", "").takeIf { it.isNotBlank() }
                ?: defaultLane(item.optString("category", name.substringBefore('.')), item.optBoolean("mutating", false)),
            tags = item.optJSONArray("tags")?.let { array ->
                (0 until array.length()).mapNotNull { array.optString(it).takeIf(String::isNotBlank) }
            } ?: emptyList(),
        )
    }

    private fun defaultLane(category: String, mutating: Boolean): String = when {
        category == "workflow" -> "async"
        category == "ui" || category == "event" -> if (mutating) "ui" else "read"
        mutating -> "write"
        else -> "read"
    }

    const val DEFAULT_TOOL_TIMEOUT_MS = 8_000L
    const val MIN_TOOL_TIMEOUT_MS = 1_000L
    const val MAX_TOOL_TIMEOUT_MS = 65_000L
}

/** Parsed catalog with lookup helpers. */
class CodexCatalog(
    val protocolVersion: String,
    val tools: Map<String, CodexToolSpec>,
) {
    fun spec(name: String): CodexToolSpec? = tools[name]

    fun names(): List<String> = tools.keys.toList()

    fun byCategory(category: String?): List<CodexToolSpec> =
        tools.values.filter { category.isNullOrBlank() || it.category == category }

    fun toJson(includeSchema: Boolean = true): JSONObject {
        val array = JSONArray()
        tools.values.forEach { spec ->
            array.put(if (includeSchema) spec.toJson() else JSONObject()
                .put("name", spec.name)
                .put("category", spec.category)
                .put("summary", spec.summary)
                .put("mutating", spec.mutating))
        }
        return JSONObject()
            .put("protocolVersion", protocolVersion)
            .put("toolCount", tools.size)
            .put("tools", array)
    }
}

/** Validates flat Broadcast argument strings against a tool's JSON Schema subset. */
object CodexSchemaValidator {
    /** Applies defaults and validates all documented arguments, returning the normalized string map. */
    fun validate(spec: CodexToolSpec, raw: Map<String, String>): Map<String, String> {
        val schema = spec.params
        val properties = schema.optJSONObject("properties") ?: JSONObject()
        val result = LinkedHashMap<String, String>()
        raw.forEach { (key, value) -> result[key] = value }
        val keys = spec.defaults.keys()
        while (keys.hasNext()) {
            val key = keys.next()
            if (!result.containsKey(key) || result[key].isNullOrEmpty()) {
                val value = spec.defaults.opt(key)
                if (value != null && value !== JSONObject.NULL) {
                    result[key] = stringifyDefault(value)
                }
            }
        }
        val required = schema.optJSONArray("required")
        if (required != null) {
            for (index in 0 until required.length()) {
                val name = required.optString(index)
                if (name.isNotBlank() && result[name].isNullOrEmpty()) {
                    throw CodexToolException(
                        CodexErrorCode.INVALID_ARGUMENT,
                        "Missing required argument '$name' for ${spec.name}",
                    )
                }
            }
        }
        val propertyKeys = properties.keys()
        while (propertyKeys.hasNext()) {
            val key = propertyKeys.next()
            val value = result[key]
            if (value == null) continue
            validateStringValue(key, value, properties.optJSONObject(key) ?: JSONObject(), "$")
        }
        val additional = schema.optBoolean("additionalProperties", true)
        if (!additional) {
            val extras = result.keys.filter { it != "requestId" && !properties.has(it) }
            if (extras.isNotEmpty()) {
                throw CodexToolException(
                    CodexErrorCode.INVALID_ARGUMENT,
                    "Unknown argument(s) for ${spec.name}: ${extras.joinToString(", ")}",
                )
            }
        }
        return result
    }

    private fun stringifyDefault(value: Any): String = when (value) {
        is JSONObject, is JSONArray -> value.toString()
        else -> value.toString()
    }

    private fun validateStringValue(path: String, value: String, schema: JSONObject, prefix: String) {
        val type = schema.optString("type", "string")
        if (schema.has("enum")) {
            val allowed = schema.optJSONArray("enum") ?: JSONArray()
            val allowedValues = (0 until allowed.length()).map { allowed.opt(it).toString() }
            if (value !in allowedValues) {
                throw invalid(path, "must be one of ${allowedValues.joinToString(", ")}")
            }
        }
        when (type) {
            "string" -> {
                val minLength = schema.optInt("minLength", -1)
                val maxLength = schema.optInt("maxLength", -1)
                if (minLength >= 0 && value.length < minLength) invalid(path, "must be at least $minLength characters")
                if (maxLength >= 0 && value.length > maxLength) invalid(path, "must be at most $maxLength characters")
                if (schema.has("pattern")) {
                    val pattern = schema.optString("pattern")
                    if (!Regex(pattern).matches(value)) invalid(path, "must match pattern $pattern")
                }
            }
            "integer" -> {
                val parsed = value.toLongOrNull() ?: invalid(path, "must be an integer")
                checkRange(path, parsed.toDouble(), schema)
            }
            "number" -> {
                val parsed = value.toDoubleOrNull() ?: invalid(path, "must be a number")
                if (!parsed.isFinite()) invalid(path, "must be finite")
                checkRange(path, parsed, schema)
            }
            "boolean" -> {
                if (value.lowercase() !in setOf("true", "false", "1", "0")) {
                    invalid(path, "must be a boolean")
                }
            }
            "object" -> {
                val parsed = try {
                    JSONObject(value)
                } catch (_: Exception) {
                    invalid(path, "must be a JSON object")
                }
                validateJsonValue(path, parsed, schema)
            }
            "array" -> {
                val parsed = try {
                    JSONArray(value)
                } catch (_: Exception) {
                    invalid(path, "must be a JSON array")
                }
                validateJsonValue(path, parsed, schema)
            }
        }
    }

    private fun validateJsonValue(path: String, value: Any, schema: JSONObject) {
        val type = schema.optString("type", "")
        when (type) {
            "object" -> {
                if (value !is JSONObject) invalid(path, "must be an object")
                val properties = schema.optJSONObject("properties") ?: JSONObject()
                val required = schema.optJSONArray("required")
                if (required != null) {
                    for (index in 0 until required!!.length()) {
                        val name = required.optString(index)
                        if (!value.has(name) || value.isNull(name)) {
                            invalid("$path.$name", "is required")
                        }
                    }
                }
                val keys = value.keys()
                while (keys.hasNext()) {
                    val key = keys.next()
                    val childSchema = properties.optJSONObject(key)
                    if (childSchema != null) {
                        validateJsonValue("$path.$key", value.opt(key), childSchema)
                    } else if (schema.optBoolean("additionalProperties", true).not()) {
                        throw CodexToolException(
                            CodexErrorCode.INVALID_ARGUMENT,
                            "Argument $path.$key is not allowed",
                        )
                    }
                }
            }
            "array" -> {
                if (value !is JSONArray) invalid(path, "must be an array")
                val minItems = schema.optInt("minItems", -1)
                val maxItems = schema.optInt("maxItems", -1)
                if (minItems >= 0 && value.length() < minItems) invalid(path, "must have at least $minItems items")
                if (maxItems >= 0 && value.length() > maxItems) invalid(path, "must have at most $maxItems items")
                val itemSchema = schema.optJSONObject("items")
                if (itemSchema != null) {
                    for (index in 0 until value.length()) {
                        validateJsonValue("$path[$index]", value.opt(index), itemSchema)
                    }
                }
            }
            "string" -> {
                if (value !is String) invalid(path, "must be a string")
                if (schema.has("enum")) {
                    val allowed = schema.optJSONArray("enum") ?: JSONArray()
                    if ((0 until allowed.length()).none { allowed.opt(it).toString() == value }) {
                        invalid(path, "must be one of the documented values")
                    }
                }
            }
            "integer" -> {
                val number = when (value) {
                    is Int -> value.toLong()
                    is Long -> value
                    is Number -> value.toDouble().let { if (it == it.toLong().toDouble()) it.toLong() else null }
                    else -> null
                } ?: invalid(path, "must be an integer")
                checkRange(path, number.toDouble(), schema)
            }
            "number" -> {
                val number = (value as? Number)?.toDouble() ?: invalid(path, "must be a number")
                checkRange(path, number, schema)
            }
            "boolean" -> if (value !is Boolean) invalid(path, "must be a boolean")
        }
    }

    private fun checkRange(path: String, value: Double, schema: JSONObject) {
        if (schema.has("minimum") && value < schema.optDouble("minimum")) {
            invalid(path, "must be >= ${schema.optDouble("minimum")}")
        }
        if (schema.has("maximum") && value > schema.optDouble("maximum")) {
            invalid(path, "must be <= ${schema.optDouble("maximum")}")
        }
    }

    private fun invalid(path: String, message: String): Nothing =
        throw CodexToolException(CodexErrorCode.INVALID_ARGUMENT, "$path $message")
}
