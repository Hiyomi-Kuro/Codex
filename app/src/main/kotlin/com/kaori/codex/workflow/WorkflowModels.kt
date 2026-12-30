package com.kaori.codex.workflow

import com.kaori.codex.protocol.CodexJson
import org.json.JSONArray
import org.json.JSONObject

/** Control metadata attached to every workflow step. */
data class StepMeta(
    val id: String? = null,
    val condition: Any? = null,
    val retries: Int = 0,
    val retryDelayMs: Long = 0L,
    val timeoutMs: Long? = null,
    val onError: String = "stop",
    val save: String? = null,
    val description: String? = null,
)

sealed class WorkflowStep {
    abstract val meta: StepMeta
}

data class ToolStep(
    override val meta: StepMeta,
    val tool: String,
    val args: Map<String, Any?>,
) : WorkflowStep()

data class IfStep(
    override val meta: StepMeta,
    val condition: Any?,
    val thenSteps: List<WorkflowStep>,
    val elseSteps: List<WorkflowStep>,
) : WorkflowStep()

data class RepeatStep(
    override val meta: StepMeta,
    val count: Any?,
    val steps: List<WorkflowStep>,
) : WorkflowStep()

data class ForEachStep(
    override val meta: StepMeta,
    val items: Any?,
    val itemName: String,
    val steps: List<WorkflowStep>,
) : WorkflowStep()

data class SetStep(
    override val meta: StepMeta,
    val variable: String,
    val value: Any?,
) : WorkflowStep()

data class AssertStep(
    override val meta: StepMeta,
    val spec: Map<String, Any?>,
) : WorkflowStep()

data class ControlStep(
    override val meta: StepMeta,
    val kind: String,
    val sleepMs: Long = 0L,
) : WorkflowStep()

/** Parsed, validated-shape workflow definition. */
data class WorkflowDefinition(
    val id: String?,
    val name: String,
    val description: String?,
    val version: Int,
    val variables: Map<String, Any?>,
    val steps: List<WorkflowStep>,
) {
    fun toJson(): JSONObject = WorkflowSerializer.toJson(this)
}

object WorkflowAliases {
    val toolAliases: Map<String, String> = mapOf(
        "launch" to "app.launch",
        "start_app" to "app.launch",
        "open_app" to "app.launch",
        "stop_app" to "app.stop",
        "open_url" to "app.open_url",
        "click" to "ui.click",
        "tap_text" to "ui.click",
        "long_press" to "ui.long_press",
        "input" to "ui.input_text",
        "input_text" to "ui.input_text",
        "type" to "ui.input_text",
        "wait" to "ui.wait",
        "wait_for" to "ui.wait",
        "exists" to "ui.exists",
        "find" to "ui.find",
        "find_element" to "ui.find",
        "screenshot" to "screen.capture",
        "capture_screenshot" to "screen.capture",
        "observe" to "ui.observe",
        "swipe" to "ui.swipe",
        "scroll" to "ui.scroll",
        "press_key" to "ui.press_key",
        "back" to "ui.back",
        "home" to "ui.home",
        "recents" to "ui.recents",
        "notifications" to "ui.notifications",
        "quick_settings" to "ui.quick_settings",
        "lock_screen" to "ui.lock_screen",
        "read_file" to "file.read_text",
        "write_file" to "file.write_text",
    )

    val controlKeys = setOf(
        "id", "when", "if", "retries", "retryDelayMs", "timeoutMs", "onError", "save", "description",
        "tool", "args", "then", "else", "steps", "do", "repeat", "loop", "forEach", "for_each",
        "foreach", "set", "assert", "break", "continue", "noop", "sleep", "delay", "condition",
    )
}

class WorkflowParseException(message: String) : IllegalArgumentException(message)

/** Parses JSON/YAML workflow definitions into typed models. */
object WorkflowParser {
    private const val MAX_NESTING = 8
    private const val MAX_STATIC_STEPS = 200

    fun parseText(text: String, format: String = "auto"): WorkflowDefinition {
        val trimmed = text.trim()
        require(trimmed.isNotEmpty()) { "Workflow definition is empty" }
        val normalizedFormat = format.lowercase()
        val root = when (normalizedFormat) {
            "json" -> try {
                JSONObject(trimmed)
            } catch (exception: Exception) {
                throw WorkflowParseException("Invalid JSON workflow: ${exception.message}")
            }
            "yaml", "yml" -> try {
                MiniYaml.parseObject(trimmed)
            } catch (exception: Exception) {
                throw WorkflowParseException("Invalid YAML workflow: ${exception.message}")
            }
            "auto" -> if (trimmed.startsWith("{")) {
                try {
                    JSONObject(trimmed)
                } catch (exception: Exception) {
                    throw WorkflowParseException("Invalid JSON workflow: ${exception.message}")
                }
            } else {
                try {
                    MiniYaml.parseObject(trimmed)
                } catch (exception: Exception) {
                    throw WorkflowParseException("Invalid YAML workflow: ${exception.message}")
                }
            }
            else -> throw WorkflowParseException("Unsupported workflow format: $format")
        }
        return parseObject(root)
    }

    fun parseObject(root: JSONObject, id: String? = null): WorkflowDefinition {
        val name = root.optString("name").trim().takeIf { it.isNotEmpty() }
            ?: throw WorkflowParseException("Workflow name is required")
        val description = root.optString("description").takeIf { it.isNotBlank() }
        val version = root.optInt("version", 1)
        val variables = CodexJson.toMap(root.optJSONObject("variables"))
        val stepsArray = root.optJSONArray("steps")
            ?: throw WorkflowParseException("Workflow steps must be an array")
        val steps = parseSteps(stepsArray, 0)
        return WorkflowDefinition(
            id = id,
            name = name,
            description = description,
            version = version,
            variables = variables,
            steps = steps,
        )
    }

    private fun parseSteps(array: JSONArray, depth: Int): List<WorkflowStep> {
        if (depth > MAX_NESTING) {
            throw WorkflowParseException("Workflow nesting exceeds $MAX_NESTING levels")
        }
        val steps = ArrayList<WorkflowStep>()
        for (index in 0 until array.length()) {
            val obj = array.optJSONObject(index)
                ?: throw WorkflowParseException("Step ${index + 1} must be an object")
            steps += parseStep(obj, depth + 1)
        }
        return steps
    }

    private fun parseStep(obj: JSONObject, depth: Int): WorkflowStep {
        val meta = parseMeta(obj)
        if (obj.has("if") || obj.has("condition") && obj.has("then")) {
            val conditionRaw = obj.opt("if") ?: obj.opt("condition")
            var condition = conditionRaw
            var thenArray = obj.optJSONArray("then") ?: obj.optJSONArray("steps")
            var elseArray = obj.optJSONArray("else")
            if (conditionRaw is JSONObject && (conditionRaw.has("condition") || conditionRaw.has("then"))) {
                condition = conditionRaw.opt("condition") ?: conditionRaw.opt("when")
                thenArray = conditionRaw.optJSONArray("then") ?: thenArray
                elseArray = conditionRaw.optJSONArray("else") ?: elseArray
            }
            if (thenArray == null) throw WorkflowParseException("if step requires a then array")
            return IfStep(
                meta = meta,
                condition = CodexJson.unwrap(condition),
                thenSteps = parseSteps(thenArray, depth),
                elseSteps = elseArray?.let { parseSteps(it, depth) } ?: emptyList(),
            )
        }
        if (obj.has("repeat") || obj.has("loop")) {
            val raw = obj.opt("repeat") ?: obj.opt("loop")
            var count: Any? = raw
            var stepsArray = obj.optJSONArray("steps") ?: obj.optJSONArray("do")
            if (raw is JSONObject) {
                count = raw.opt("count") ?: raw.opt("times") ?: 1
                stepsArray = raw.optJSONArray("steps") ?: raw.optJSONArray("do") ?: stepsArray
            }
            if (count is Number) count = count.toLong()
            if (stepsArray == null) throw WorkflowParseException("repeat step requires a steps array")
            return RepeatStep(meta, CodexJson.unwrap(count), parseSteps(stepsArray, depth))
        }
        if (obj.has("forEach") || obj.has("for_each") || obj.has("foreach")) {
            val raw = obj.opt("forEach") ?: obj.opt("for_each") ?: obj.opt("foreach")
            var items: Any? = raw
            var itemName = obj.optString("as", "item").takeIf { it.isNotBlank() } ?: "item"
            var stepsArray = obj.optJSONArray("steps") ?: obj.optJSONArray("do")
            if (raw is JSONObject) {
                items = raw.opt("items") ?: raw.opt("in") ?: raw.opt("list")
                itemName = raw.optString("item").takeIf { it.isNotBlank() }
                    ?: raw.optString("as").takeIf { it.isNotBlank() }
                    ?: obj.optString("item", "item")
                stepsArray = raw.optJSONArray("steps") ?: raw.optJSONArray("do") ?: stepsArray
            }
            if (stepsArray == null) throw WorkflowParseException("forEach step requires a steps array")
            return ForEachStep(meta, CodexJson.unwrap(items), itemName, parseSteps(stepsArray, depth))
        }
        if (obj.has("set")) {
            val raw = obj.opt("set") ?: JSONObject.NULL
            val map = raw as? JSONObject
                ?: throw WorkflowParseException("set step requires an object with name and value")
            val name = map.optString("name").takeIf { it.isNotBlank() }
                ?: map.optString("var").takeIf { it.isNotBlank() }
                ?: map.optString("variable").takeIf { it.isNotBlank() }
                ?: throw WorkflowParseException("set step requires name")
            return SetStep(meta, name, CodexJson.unwrap(map.opt("value")))
        }
        if (obj.has("assert")) {
            val raw = obj.opt("assert")
            val spec = when (raw) {
                is JSONObject -> CodexJson.toMap(raw)
                is String -> mapOf("exists" to raw)
                else -> throw WorkflowParseException("assert step requires an object")
            }
            return AssertStep(meta, spec)
        }
        if (obj.optBoolean("break", false)) return ControlStep(meta, "break")
        if (obj.optBoolean("continue", false)) return ControlStep(meta, "continue")
        if (obj.has("noop") || obj.optBoolean("noop", false)) return ControlStep(meta, "noop")
        if (obj.has("sleep") || obj.has("delay")) {
            val raw = obj.opt("sleep") ?: obj.opt("delay")
            val ms = when (raw) {
                is Number -> raw.toLong()
                is String -> raw.toLongOrNull() ?: throw WorkflowParseException("sleep must be milliseconds")
                else -> throw WorkflowParseException("sleep must be milliseconds")
            }
            return ControlStep(meta, "sleep", ms)
        }
        if (obj.has("tool")) {
            val tool = obj.optString("tool").takeIf { it.isNotBlank() }
                ?: throw WorkflowParseException("tool step is missing tool name")
            val args = LinkedHashMap<String, Any?>()
            obj.optJSONObject("args")?.let { args.putAll(CodexJson.toMap(it)) }
            val keys = obj.keys()
            while (keys.hasNext()) {
                val key = keys.next()
                if (key == "tool" || key == "args" || key in WorkflowAliases.controlKeys) continue
                args[key] = CodexJson.unwrap(obj.opt(key))
            }
            return ToolStep(meta, tool, args)
        }
        // Single action key form: `- launch: {package: ...}`.
        val keys = obj.keys()
        var actionKey: String? = null
        while (keys.hasNext()) {
            val key = keys.next()
            if (key in WorkflowAliases.controlKeys) continue
            if (actionKey != null) {
                throw WorkflowParseException("Step has multiple action keys: $actionKey and $key")
            }
            actionKey = key
        }
        val key = actionKey ?: throw WorkflowParseException("Step has no action")
        val rawValue = obj.opt(key)
        if (key in setOf("then", "else")) throw WorkflowParseException("Orphan $key block")
        val tool = when {
            key.contains('.') -> key
            key in WorkflowAliases.toolAliases -> WorkflowAliases.toolAliases[key]!!
            else -> throw WorkflowParseException("Unsupported workflow action: $key")
        }
        var args = when (rawValue) {
            is JSONObject -> CodexJson.toMap(rawValue)
            is JSONArray -> mapOf("items" to CodexJson.unwrap(rawValue))
            is String -> mapOf(defaultScalarArg(key) to rawValue)
            is Number, is Boolean -> mapOf("value" to rawValue.toString())
            else -> emptyMap()
        }
        var effectiveMeta = meta
        if (tool == "screen.capture" && actionKey?.lowercase() in setOf("screenshot", "capture_screenshot")) {
            val name = args["name"] as? String
            if (!name.isNullOrBlank()) {
                if (effectiveMeta.save == null) effectiveMeta = effectiveMeta.copy(save = name)
                args = args - "name"
            }
        }
        return ToolStep(effectiveMeta, tool, args)
    }

    private fun defaultScalarArg(aliasKey: String): String = when (aliasKey.lowercase()) {
        "launch", "start_app", "open_app", "stop_app" -> "package"
        "click", "tap_text", "wait", "wait_for", "exists", "find", "find_element" -> "text"
        "input", "input_text", "type" -> "text"
        "open_url" -> "url"
        "read_file", "write_file" -> "path"
        "press_key", "key" -> "key"
        else -> "text"
    }

    private fun parseMeta(obj: JSONObject): StepMeta {
        val id = obj.optString("id").takeIf { it.isNotBlank() }
        val condition = if (obj.has("when")) CodexJson.unwrap(obj.opt("when")) else null
        val retries = if (obj.has("retries")) {
            val value = obj.opt("retries")
            when (value) {
                is Number -> value.toInt()
                is String -> value.toIntOrNull() ?: throw WorkflowParseException("retries must be an integer")
                else -> throw WorkflowParseException("retries must be an integer")
            }
        } else 0
        val retryDelayMs = if (obj.has("retryDelayMs")) {
            val value = obj.opt("retryDelayMs")
            when (value) {
                is Number -> value.toLong()
                is String -> value.toLongOrNull() ?: throw WorkflowParseException("retryDelayMs must be an integer")
                else -> throw WorkflowParseException("retryDelayMs must be an integer")
            }
        } else 0L
        val timeoutMs = if (obj.has("timeoutMs") && !obj.isNull("timeoutMs")) {
            val value = obj.opt("timeoutMs")
            when (value) {
                is Number -> value.toLong()
                is String -> value.toLongOrNull() ?: throw WorkflowParseException("timeoutMs must be an integer")
                else -> throw WorkflowParseException("timeoutMs must be an integer")
            }
        } else null
        val onError = obj.optString("onError", "stop").lowercase().takeIf { it.isNotBlank() } ?: "stop"
        if (onError !in setOf("stop", "continue", "break")) {
            throw WorkflowParseException("onError must be stop, continue, or break")
        }
        val save = obj.optString("save").takeIf { it.isNotBlank() }
        val description = obj.optString("description").takeIf { it.isNotBlank() }
        return StepMeta(
            id = id,
            condition = condition,
            retries = retries,
            retryDelayMs = retryDelayMs,
            timeoutMs = timeoutMs,
            onError = onError,
            save = save,
            description = description,
        )
    }
}

/** Serializes parsed workflow models back to normalized JSON. */
object WorkflowSerializer {
    fun toJson(definition: WorkflowDefinition): JSONObject = JSONObject()
        .put("name", definition.name)
        .apply {
            definition.description?.let { put("description", it) }
            put("version", definition.version)
            put("variables", CodexJson.wrap(definition.variables))
            put("steps", stepsToJson(definition.steps))
        }

    private fun stepsToJson(steps: List<WorkflowStep>): JSONArray {
        val array = JSONArray()
        steps.forEach { array.put(stepToJson(it)) }
        return array
    }

    private fun stepToJson(step: WorkflowStep): JSONObject {
        val obj = JSONObject()
        with(step.meta) {
            id?.let { obj.put("id", it) }
            condition?.let { obj.put("when", CodexJson.wrap(it)) }
            if (retries > 0) obj.put("retries", retries)
            if (retryDelayMs > 0) obj.put("retryDelayMs", retryDelayMs)
            timeoutMs?.let { obj.put("timeoutMs", it) }
            if (onError != "stop") obj.put("onError", onError)
            save?.let { obj.put("save", it) }
            description?.let { obj.put("description", it) }
        }
        when (step) {
            is ToolStep -> {
                obj.put("tool", step.tool)
                obj.put("args", CodexJson.wrap(step.args))
            }
            is IfStep -> {
                obj.put("if", CodexJson.wrap(step.condition))
                obj.put("then", stepsToJson(step.thenSteps))
                if (step.elseSteps.isNotEmpty()) obj.put("else", stepsToJson(step.elseSteps))
            }
            is RepeatStep -> {
                obj.put("repeat", JSONObject()
                    .put("count", CodexJson.wrap(step.count))
                    .put("steps", stepsToJson(step.steps)))
            }
            is ForEachStep -> {
                obj.put("forEach", JSONObject()
                    .put("items", CodexJson.wrap(step.items))
                    .put("item", step.itemName)
                    .put("steps", stepsToJson(step.steps)))
            }
            is SetStep -> {
                obj.put("set", JSONObject()
                    .put("name", step.variable)
                    .put("value", CodexJson.wrap(step.value)))
            }
            is AssertStep -> {
                obj.put("assert", CodexJson.wrap(step.spec))
            }
            is ControlStep -> when (step.kind) {
                "sleep" -> obj.put("sleep", step.sleepMs)
                else -> obj.put(step.kind, true)
            }
        }
        return obj
    }
}

/** Validation result with normalized JSON and human-readable diagnostics. */
data class WorkflowValidation(
    val valid: Boolean,
    val errors: List<String>,
    val warnings: List<String>,
    val normalized: JSONObject?,
)

object WorkflowValidator {
    private const val MAX_LOOP_ITERATIONS = 100
    private const val MAX_RETRIES = 10
    private const val MAX_STEPS = 500

    fun validateText(
        text: String,
        format: String = "auto",
        knownTools: Set<String>? = null,
        retrySafe: ((String) -> Boolean)? = null,
    ): WorkflowValidation {
        val definition = try {
            WorkflowParser.parseText(text, format)
        } catch (exception: Exception) {
            return WorkflowValidation(false, listOf(exception.message ?: "Invalid workflow"), emptyList(), null)
        }
        return validate(definition, knownTools, retrySafe)
    }

    fun validate(
        definition: WorkflowDefinition,
        knownTools: Set<String>? = null,
        retrySafe: ((String) -> Boolean)? = null,
    ): WorkflowValidation {
        val errors = ArrayList<String>()
        val warnings = ArrayList<String>()
        if (definition.name.isBlank()) errors += "Workflow name is required"
        if (definition.version != 1) warnings += "Unknown workflow version ${definition.version}; treating as version 1"
        if (definition.steps.isEmpty()) errors += "Workflow must contain at least one step"
        val ids = HashSet<String>()
        var count = 0
        fun validateSteps(steps: List<WorkflowStep>, path: String, inLoop: Boolean) {
            for ((index, step) in steps.withIndex()) {
                count++
                val label = step.meta.id?.let { "step '$it'" } ?: "$path[${index + 1}]"
                if (step.meta.id != null) {
                    if (!ids.add(step.meta.id!!)) warnings += "Duplicate step id: ${step.meta.id}"
                }
                if (step.meta.retries !in 0..MAX_RETRIES) {
                    errors += "$label retries must be between 0 and $MAX_RETRIES"
                }
                if (step.meta.retryDelayMs !in 0..10_000) {
                    errors += "$label retryDelayMs must be between 0 and 10000"
                }
                step.meta.timeoutMs?.let {
                    if (it !in 100..300_000) errors += "$label timeoutMs must be between 100 and 300000"
                }
                when (step) {
                    is ToolStep -> {
                        if (knownTools != null && step.tool !in knownTools) {
                            errors += "$label uses unknown tool: ${step.tool}"
                        }
                        if (step.meta.retries > 0 && retrySafe != null && !retrySafe(step.tool)) {
                            errors += "$label requests automatic retries for mutating/non-idempotent tool ${step.tool}; retries are only allowed for read-only idempotent tools"
                        }
                    }
                    is IfStep -> {
                        validateSteps(step.thenSteps, "$label.then", inLoop)
                        validateSteps(step.elseSteps, "$label.else", inLoop)
                    }
                    is RepeatStep -> {
                        val literal = literalNumber(step.count)
                        if (literal != null) {
                            if (literal < 0 || literal > MAX_LOOP_ITERATIONS) {
                                errors += "$label repeat count must be between 0 and $MAX_LOOP_ITERATIONS"
                            }
                        } else if (step.count == null) {
                            errors += "$label repeat requires a count"
                        }
                        validateSteps(step.steps, "$label.repeat", true)
                    }
                    is ForEachStep -> {
                        if (step.items == null) errors += "$label forEach requires items"
                        val literalList = literalList(step.items)
                        if (literalList != null && literalList.size > MAX_LOOP_ITERATIONS) {
                            errors += "$label forEach literal list exceeds $MAX_LOOP_ITERATIONS items"
                        }
                        if (step.itemName.isBlank()) errors += "$label forEach requires an item variable name"
                        validateSteps(step.steps, "$label.forEach", true)
                    }
                    is SetStep -> if (step.variable.isBlank()) errors += "$label set requires a variable name"
                    is AssertStep -> {
                        val supported = setOf("exists", "notExists", "variable", "equals", "notEquals", "contains", "matches", "truthy")
                        val unknown = step.spec.keys.filter { it !in supported }
                        if (unknown.isNotEmpty()) {
                            warnings += "$label assert has unsupported key(s): ${unknown.joinToString(", ")}"
                        }
                        if (step.spec.isEmpty()) errors += "$label assert requires at least one condition"
                    }
                    is ControlStep -> {
                        if ((step.kind == "break" || step.kind == "continue") && !inLoop) {
                            errors += "$label ${step.kind} is only valid inside a loop"
                        }
                        if (step.kind == "sleep" && step.sleepMs !in 0..60_000) {
                            errors += "$label sleep must be between 0 and 60000 ms"
                        }
                    }
                }
            }
        }
        validateSteps(definition.steps, "steps", false)
        if (count > MAX_STEPS) errors += "Workflow contains $count steps; maximum is $MAX_STEPS"
        return WorkflowValidation(
            valid = errors.isEmpty(),
            errors = errors,
            warnings = warnings,
            normalized = if (errors.isEmpty()) definition.toJson() else null,
        )
    }

    private fun literalNumber(value: Any?): Int? = when (value) {
        is Number -> value.toInt()
        is String -> value.trim().toIntOrNull()
        else -> null
    }

    private fun literalList(value: Any?): List<Any?>? = when (value) {
        is List<*> -> value
        is JSONArray -> (0 until value.length()).map { CodexJson.unwrap(value.opt(it)) }
        else -> null
    }
}
