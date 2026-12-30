package com.kaori.codex.ui

import org.json.JSONObject

/** Parsed selector expression independent of Android classes. */
fun interface SelectorExpr {
    fun matches(context: SelectorContext): Boolean
}

data class SelectorContext(val snapshot: UiSnapshot, val node: UiNode)

/** A parsed selector plus top-level candidate disambiguation options. */
class UiSelector(
    val expression: SelectorExpr?,
    val candidateIndex: Int? = null,
    val includeInvisible: Boolean = false,
    val hasCondition: Boolean = true,
) {
    fun matches(snapshot: UiSnapshot, node: UiNode): Boolean {
        if (!includeInvisible && !snapshot.isUsable(node)) return false
        return expression?.matches(SelectorContext(snapshot, node)) ?: true
    }

    fun select(snapshot: UiSnapshot, maxResults: Int = 600): List<UiNode> {
        val result = ArrayList<UiNode>()
        for (node in snapshot.nodes) {
            if (result.size >= maxResults) break
            if (matches(snapshot, node)) result += node
        }
        return result
    }
}

/** Parses legacy flat selectors, structured JSON selectors and an XPath-like subset. */
object CodexSelector {
    private val SELECTOR_KEYS = setOf(
        "text", "description", "resource", "className",
        "textRegex", "descriptionRegex", "resourceRegex", "classNameRegex",
        "package", "bounds", "ref",
        "parent", "child", "ancestor", "descendant", "sibling",
        "clickable", "editable", "enabled", "checked", "selected", "focused", "scrollable",
    )

    fun hasSelector(args: Map<String, String>): Boolean =
        SELECTOR_KEYS.any { key -> !args[key].isNullOrBlank() } ||
            !args["selector"].isNullOrBlank()

    fun parse(args: Map<String, String>): UiSelector {
        val includeInvisible = args["includeInvisible"]?.equals("true", ignoreCase = true) == true
        val candidateIndex = args["index"]?.takeIf { it.isNotBlank() }?.let {
            it.toIntOrNull() ?: throw IllegalArgumentException("index must be an integer")
        }
        val expressions = ArrayList<SelectorExpr>()
        val rawStructured = args["selector"]?.takeIf { it.isNotBlank() }
        if (rawStructured != null) {
            val trimmed = rawStructured.trim()
            val parsed = if (trimmed.startsWith("/") || trimmed.startsWith("(/")) {
                parseXPath(trimmed)
            } else if (trimmed.startsWith("{")) {
                parseJson(JSONObject(trimmed))
            } else {
                throw IllegalArgumentException(
                    "selector must be an XPath expression starting with / or a JSON object",
                )
            }
            expressions += parsed
        }
        legacyExpressions(args)?.let { expressions += it }
        val expression = when (expressions.size) {
            0 -> null
            1 -> expressions.single()
            else -> combineAnd(expressions)
        }
        return UiSelector(
            expression = expression,
            candidateIndex = candidateIndex,
            includeInvisible = includeInvisible,
            hasCondition = expression != null,
        )
    }

    private fun legacyExpressions(args: Map<String, String>): SelectorExpr? {
        val matchMode = args["matchMode"]?.lowercase()
        val fuzzy = args["fuzzy"]?.equals("true", ignoreCase = true) == true
        val defaultMode = when {
            matchMode != null -> matchMode
            fuzzy -> "fuzzy"
            else -> "exact"
        }
        val caseSensitiveDefault = args["caseSensitive"]?.lowercase()?.toBooleanStrictOrNull()
            ?: (defaultMode == "exact" || defaultMode == "regex")
        fun textCondition(field: String, expected: String?): SelectorExpr? {
            if (expected.isNullOrBlank()) return null
            return SelectorExpr { ctx ->
                val value = fieldValue(ctx.node, field)
                matchValue(value, expected, defaultMode, caseSensitiveDefault)
            }
        }
        val basic = ArrayList<SelectorExpr>()
        textCondition("text", args["text"])?.let { basic += it }
        textCondition("description", args["description"])?.let { basic += it }
        textCondition("resource", args["resource"])?.let { basic += it }
        textCondition("className", args["className"])?.let { basic += it }
        val extra = ArrayList<SelectorExpr>()
        regexCondition("text", args["textRegex"])?.let { extra += it }
        regexCondition("description", args["descriptionRegex"])?.let { extra += it }
        regexCondition("resource", args["resourceRegex"])?.let { extra += it }
        regexCondition("className", args["classNameRegex"])?.let { extra += it }
        args["package"]?.takeIf { it.isNotBlank() }?.let { expected ->
            extra += SelectorExpr { ctx -> ctx.node.packageName == expected }
        }
        args["ref"]?.takeIf { it.isNotBlank() }?.let { expected ->
            extra += SelectorExpr { ctx -> ctx.node.ref == expected }
        }
        args["bounds"]?.takeIf { it.isNotBlank() }?.let { raw ->
            extra += boundsExpression(JSONObject(raw))
        }
        booleanStateArgs(args)?.let { extra += it }
        relativeArgs(args)?.let { extra += it }
        val all = ArrayList<SelectorExpr>()
        if (basic.isNotEmpty()) {
            all += if (args["mode"]?.equals("or", ignoreCase = true) == true) {
                combineOr(basic)
            } else {
                combineAnd(basic)
            }
        }
        all += extra
        return when (all.size) {
            0 -> null
            1 -> all.single()
            else -> combineAnd(all)
        }
    }

    private fun fieldValue(node: UiNode, field: String): String? = when (field) {
        "text" -> node.text
        "description" -> node.description
        "resource" -> node.resource
        "className" -> node.className
        else -> null
    }

    private fun regexCondition(field: String, raw: String?): SelectorExpr? {
        if (raw.isNullOrBlank()) return null
        val regex = regexOrThrow(raw, field)
        return SelectorExpr { ctx ->
            val value = fieldValue(ctx.node, field)
            value != null && regex.containsMatchIn(value)
        }
    }

    fun matchValue(
        value: String?,
        expected: String,
        mode: String,
        caseSensitive: Boolean,
    ): Boolean {
        if (value == null) return false
        return when (mode.lowercase()) {
            "exact" -> if (caseSensitive) value == expected else value.equals(expected, ignoreCase = true)
            "contains" -> if (caseSensitive) value.contains(expected) else value.contains(expected, ignoreCase = true)
            "fuzzy", "fuzzy_contains" -> value.contains(expected, ignoreCase = true)
            "prefix", "starts", "startswith" ->
                if (caseSensitive) value.startsWith(expected) else value.startsWith(expected, ignoreCase = true)
            "suffix", "ends", "endswith" ->
                if (caseSensitive) value.endsWith(expected) else value.endsWith(expected, ignoreCase = true)
            "regex" -> regexOrThrow(expected, "selector").containsMatchIn(value)
            else -> throw IllegalArgumentException("Unsupported matchMode: $mode")
        }
    }

    private fun regexOrThrow(pattern: String, name: String): Regex = try {
        Regex(pattern)
    } catch (exception: Exception) {
        throw IllegalArgumentException("Invalid $name regular expression: ${exception.message}")
    }

    private fun booleanStateArgs(args: Map<String, String>): SelectorExpr? {
        val checks = ArrayList<SelectorExpr>()
        fun add(name: String, value: (UiNode) -> Boolean) {
            val expected = args[name]?.takeIf { it.isNotBlank() }?.lowercase()?.toBooleanStrictOrNull()
                ?: if (!args[name].isNullOrBlank()) {
                    throw IllegalArgumentException("$name must be true or false")
                } else {
                    null
                }
            if (expected != null) checks += SelectorExpr { ctx -> value(ctx.node) == expected }
        }
        add("clickable") { it.clickable }
        add("editable") { it.editable }
        add("enabled") { it.enabled }
        add("checked") { it.checked }
        add("selected") { it.selected }
        add("focused") { it.focused }
        add("scrollable") { it.scrollable }
        return if (checks.isEmpty()) null else if (checks.size == 1) checks.single() else combineAnd(checks)
    }

    private fun relativeArgs(args: Map<String, String>): SelectorExpr? {
        val checks = ArrayList<SelectorExpr>()
        for (key in listOf("parent", "child", "ancestor", "descendant", "sibling")) {
            val raw = args[key]?.takeIf { it.isNotBlank() } ?: continue
            checks += relativeExpression(key, raw)
        }
        return when (checks.size) {
            0 -> null
            1 -> checks.single()
            else -> combineAnd(checks)
        }
    }

    private fun relativeExpression(relation: String, raw: String): SelectorExpr {
        val nested = if (raw.trim().startsWith("{")) {
            parseJson(JSONObject(raw))
        } else {
            labelShorthand(raw)
        }
        return SelectorExpr { ctx ->
            val snapshot = ctx.snapshot
            val node = ctx.node
            val targets = when (relation) {
                "parent" -> listOfNotNull(node.parentIndex?.let(snapshot::nodeByIndex))
                "child" -> snapshot.childrenOf(node)
                "ancestor" -> snapshot.ancestorsOf(node)
                "descendant" -> snapshot.descendantsOf(node)
                "sibling" -> snapshot.siblingsOf(node)
                else -> emptyList()
            }
            targets.any { target -> nested.matches(SelectorContext(snapshot, target)) }
        }
    }

    private fun boundsExpression(bounds: JSONObject): SelectorExpr {
        val target = UiBounds.fromJson(bounds)
        val mode = bounds.optString("mode", "equal").lowercase()
        return SelectorExpr { ctx ->
            when (mode) {
                "intersects" -> ctx.node.bounds.intersects(target)
                "contains" -> ctx.node.bounds.contains(target)
                "within" -> target.contains(ctx.node.bounds)
                else -> ctx.node.bounds == target
            }
        }
    }

    private fun labelShorthand(label: String): SelectorExpr = SelectorExpr { ctx ->
        val node = ctx.node
        val values = listOf(node.text, node.description, node.resource, node.className, node.ref)
        values.any { it != null && (it.equals(label, ignoreCase = true) || it.contains(label, ignoreCase = true)) }
    }

    private fun combineAnd(parts: List<SelectorExpr>): SelectorExpr =
        SelectorExpr { ctx -> parts.all { it.matches(ctx) } }

    private fun combineOr(parts: List<SelectorExpr>): SelectorExpr =
        SelectorExpr { ctx -> parts.any { it.matches(ctx) } }

    private fun combineNot(part: SelectorExpr): SelectorExpr =
        SelectorExpr { ctx -> !part.matches(ctx) }

    /** Parses the structured JSON selector dialect. */
    fun parseJson(json: JSONObject): SelectorExpr {
        val parts = ArrayList<SelectorExpr>()
        json.optJSONArray("and")?.let { array ->
            val children = (0 until array.length()).map { index ->
                val obj = array.optJSONObject(index)
                    ?: throw IllegalArgumentException("selector.and[$index] must be an object")
                parseJson(obj)
            }
            if (children.isNotEmpty()) parts += combineAnd(children)
        }
        json.optJSONArray("or")?.let { array ->
            val children = (0 until array.length()).map { index ->
                val obj = array.optJSONObject(index)
                    ?: throw IllegalArgumentException("selector.or[$index] must be an object")
                parseJson(obj)
            }
            if (children.isNotEmpty()) parts += combineOr(children)
        }
        json.opt("not")?.let { raw ->
            val obj = raw as? JSONObject
                ?: throw IllegalArgumentException("selector.not must be an object")
            parts += combineNot(parseJson(obj))
        }
        for (field in listOf("text", "description", "resource", "className")) {
            if (!json.has(field) || json.isNull(field)) continue
            val raw = json.opt(field)
            parts += when (raw) {
                is String -> textMatcher(field, raw, "exact", caseSensitive = true)
                is JSONObject -> structuredTextMatcher(field, raw)
                is Number, is Boolean -> textMatcher(field, raw.toString(), "exact", caseSensitive = true)
                else -> throw IllegalArgumentException("selector.$field has unsupported type")
            }
        }
        for (field in listOf("textRegex", "descriptionRegex", "resourceRegex", "classNameRegex")) {
            val raw = json.optString(field).takeIf { it.isNotBlank() } ?: continue
            val targetField = field.removeSuffix("Regex")
            val regex = regexOrThrow(raw, field)
            parts += SelectorExpr { ctx ->
                val value = fieldValue(ctx.node, targetField)
                value != null && regex.containsMatchIn(value)
            }
        }
        json.optString("package").takeIf { it.isNotBlank() }?.let { expected ->
            parts += SelectorExpr { ctx -> ctx.node.packageName == expected }
        }
        json.optString("ref").takeIf { it.isNotBlank() }?.let { expected ->
            parts += SelectorExpr { ctx -> ctx.node.ref == expected }
        }
        if (json.has("index") && !json.isNull("index")) {
            val expected = json.optInt("index", -1)
            parts += SelectorExpr { ctx -> ctx.node.index == expected }
        }
        json.optJSONObject("bounds")?.let { parts += boundsExpression(it) }
        for (flag in listOf("clickable", "editable", "enabled", "checked", "selected", "focused", "scrollable", "visible")) {
            if (!json.has(flag) || json.isNull(flag)) continue
            val expected = json.optBoolean(flag)
            parts += SelectorExpr { ctx ->
                when (flag) {
                    "clickable" -> ctx.node.clickable == expected
                    "editable" -> ctx.node.editable == expected
                    "enabled" -> ctx.node.enabled == expected
                    "checked" -> ctx.node.checked == expected
                    "selected" -> ctx.node.selected == expected
                    "focused" -> ctx.node.focused == expected
                    "scrollable" -> ctx.node.scrollable == expected
                    else -> ctx.node.visible == expected
                }
            }
        }
        for (relation in listOf("parent", "child", "ancestor", "descendant", "sibling")) {
            if (!json.has(relation) || json.isNull(relation)) continue
            val raw = json.opt(relation)
            val nested = when (raw) {
                is JSONObject -> parseJson(raw)
                is String -> labelShorthand(raw)
                else -> throw IllegalArgumentException("selector.$relation must be an object or string")
            }
            parts += SelectorExpr { ctx ->
                val snapshot = ctx.snapshot
                val node = ctx.node
                val targets = when (relation) {
                    "parent" -> listOfNotNull(node.parentIndex?.let(snapshot::nodeByIndex))
                    "child" -> snapshot.childrenOf(node)
                    "ancestor" -> snapshot.ancestorsOf(node)
                    "descendant" -> snapshot.descendantsOf(node)
                    else -> snapshot.siblingsOf(node)
                }
                targets.any { target -> nested.matches(SelectorContext(snapshot, target)) }
            }
        }
        return when (parts.size) {
            0 -> SelectorExpr { true }
            1 -> parts.single()
            else -> combineAnd(parts)
        }
    }

    private fun structuredTextMatcher(field: String, spec: JSONObject): SelectorExpr {
        val ignoreCase = when {
            spec.has("caseSensitive") -> !spec.optBoolean("caseSensitive", true)
            spec.has("ignoreCase") -> spec.optBoolean("ignoreCase", false)
            else -> false
        }
        val caseSensitive = !ignoreCase
        val matchers = ArrayList<SelectorExpr>()
        fun add(rawValue: Any?, mode: String) {
            if (rawValue == null || rawValue === JSONObject.NULL) return
            if (rawValue !is String && rawValue !is Number && rawValue !is Boolean) {
                throw IllegalArgumentException("selector.$field.$mode must be a string or number")
            }
            matchers += textMatcher(field, rawValue.toString(), mode, caseSensitive)
        }
        for (key in listOf("equals", "exact", "is")) add(spec.opt(key), "exact")
        add(spec.opt("contains"), "contains")
        add(spec.opt("fuzzy"), "fuzzy")
        add(spec.opt("prefix"), "prefix")
        add(spec.opt("starts"), "prefix")
        add(spec.opt("suffix"), "suffix")
        add(spec.opt("ends"), "suffix")
        val regex = (spec.opt("regex") ?: spec.opt("matches") ?: spec.opt("pattern")) as? String
        if (regex != null) {
            val compiled = regexOrThrow(regex, "selector.$field")
            matchers += SelectorExpr { ctx ->
                val value = fieldValue(ctx.node, field)
                value != null && compiled.containsMatchIn(value)
            }
        }
        if (matchers.isEmpty()) {
            throw IllegalArgumentException("selector.$field has no supported match operator")
        }
        return combineAnd(matchers)
    }

    private fun textMatcher(field: String, expected: String, mode: String, caseSensitive: Boolean): SelectorExpr =
        SelectorExpr { ctx ->
            val value = fieldValue(ctx.node, field)
            matchValue(value, expected, mode, caseSensitive)
        }

    // --- XPath subset -------------------------------------------------------

    private sealed interface PathStep {
        data class Axis(val descendant: Boolean, val tag: String, val predicates: List<XPathPredicate>) : PathStep
    }

    private sealed interface XPathPredicate {
        data class Comparison(
            val left: XPathOperand,
            val operator: String,
            val right: XPathOperand,
        ) : XPathPredicate

        data class FunctionCall(
            val name: String,
            val arguments: List<XPathOperand>,
        ) : XPathPredicate

        data class Not(val inner: XPathPredicate) : XPathPredicate
        data class And(val parts: List<XPathPredicate>) : XPathPredicate
        data class Or(val parts: List<XPathPredicate>) : XPathPredicate
        data class Position(val oneBased: Int) : XPathPredicate
        data class BooleanLiteral(val value: Boolean) : XPathPredicate
        data class Existence(val attribute: String) : XPathPredicate
    }

    private sealed interface XPathOperand {
        data class Attribute(val name: String) : XPathOperand
        data class TextNode(val name: String) : XPathOperand
        data class Literal(val value: String) : XPathOperand
        data class NumberLiteral(val value: Double) : XPathOperand
    }

    /** Parses and evaluates an XPath subset against the snapshot tree. */
    fun parseXPath(expression: String): SelectorExpr {
        val steps = parseXPathSteps(expression)
        return SelectorExpr { ctx ->
            val snapshot = ctx.snapshot
            val matches = evaluateXPath(snapshot, steps)
            matches.any { it.index == ctx.node.index }
        }
    }

    private fun parseXPathSteps(expression: String): List<PathStep> {
        val text = expression.trim()
        require(text.startsWith("/")) { "XPath must start with / or //" }
        val steps = ArrayList<PathStep>()
        var position = 0
        while (position < text.length) {
            var descendant = false
            if (text.startsWith("//", position)) {
                descendant = true
                position += 2
            } else if (text[position] == '/') {
                position += 1
            } else {
                throw IllegalArgumentException("Invalid XPath near: ${text.substring(position)}")
            }
            if (position >= text.length) break
            val tagStart = position
            while (position < text.length && text[position] != '[' && text[position] != '/') position++
            val tag = text.substring(tagStart, position).trim()
            if (tag.isEmpty()) throw IllegalArgumentException("XPath step is missing a node name")
            val predicates = ArrayList<XPathPredicate>()
            while (position < text.length && text[position] == '[') {
                val end = findMatchingBracket(text, position)
                val predicateText = text.substring(position + 1, end)
                predicates += parsePredicate(predicateText)
                position = end + 1
            }
            steps += PathStep.Axis(descendant, tag, predicates)
        }
        require(steps.isNotEmpty()) { "XPath expression has no steps" }
        return steps
    }

    private fun findMatchingBracket(text: String, start: Int): Int {
        var depth = 0
        var quote: Char? = null
        var i = start
        while (i < text.length) {
            val c = text[i]
            if (quote != null) {
                if (c == quote && text.getOrNull(i - 1) != '\\') quote = null
            } else {
                when (c) {
                    '\'', '"' -> quote = c
                    '[' -> depth++
                    ']' -> {
                        depth--
                        if (depth == 0) return i
                    }
                }
            }
            i++
        }
        throw IllegalArgumentException("Unclosed XPath predicate bracket")
    }

    private class PredicateParser(private val text: String) {
        private var position = 0

        fun parse(): XPathPredicate {
            val result = parseOr()
            skipWhitespace()
            if (position != text.length) {
                throw IllegalArgumentException("Unexpected XPath predicate text near: ${text.substring(position)}")
            }
            return result
        }

        private fun parseOr(): XPathPredicate {
            val parts = ArrayList<XPathPredicate>()
            parts += parseAnd()
            while (true) {
                skipWhitespace()
                if (!consumeWord("or")) break
                parts += parseAnd()
            }
            return if (parts.size == 1) parts.single() else XPathPredicate.Or(parts)
        }

        private fun parseAnd(): XPathPredicate {
            val parts = ArrayList<XPathPredicate>()
            parts += parseNot()
            while (true) {
                skipWhitespace()
                if (!consumeWord("and")) break
                parts += parseNot()
            }
            return if (parts.size == 1) parts.single() else XPathPredicate.And(parts)
        }

        private fun parseNot(): XPathPredicate {
            skipWhitespace()
            if (consumeWord("not")) {
                skipWhitespace()
                expect('(')
                val inner = parseOr()
                skipWhitespace()
                expect(')')
                return XPathPredicate.Not(inner)
            }
            return parsePrimary()
        }

        private fun parsePrimary(): XPathPredicate {
            skipWhitespace()
            if (peek() == '(') {
                position++
                val inner = parseOr()
                skipWhitespace()
                expect(')')
                return inner
            }
            // Position predicate: [2]
            val saved = position
            val number = readNumber()
            if (number != null) {
                skipWhitespace()
                if (position >= text.length || text[position] == ')' ) {
                    require(number >= 1) { "XPath position predicate must be 1 or greater" }
                    return XPathPredicate.Position(number.toInt())
                }
                position = saved
            }
            val functionName = readIdentifier()
            if (functionName != null) {
                skipWhitespace()
                if (peek() == '(') {
                    position++
                    val args = ArrayList<XPathOperand>()
                    skipWhitespace()
                    if (peek() != ')') {
                        while (true) {
                            args += parseOperand()
                            skipWhitespace()
                            if (peek() == ',') {
                                position++
                                continue
                            }
                            break
                        }
                    }
                    expect(')')
                    return XPathPredicate.FunctionCall(functionName.lowercase(), args)
                }
                // Bare identifier that looks like an operand comparison.
                position = saved
            }
            val left = parseOperand()
            if (peek() == '=' || (peek() == '!' && text.getOrNull(position + 1) == '=')) {
                val operator = if (peek() == '=') {
                    position++
                    "="
                } else {
                    position += 2
                    "!="
                }
                skipWhitespace()
                val right = parseOperand()
                return XPathPredicate.Comparison(left, operator, right)
            }
            if (left is XPathOperand.Attribute) {
                return XPathPredicate.Existence(left.name)
            }
            if (left is XPathOperand.Literal) {
                return XPathPredicate.BooleanLiteral(left.value.equals("true", ignoreCase = true))
            }
            throw IllegalArgumentException("Unsupported XPath predicate: $text")
        }

        private fun parseOperand(): XPathOperand {
            skipWhitespace()
            val c = peek() ?: throw IllegalArgumentException("Unexpected end of XPath predicate")
            when {
                c == '@' -> {
                    position++
                    val name = readIdentifier() ?: throw IllegalArgumentException("Missing attribute name after @")
                    return XPathOperand.Attribute(name)
                }
                c == '\'' || c == '"' -> {
                    return XPathOperand.Literal(readQuoted())
                }
                c.isDigit() || c == '-' -> {
                    val number = readNumber() ?: throw IllegalArgumentException("Invalid number in XPath predicate")
                    return XPathOperand.NumberLiteral(number)
                }
                else -> {
                    val identifier = readIdentifier()
                        ?: throw IllegalArgumentException("Invalid XPath operand near: ${text.substring(position)}")
                    if (peek() == '(') {
                        position++
                        skipWhitespace()
                        expect(')')
                        return XPathOperand.TextNode(identifier)
                    }
                    return XPathOperand.Literal(identifier)
                }
            }
        }

        private fun readQuoted(): String {
            val quote = text[position++]
            val builder = StringBuilder()
            while (position < text.length) {
                val c = text[position++]
                if (c == '\\' && position < text.length) {
                    builder.append(text[position++])
                } else if (c == quote) {
                    return builder.toString()
                } else {
                    builder.append(c)
                }
            }
            throw IllegalArgumentException("Unclosed XPath string literal")
        }

        private fun readNumber(): Double? {
            val start = position
            if (peek() == '-') position++
            var digits = 0
            while (peek()?.isDigit() == true) {
                position++
                digits++
            }
            if (peek() == '.') {
                position++
                while (peek()?.isDigit() == true) {
                    position++
                    digits++
                }
            }
            if (digits == 0) {
                position = start
                return null
            }
            val value = text.substring(start, position).toDoubleOrNull()
            if (value == null) position = start
            return value
        }

        private fun readIdentifier(): String? {
            val start = position
            if (peek()?.isLetter() != true && peek() != '_') return null
            while (true) {
                val c = peek() ?: break
                if (c.isLetterOrDigit() || c == '_' || c == '-' || c == '.') {
                    position++
                } else {
                    break
                }
            }
            return text.substring(start, position)
        }

        private fun consumeWord(word: String): Boolean {
            skipWhitespace()
            if (!text.startsWith(word, position, ignoreCase = true)) return false
            val after = text.getOrNull(position + word.length)
            if (after != null && (after.isLetterOrDigit() || after == '_')) return false
            position += word.length
            return true
        }

        private fun expect(c: Char) {
            skipWhitespace()
            if (peek() != c) throw IllegalArgumentException("Expected '$c' in XPath predicate near: ${text.substring(position)}")
            position++
        }

        private fun peek(): Char? = text.getOrNull(position)

        private fun skipWhitespace() {
            while (peek()?.isWhitespace() == true) position++
        }
    }

    private fun parsePredicate(text: String): XPathPredicate = PredicateParser(text.trim()).parse()

    private fun evaluateXPath(snapshot: UiSnapshot, steps: List<PathStep>): List<UiNode> {
        var current: List<UiNode> = if (steps.first().let { (it as PathStep.Axis).descendant }) {
            snapshot.nodes
        } else {
            snapshot.nodes.filter { it.parentIndex == null }
        }
        var first = true
        for (step in steps) {
            val axis = step as PathStep.Axis
            val candidates = LinkedHashMap<Int, UiNode>()
            if (first) {
                first = false
                val base = if (axis.descendant) snapshot.nodes else snapshot.nodes.filter { it.parentIndex == null }
                base.forEach { candidates[it.index] = it }
            } else if (axis.descendant) {
                for (node in current) {
                    candidates[node.index] = node
                    snapshot.descendantsOf(node).forEach { candidates[it.index] = it }
                }
            } else {
                for (node in current) {
                    snapshot.childrenOf(node).forEach { candidates[it.index] = it }
                }
            }
            var list = candidates.values.sortedBy { it.index }
            list = list.filter { nodeMatchesTag(it, axis.tag) }
            for (predicate in axis.predicates) {
                if (predicate is XPathPredicate.Position) {
                    list = list.drop(predicate.oneBased - 1).take(1)
                } else {
                    list = list.filter { evaluatePredicate(snapshot, it, predicate) }
                }
            }
            current = list
            if (current.isEmpty()) break
        }
        return current
    }

    private fun nodeMatchesTag(node: UiNode, tag: String): Boolean {
        if (tag == "*") return true
        val className = node.className ?: return false
        return className == tag || className.substringAfterLast('.') == tag ||
            className.substringAfterLast('.').equals(tag, ignoreCase = true)
    }

    private fun evaluatePredicate(snapshot: UiSnapshot, node: UiNode, predicate: XPathPredicate): Boolean =
        when (predicate) {
            is XPathPredicate.BooleanLiteral -> predicate.value
            is XPathPredicate.Position -> true
            is XPathPredicate.Existence -> nodeAttribute(snapshot, node, predicate.attribute) != null
            is XPathPredicate.Not -> !evaluatePredicate(snapshot, node, predicate.inner)
            is XPathPredicate.And -> predicate.parts.all { evaluatePredicate(snapshot, node, it) }
            is XPathPredicate.Or -> predicate.parts.any { evaluatePredicate(snapshot, node, it) }
            is XPathPredicate.Comparison -> {
                val left = operandValue(snapshot, node, predicate.left)
                val right = operandValue(snapshot, node, predicate.right)
                when (predicate.operator) {
                    "=" -> left == right
                    "!=" -> left != right
                    else -> false
                }
            }
            is XPathPredicate.FunctionCall -> evaluateFunction(snapshot, node, predicate)
        }

    private fun evaluateFunction(snapshot: UiSnapshot, node: UiNode, call: XPathPredicate.FunctionCall): Boolean {
        val args = call.arguments
        return when (call.name) {
            "contains" -> {
                val left = args.getOrNull(0)?.let { operandValue(snapshot, node, it) } ?: ""
                val right = args.getOrNull(1)?.let { operandValue(snapshot, node, it) } ?: ""
                left.contains(right, ignoreCase = false)
            }
            "starts-with" -> {
                val left = args.getOrNull(0)?.let { operandValue(snapshot, node, it) } ?: ""
                val right = args.getOrNull(1)?.let { operandValue(snapshot, node, it) } ?: ""
                left.startsWith(right)
            }
            "ends-with" -> {
                val left = args.getOrNull(0)?.let { operandValue(snapshot, node, it) } ?: ""
                val right = args.getOrNull(1)?.let { operandValue(snapshot, node, it) } ?: ""
                left.endsWith(right)
            }
            "matches" -> {
                val left = args.getOrNull(0)?.let { operandValue(snapshot, node, it) } ?: ""
                val pattern = args.getOrNull(1)?.let { operandValue(snapshot, node, it) } ?: ""
                Regex(pattern).containsMatchIn(left)
            }
            "normalize-space" -> true
            "lower" -> true
            else -> false
        }
    }

    private fun operandValue(snapshot: UiSnapshot, node: UiNode, operand: XPathOperand): String = when (operand) {
        is XPathOperand.Literal -> operand.value
        is XPathOperand.NumberLiteral -> {
            val value = operand.value
            if (value == value.toLong().toDouble()) value.toLong().toString() else value.toString()
        }
        is XPathOperand.TextNode -> when (operand.name.lowercase()) {
            "text" -> node.text ?: ""
            "name" -> node.simpleClassName
            "local-name" -> node.simpleClassName
            else -> ""
        }
        is XPathOperand.Attribute -> nodeAttribute(snapshot, node, operand.name) ?: ""
    }

    private fun nodeAttribute(snapshot: UiSnapshot, node: UiNode, rawName: String): String? =
        when (rawName.lowercase()) {
            "text" -> node.text
            "content-desc", "contentdescription", "description" -> node.description
            "resource-id", "resource", "view-id" -> node.resource
            "class", "classname", "type" -> node.className
            "package" -> node.packageName
            "ref" -> node.ref
            "clickable" -> node.clickable.toString()
            "editable" -> node.editable.toString()
            "enabled" -> node.enabled.toString()
            "checked" -> node.checked.toString()
            "selected" -> node.selected.toString()
            "focused" -> node.focused.toString()
            "scrollable" -> node.scrollable.toString()
            "checkable" -> node.checkable.toString()
            "visible" -> node.visible.toString()
            "index" -> node.index.toString()
            "depth" -> node.depth.toString()
            "bounds" -> "[${node.bounds.left},${node.bounds.top}][${node.bounds.right},${node.bounds.bottom}]"
            else -> null
        }
}
