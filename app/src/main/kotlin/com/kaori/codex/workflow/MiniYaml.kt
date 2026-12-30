package com.kaori.codex.workflow

import org.json.JSONArray
import org.json.JSONObject

/** Small dependency-free YAML subset parser/emitter for declarative workflow definitions. */
object MiniYaml {
    fun parse(text: String): Any? {
        val lines = preprocess(text)
        if (lines.isEmpty()) return JSONObject()
        val (value, position) = parseNode(lines, 0, lines[0].indent)
        if (position < lines.size) {
            throw IllegalArgumentException(
                "Unexpected YAML indentation at line ${lines[position].number}: ${lines[position].text}",
            )
        }
        return value
    }

    fun parseObject(text: String): JSONObject {
        val value = parse(text)
        return value as? JSONObject
            ?: throw IllegalArgumentException("Workflow definition root must be a mapping")
    }

    fun emit(value: Any?): String {
        val builder = StringBuilder()
        emitValue(builder, value, 0)
        return builder.toString().trimEnd() + "\n"
    }

    private data class Line(val indent: Int, val text: String, val number: Int)

    private fun preprocess(text: String): List<Line> {
        val result = ArrayList<Line>()
        val rawLines = text.replace("\r\n", "\n").replace('\r', '\n').split('\n')
        for ((index, raw) in rawLines.withIndex()) {
            if (raw.any { it == '\t' } && raw.takeWhile { it == ' ' || it == '\t' }.contains('\t')) {
                throw IllegalArgumentException("Tabs are not supported for YAML indentation at line ${index + 1}")
            }
            var line = stripComment(raw)
            if (line.isBlank()) continue
            line = line.trimEnd()
            val trimmed = line.trim()
            if (trimmed == "---" || trimmed == "...") continue
            val indent = line.length - line.trimStart().length
            result += Line(indent, line.substring(indent), index + 1)
        }
        return result
    }

    private fun stripComment(line: String): String {
        var quote: Char? = null
        var escaped = false
        var i = 0
        while (i < line.length) {
            val c = line[i]
            if (quote != null) {
                if (escaped) {
                    escaped = false
                } else if (c == '\\' && quote == '"') {
                    escaped = true
                } else if (c == quote) {
                    quote = null
                }
            } else {
                when (c) {
                    '\'', '"' -> quote = c
                    '#' -> if (i == 0 || line[i - 1].isWhitespace()) return line.substring(0, i)
                }
            }
            i++
        }
        return line
    }

    private fun parseNode(lines: List<Line>, start: Int, indent: Int): Pair<Any?, Int> {
        if (start >= lines.size) return Pair(null, start)
        if (lines[start].indent != indent) {
            throw IllegalArgumentException(
                "Unexpected YAML indentation at line ${lines[start].number}: ${lines[start].text}",
            )
        }
        return if (isListItem(lines[start].text)) {
            parseList(lines, start, indent)
        } else {
            parseMap(lines, start, indent)
        }
    }

    private fun isListItem(text: String): Boolean =
        text == "-" || text.startsWith("- ")

    private fun parseMap(lines: List<Line>, start: Int, indent: Int): Pair<JSONObject, Int> {
        val map = JSONObject()
        var position = start
        while (position < lines.size) {
            val line = lines[position]
            if (line.indent < indent) break
            if (line.indent > indent) {
                throw IllegalArgumentException(
                    "Unexpected YAML indentation at line ${line.number}: ${line.text}",
                )
            }
            if (isListItem(line.text)) break
            val pair = splitKeyValue(line.text)
                ?: throw IllegalArgumentException("Expected key: value at line ${line.number}: ${line.text}")
            val (key, rawValue) = pair
            position++
            if (rawValue.isEmpty()) {
                if (position < lines.size && lines[position].indent > indent) {
                    val (child, newPosition) = parseNode(lines, position, lines[position].indent)
                    map.put(key, child ?: JSONObject.NULL)
                    position = newPosition
                } else {
                    map.put(key, JSONObject.NULL)
                }
            } else if (rawValue == "|" || rawValue == ">") {
                val folded = rawValue == ">"
                val collected = ArrayList<String>()
                var childIndent: Int? = null
                while (position < lines.size && lines[position].indent > indent) {
                    val child = lines[position]
                    if (childIndent == null) childIndent = child.indent
                    val prefixSpaces = maxOf(0, child.indent - childIndent!!)
                    collected += " ".repeat(prefixSpaces) + child.text
                    position++
                }
                map.put(key, if (folded) collected.joinToString(" ") else collected.joinToString("\n"))
            } else {
                map.put(key, parseScalar(rawValue))
                if (position < lines.size && lines[position].indent > indent) {
                    throw IllegalArgumentException(
                        "Unexpected nested block after scalar at line ${lines[position].number}",
                    )
                }
            }
        }
        return Pair(map, position)
    }

    private fun parseList(lines: List<Line>, start: Int, indent: Int): Pair<JSONArray, Int> {
        val list = JSONArray()
        var position = start
        while (position < lines.size) {
            val line = lines[position]
            if (line.indent != indent || !isListItem(line.text)) break
            val rest = if (line.text == "-") "" else line.text.substring(1).trimStart()
            if (rest.isEmpty()) {
                position++
                if (position < lines.size && lines[position].indent > indent) {
                    val (child, newPosition) = parseNode(lines, position, lines[position].indent)
                    list.put(child ?: JSONObject.NULL)
                    position = newPosition
                } else {
                    list.put(JSONObject.NULL)
                }
            } else if (splitKeyValue(rest) != null) {
                val slice = ArrayList<Line>()
                slice += Line(indent + 2, rest, line.number)
                var next = position + 1
                while (next < lines.size && lines[next].indent > indent) {
                    slice += lines[next]
                    next++
                }
                val (item, consumed) = parseMap(slice, 0, indent + 2)
                if (consumed < slice.size) {
                    throw IllegalArgumentException(
                        "Unexpected YAML indentation in list item at line ${slice[consumed].number}",
                    )
                }
                list.put(item)
                position = next
            } else {
                list.put(parseScalar(rest))
                position++
                if (position < lines.size && lines[position].indent > indent) {
                    throw IllegalArgumentException(
                        "Unexpected nested block after scalar list item at line ${lines[position].number}",
                    )
                }
            }
        }
        return Pair(list, position)
    }

    private fun splitKeyValue(text: String): Pair<String, String>? {
        var quote: Char? = null
        var escaped = false
        var depth = 0
        var i = 0
        while (i < text.length) {
            val c = text[i]
            if (quote != null) {
                if (escaped) escaped = false
                else if (c == '\\' && quote == '"') escaped = true
                else if (c == quote) quote = null
            } else {
                when (c) {
                    '\'', '"' -> quote = c
                    '[', '{' -> depth++
                    ']', '}' -> depth = maxOf(0, depth - 1)
                    ':' -> if (depth == 0 && (i + 1 >= text.length || text[i + 1].isWhitespace())) {
                        val key = text.substring(0, i).trim()
                        if (key.isEmpty()) return null
                        return Pair(unquoteKey(key), text.substring(i + 1).trimStart())
                    }
                }
            }
            i++
        }
        return null
    }

    private fun unquoteKey(key: String): String {
        if (key.length >= 2 && ((key.startsWith('"') && key.endsWith('"')) ||
                (key.startsWith('\'') && key.endsWith('\'')))
        ) {
            return parseQuoted(key).toString()
        }
        return key
    }

    private fun parseScalar(raw: String): Any {
        val text = raw.trim()
        if (text.isEmpty()) return ""
        if (text.startsWith('[') && text.endsWith(']')) {
            val inner = text.substring(1, text.length - 1).trim()
            val array = JSONArray()
            if (inner.isNotEmpty()) {
                splitFlow(inner).forEach { item -> array.put(parseScalar(item)) }
            }
            return array
        }
        if (text.startsWith('{') && text.endsWith('}')) {
            val inner = text.substring(1, text.length - 1).trim()
            val obj = JSONObject()
            if (inner.isNotEmpty()) {
                splitFlow(inner).forEach { item ->
                    val pair = splitKeyValue(item.trim())
                        ?: throw IllegalArgumentException("Invalid YAML flow mapping entry: $item")
                    obj.put(pair.first, parseScalar(pair.second))
                }
            }
            return obj
        }
        if (text.startsWith('"') || text.startsWith('\'')) {
            return parseQuoted(text) ?: throw IllegalArgumentException("Unterminated YAML string: $text")
        }
        return when (text.lowercase()) {
            "null", "~" -> JSONObject.NULL
            "true", "yes", "on" -> true
            "false", "no", "off" -> false
            else -> {
                if (Regex("[-+]?\\d+").matches(text)) {
                    text.toLongOrNull() ?: text
                } else if (Regex("[-+]?(\\d+\\.\\d*|\\.\\d+)([eE][-+]?\\d+)?").matches(text)) {
                    text.toDoubleOrNull() ?: text
                } else {
                    text
                }
            }
        }
    }

    private fun parseQuoted(text: String): String? {
        val quote = text[0]
        if (text.length < 2) return null
        val builder = StringBuilder()
        var i = 1
        while (i < text.length) {
            val c = text[i]
            if (quote == '\'' && c == '\'' && i + 1 < text.length && text[i + 1] == '\'') {
                builder.append('\'')
                i += 2
                continue
            }
            if (c == quote) {
                if (i != text.length - 1) throw IllegalArgumentException("Trailing content after quoted string: $text")
                return builder.toString()
            }
            if (quote == '"' && c == '\\' && i + 1 < text.length) {
                i++
                when (val escaped = text[i]) {
                    'n' -> builder.append('\n')
                    'r' -> builder.append('\r')
                    't' -> builder.append('\t')
                    '"' -> builder.append('"')
                    '\\' -> builder.append('\\')
                    '/' -> builder.append('/')
                    'u' -> {
                        if (i + 4 < text.length) {
                            val hex = text.substring(i + 1, i + 5)
                            hex.toIntOrNull(16)?.let { builder.append(it.toChar()) }
                            i += 4
                        }
                    }
                    else -> builder.append(escaped)
                }
                i++
                continue
            }
            builder.append(c)
            i++
        }
        return null
    }

    private fun splitFlow(text: String): List<String> {
        val parts = ArrayList<String>()
        val current = StringBuilder()
        var quote: Char? = null
        var escaped = false
        var depth = 0
        for (c in text) {
            if (quote != null) {
                current.append(c)
                if (escaped) escaped = false
                else if (c == '\\' && quote == '"') escaped = true
                else if (c == quote) quote = null
                continue
            }
            when (c) {
                '\'', '"' -> {
                    quote = c
                    current.append(c)
                }
                '[', '{', '(' -> {
                    depth++
                    current.append(c)
                }
                ']', '}', ')' -> {
                    depth = maxOf(0, depth - 1)
                    current.append(c)
                }
                ',' -> if (depth == 0) {
                    parts += current.toString().trim()
                    current.setLength(0)
                } else {
                    current.append(c)
                }
                else -> current.append(c)
            }
        }
        if (current.isNotEmpty() || text.isNotEmpty()) parts += current.toString().trim()
        return parts.filter { it.isNotEmpty() }
    }

    // --- emitter -----------------------------------------------------------

    private fun emitValue(builder: StringBuilder, value: Any?, indent: Int) {
        when (value) {
            is JSONObject -> emitObject(builder, value, indent)
            is JSONArray -> emitArray(builder, value, indent)
            else -> builder.append(emitScalar(unwrap(value)))
        }
    }

    private fun emitObject(builder: StringBuilder, obj: JSONObject, indent: Int) {
        val keys = obj.keys()
        var any = false
        while (keys.hasNext()) {
            val key = keys.next()
            any = true
            val value = unwrap(obj.opt(key))
            val prefix = " ".repeat(indent)
            when (value) {
                is JSONObject, is JSONArray -> {
                    val isEmptyContainer = (value is JSONObject && value.length() == 0) ||
                        (value is JSONArray && value.length() == 0)
                    if (isEmptyContainer) {
                        builder.append(prefix).append(emitKey(key)).append(": ")
                            .append(if (value is JSONObject) "{}" else "[]").append('\n')
                    } else {
                        builder.append(prefix).append(emitKey(key)).append(":\n")
                        emitValue(builder, value, indent + 2)
                    }
                }
                else -> builder.append(prefix).append(emitKey(key)).append(": ")
                    .append(emitScalar(value)).append('\n')
            }
        }
        if (!any && indent == 0) builder.append("{}\n")
    }

    private fun emitArray(builder: StringBuilder, array: JSONArray, indent: Int) {
        val prefix = " ".repeat(indent)
        for (index in 0 until array.length()) {
            val item = unwrap(array.opt(index))
            when (item) {
                is JSONObject, is JSONArray -> {
                    val isEmptyContainer = (item is JSONObject && item.length() == 0) ||
                        (item is JSONArray && item.length() == 0)
                    if (isEmptyContainer) {
                        builder.append(prefix).append("- ")
                            .append(if (item is JSONObject) "{}" else "[]").append('\n')
                    } else {
                        builder.append(prefix).append("-\n")
                        emitValue(builder, item, indent + 2)
                    }
                }
                else -> builder.append(prefix).append("- ").append(emitScalar(item)).append('\n')
            }
        }
    }

    private fun emitKey(key: String): String = emitScalar(key)

    private fun unwrap(value: Any?): Any? = if (value === JSONObject.NULL) null else value

    private fun emitScalar(value: Any?): String = when (value) {
        null -> "null"
        is Boolean, is Int, is Long, is Double, is Float -> value.toString()
        is JSONObject -> value.toString()
        is JSONArray -> value.toString()
        else -> {
            val text = value.toString()
            val needsQuotes = text.isEmpty() ||
                text != text.trim() ||
                text.contains('\n') || text.contains('\r') ||
                text.contains(": ") || text.endsWith(":") ||
                text.contains(" #") || text.startsWith("#") ||
                text.startsWith("- ") || text == "-" || text.startsWith("[") ||
                text.startsWith("{") || text.startsWith("&") || text.startsWith("*") ||
                text.startsWith("!") || text.startsWith("|") || text.startsWith(">") ||
                text.startsWith("@") || text.startsWith("`") ||
                text.lowercase() in setOf("true", "false", "null", "~", "yes", "no", "on", "off") ||
                Regex("[-+]?\\d+(\\.\\d+)?").matches(text)
            if (needsQuotes) {
                "\"" + text.replace("\\", "\\\\").replace("\"", "\\\"")
                    .replace("\n", "\\n").replace("\r", "\\r").replace("\t", "\\t") + "\""
            } else {
                text
            }
        }
    }
}
