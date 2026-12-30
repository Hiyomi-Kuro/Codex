package com.kaori.codex.workflow

import com.kaori.codex.protocol.CodexJson
import org.json.JSONArray
import org.json.JSONObject

class WorkflowExpressionException(message: String) : IllegalArgumentException(message)

/** Variable interpolation and lookup for workflows (`${name}` and `${name.path}`). */
object WorkflowExpression {
    private val EXACT = Regex("^\\$\\{([^}]+)}$")
    private val EMBEDDED = Regex("\\$\\{([^}]+)}")

    fun resolve(value: Any?, variables: Map<String, Any?>): Any? {
        if (value is String) {
            val exact = EXACT.matchEntire(value)
            if (exact != null) {
                return lookup(exact.groupValues[1].trim(), variables)
            }
            return EMBEDDED.replace(value) { match ->
                val resolved = lookup(match.groupValues[1].trim(), variables)
                stringify(resolved)
            }
        }
        if (value is JSONObject) {
            return resolve(CodexJson.toMap(value), variables)
        }
        if (value is JSONArray) {
            return (0 until value.length()).map { resolve(CodexJson.unwrap(value.opt(it)), variables) }
        }
        if (value is Map<*, *>) {
            val result = LinkedHashMap<String, Any?>()
            value.forEach { (key, item) ->
                result[key.toString()] = resolve(item, variables)
            }
            return result
        }
        if (value is Iterable<*>) {
            return value.map { resolve(it, variables) }
        }
        if (value is Array<*>) {
            return value.map { resolve(it, variables) }
        }
        return value
    }

    fun resolveString(value: Any?, variables: Map<String, Any?>): String? {
        val resolved = resolve(value, variables) ?: return null
        return stringify(resolved)
    }

    fun resolveToolArgs(args: Map<String, Any?>, variables: Map<String, Any?>): Map<String, String> {
        val result = LinkedHashMap<String, String>()
        for ((key, raw) in args) {
            val value = resolve(raw, variables)
            if (value == null || value === JSONObject.NULL) continue
            result[key] = when (value) {
                is String -> value
                is Boolean -> value.toString()
                is Number -> numberString(value)
                is Map<*, *>, is Iterable<*>, is Array<*>, is JSONObject, is JSONArray ->
                    CodexJson.wrap(value).toString()
                else -> value.toString()
            }
        }
        return result
    }

    fun lookup(path: String, variables: Map<String, Any?>): Any? {
        if (path.isBlank()) throw WorkflowExpressionException("Empty workflow variable reference")
        if (variables.containsKey(path)) return normalize(variables[path])
        val parts = path.split('.')
        var current: Any? = variables[parts.first()]
            ?: throw WorkflowExpressionException("Unresolved workflow variable: $path")
        current = normalize(current)
        for (index in 1 until parts.size) {
            val key = parts[index]
            current = when (current) {
                is Map<*, *> -> {
                    if (!current.containsKey(key)) {
                        throw WorkflowExpressionException("Unresolved workflow variable: $path")
                    }
                    normalize(current[key])
                }
                is JSONObject -> {
                    if (!current.has(key) || current.isNull(key)) {
                        throw WorkflowExpressionException("Unresolved workflow variable: $path")
                    }
                    normalize(current.opt(key))
                }
                is List<*> -> {
                    val listIndex = key.toIntOrNull()
                        ?: throw WorkflowExpressionException("Cannot index workflow list with '$key' in $path")
                    if (listIndex !in current.indices) {
                        throw WorkflowExpressionException("Workflow list index out of range in $path")
                    }
                    normalize(current[listIndex])
                }
                is JSONArray -> {
                    val listIndex = key.toIntOrNull()
                        ?: throw WorkflowExpressionException("Cannot index workflow list with '$key' in $path")
                    if (listIndex !in 0 until current.length()) {
                        throw WorkflowExpressionException("Workflow list index out of range in $path")
                    }
                    normalize(current.opt(listIndex))
                }
                else -> throw WorkflowExpressionException("Cannot read '$key' from non-container value in $path")
            }
        }
        return current
    }

    fun stringify(value: Any?): String = when (value) {
        null, JSONObject.NULL -> ""
        is String -> value
        is Boolean -> value.toString()
        is Number -> numberString(value)
        is Map<*, *>, is Iterable<*>, is Array<*>, is JSONObject, is JSONArray ->
            CodexJson.wrap(value).toString()
        else -> value.toString()
    }

    fun truthy(value: Any?): Boolean = when (value) {
        null, JSONObject.NULL -> false
        is Boolean -> value
        is Number -> value.toDouble() != 0.0
        is String -> value.isNotEmpty() && !value.equals("false", ignoreCase = true) && !value.equals("null", ignoreCase = true)
        is Collection<*> -> value.isNotEmpty()
        is Map<*, *> -> value.isNotEmpty()
        is JSONArray -> value.length() > 0
        is JSONObject -> value.length() > 0
        else -> true
    }

    fun equal(left: Any?, right: Any?): Boolean {
        val a = normalize(left)
        val b = normalize(right)
        if (a == null && b == null) return true
        if (a == null || b == null) return false
        if (a is Number && b is Number) return a.toDouble() == b.toDouble()
        if (a is Boolean || b is Boolean) {
            return a.toString().equals(b.toString(), ignoreCase = true)
        }
        if (a is Number || b is Number) {
            val leftNumber = a.toString().toDoubleOrNull()
            val rightNumber = b.toString().toDoubleOrNull()
            if (leftNumber != null && rightNumber != null) return leftNumber == rightNumber
        }
        if (a is Map<*, *> || b is Map<*, *> || a is List<*> || b is List<*>) {
            return CodexJson.wrap(a).toString() == CodexJson.wrap(b).toString()
        }
        return a.toString() == b.toString()
    }

    fun compareNumbers(left: Any?, right: Any?): Int? {
        val a = normalize(left)?.let { if (it is Number) it.toDouble() else it.toString().toDoubleOrNull() }
            ?: return null
        val b = normalize(right)?.let { if (it is Number) it.toDouble() else it.toString().toDoubleOrNull() }
            ?: return null
        return a.compareTo(b)
    }

    private fun normalize(value: Any?): Any? = when (value) {
        null, JSONObject.NULL -> null
        is JSONObject -> CodexJson.toMap(value)
        is JSONArray -> (0 until value.length()).map { normalize(value.opt(it)) }
        else -> value
    }

    private fun numberString(value: Number): String {
        if (value is Int || value is Long || value is Short || value is Byte) return value.toString()
        val double = value.toDouble()
        return if (double.isFinite() && double == double.toLong().toDouble()) double.toLong().toString() else double.toString()
    }
}
