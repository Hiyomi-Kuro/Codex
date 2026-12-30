package com.kaori.codex.ui

import org.json.JSONArray
import org.json.JSONObject
import kotlin.math.max
import kotlin.math.min

/** Integer screen rectangle in current display pixels. */
data class UiBounds(val left: Int, val top: Int, val right: Int, val bottom: Int) {
    val width: Int get() = max(0, right - left)
    val height: Int get() = max(0, bottom - top)
    val area: Long get() = width.toLong() * height.toLong()
    val isEmpty: Boolean get() = right <= left || bottom <= top
    val centerX: Float get() = (left + right) / 2f
    val centerY: Float get() = (top + bottom) / 2f

    fun intersects(other: UiBounds): Boolean =
        left < other.right && right > other.left && top < other.bottom && bottom > other.top

    fun intersection(other: UiBounds): UiBounds = UiBounds(
        max(left, other.left),
        max(top, other.top),
        min(right, other.right),
        min(bottom, other.bottom),
    )

    fun contains(other: UiBounds): Boolean =
        other.left >= left && other.top >= top && other.right <= right && other.bottom <= bottom

    fun normalized(displayWidth: Int, displayHeight: Int): JSONObject = JSONObject()
        .put("left", (left.toFloat() / displayWidth).coerceIn(0f, 1f))
        .put("top", (top.toFloat() / displayHeight).coerceIn(0f, 1f))
        .put("right", (right.toFloat() / displayWidth).coerceIn(0f, 1f))
        .put("bottom", (bottom.toFloat() / displayHeight).coerceIn(0f, 1f))

    fun toJson(): JSONObject = JSONObject()
        .put("left", left)
        .put("top", top)
        .put("right", right)
        .put("bottom", bottom)

    companion object {
        fun fromJson(value: JSONObject): UiBounds = UiBounds(
            value.optInt("left"),
            value.optInt("top"),
            value.optInt("right"),
            value.optInt("bottom"),
        )
    }
}

/** Pixel-aware, Android-free model of one accessibility node captured in a snapshot. */
data class UiNode(
    val index: Int,
    val ref: String? = null,
    val className: String? = null,
    val text: String? = null,
    val description: String? = null,
    val resource: String? = null,
    val packageName: String? = null,
    val bounds: UiBounds = UiBounds(0, 0, 0, 0),
    val clickable: Boolean = false,
    val editable: Boolean = false,
    val enabled: Boolean = true,
    val checkable: Boolean = false,
    val checked: Boolean = false,
    val selected: Boolean = false,
    val focused: Boolean = false,
    val scrollable: Boolean = false,
    val visible: Boolean = true,
    val password: Boolean = false,
    val depth: Int = 0,
    val parentIndex: Int? = null,
    val childCount: Int = 0,
    val hint: String? = null,
    val windowId: Int = 0,
) {
    val simpleClassName: String
        get() = (className ?: "Node").substringAfterLast('.')

    val interactive: Boolean
        get() = clickable || editable || scrollable || checkable

    val semantic: Boolean
        get() = interactive || !text.isNullOrBlank() || !description.isNullOrBlank() || !resource.isNullOrBlank()

    val label: String
        get() = text?.takeIf { it.isNotBlank() }
            ?: description?.takeIf { it.isNotBlank() }
            ?: hint?.takeIf { it.isNotBlank() }
            ?: ""

    val identity: String
        get() = listOf(
            className ?: "",
            resource ?: "",
            text ?: "",
            description ?: "",
            bounds.left,
            bounds.top,
            bounds.right,
            bounds.bottom,
            clickable,
            editable,
            checkable,
            windowId,
        ).joinToString("|")

    fun refEligible(): Boolean =
        visible && !bounds.isEmpty && semantic

    fun toLegacyJson(fields: Set<String>? = null, displayWidth: Int = 1, displayHeight: Int = 1): JSONObject {
        val json = JSONObject()
        fun put(name: String, block: () -> Any) {
            if (fields == null || name in fields) json.put(name, block())
        }
        put("index") { index }
        put("ref") { ref ?: JSONObject.NULL }
        put("className") { className ?: JSONObject.NULL }
        put("text") { text ?: JSONObject.NULL }
        put("description") { description ?: JSONObject.NULL }
        put("resource") { resource ?: JSONObject.NULL }
        put("package") { packageName ?: JSONObject.NULL }
        put("bounds") { bounds.toJson() }
        put("boundsNormalized") { bounds.normalized(displayWidth, displayHeight) }
        put("enabled") { enabled }
        put("clickable") { clickable }
        put("editable") { editable }
        put("scrollable") { scrollable }
        put("selected") { selected }
        put("focused") { focused }
        put("checked") { checked }
        put("checkable") { checkable }
        put("visible") { visible }
        put("password") { password }
        put("depth") { depth }
        put("parentIndex") { parentIndex ?: JSONObject.NULL }
        put("childCount") { childCount }
        put("windowId") { windowId }
        put("hint") { hint ?: JSONObject.NULL }
        return json
    }

    /** Compact single-line representation intended for token-efficient LLM reading. */
    fun compactLine(): String {
        val builder = StringBuilder()
        builder.append('[').append(ref ?: ("#" + index)).append("] ")
        builder.append(simpleClassName)
        val label = label
        if (label.isNotEmpty()) {
            builder.append(" \"").append(label.replace("\n", "\\n").take(160)).append('"')
        }
        val flags = mutableListOf<String>()
        if (focused) flags += "focused"
        if (checked) flags += "checked"
        if (selected) flags += "selected"
        if (!enabled) flags += "disabled"
        else if (interactive) flags += "enabled"
        if (scrollable) flags += "scrollable"
        if (flags.isNotEmpty()) {
            builder.append(' ').append(flags.joinToString(" "))
        }
        return builder.toString()
    }

    fun treeJson(displayWidth: Int, displayHeight: Int, fields: Set<String>?, children: List<JSONObject>): JSONObject {
        val json = toLegacyJson(fields, displayWidth, displayHeight)
        json.put("children", JSONArray(children))
        return json
    }
}

/** One immutable UI frame. Contains no AccessibilityNodeInfo references. */
data class UiSnapshot(
    val frameId: String,
    val packageName: String?,
    val className: String?,
    val windowId: Int,
    val fingerprint: String,
    val rotation: Int,
    val displayWidth: Int,
    val displayHeight: Int,
    val windowLeft: Int = 0,
    val windowTop: Int = 0,
    val windowRight: Int = displayWidth,
    val windowBottom: Int = displayHeight,
    val capturedAt: Long = System.currentTimeMillis(),
    val nodes: List<UiNode>,
    val truncated: Boolean = false,
) {
    private val byIndex: Map<Int, UiNode> by lazy { nodes.associateBy { it.index } }
    private val childrenByParent: Map<Int?, List<UiNode>> by lazy { nodes.groupBy { it.parentIndex } }

    fun nodeByIndex(index: Int): UiNode? = byIndex[index]
    fun nodeByRef(ref: String): UiNode? = nodes.firstOrNull { it.ref == ref }
    fun childrenOf(node: UiNode): List<UiNode> = childrenByParent[node.index].orEmpty()

    fun ancestorsOf(node: UiNode): List<UiNode> {
        val result = ArrayList<UiNode>()
        var parent = node.parentIndex?.let { byIndex[it] }
        var guard = 0
        while (parent != null && guard++ < 64) {
            result += parent
            parent = parent.parentIndex?.let { byIndex[it] }
        }
        return result
    }

    fun descendantsOf(node: UiNode): List<UiNode> {
        val result = ArrayList<UiNode>()
        fun visit(current: UiNode) {
            childrenOf(current).forEach {
                result += it
                visit(it)
            }
        }
        visit(node)
        return result
    }

    fun siblingsOf(node: UiNode): List<UiNode> =
        node.parentIndex?.let { childrenByParent[it] }.orEmpty().filter { it.index != node.index }

    fun windowBounds(): UiBounds = UiBounds(windowLeft, windowTop, windowRight, windowBottom)

    fun isUsable(node: UiNode): Boolean {
        if (!node.visible || node.bounds.isEmpty) return false
        return node.bounds.intersects(UiBounds(0, 0, displayWidth, displayHeight))
    }

    fun refNodes(): List<UiNode> = nodes.filter { it.ref != null }

    fun treeJson(fields: Set<String>? = null, rootFilter: (UiNode) -> Boolean = { true }): JSONObject {
        val rootNodes = childrenByParent[null].orEmpty()
        fun build(node: UiNode, depthGuard: Int): JSONObject? {
            if (!rootFilter(node) || depthGuard > 64) return null
            val childObjects = childrenOf(node).mapNotNull { child -> build(child, depthGuard + 1) }
            if (childObjects.isEmpty() && !rootFilter(node)) return null
            return node.treeJson(displayWidth, displayHeight, fields, childObjects)
        }
        val top = rootNodes.mapNotNull { build(it, 0) }
        return JSONObject()
            .put("roots", JSONArray(top))
            .put("nodeCount", nodes.size)
            .put("truncated", truncated)
    }
}

/** Snapshot creation with deterministic ref assignment and fingerprinting. */
object UiSnapshotBuilder {
    /** Assigns compact refs (e1, e2, ...) to eligible visible nodes in traversal order. */
    fun assignRefs(nodes: List<UiNode>, maxRefs: Int = 300): List<UiNode> {
        var next = 0
        return nodes.map { node ->
            if (node.ref != null) {
                node
            } else if (node.refEligible() && next < maxRefs) {
                next += 1
                node.copy(ref = "e$next")
            } else {
                node
            }
        }
    }

    /** Builds a stable structural fingerprint without including node refs. */
    fun fingerprint(nodes: List<UiNode>, packageName: String?, windowId: Int, rotation: Int): String {
        val digest = java.security.MessageDigest.getInstance("SHA-256")
        fun update(value: Any?) {
            digest.update(value.toString().toByteArray(Charsets.UTF_8))
            digest.update(0.toByte())
        }
        update(packageName)
        update(windowId)
        update(rotation)
        var count = 0
        for (node in nodes) {
            if (!node.visible) continue
            count++
            update(node.className)
            update(node.resource)
            update(node.text?.take(160))
            update(node.description?.take(160))
            update(node.enabled)
            update(node.clickable)
            update(node.editable)
            update(node.scrollable)
            update(node.checkable)
            update(node.checked)
            update(node.selected)
            update(node.focused)
            update(node.bounds.left)
            update(node.bounds.top)
            update(node.bounds.right)
            update(node.bounds.bottom)
        }
        val hex = digest.digest().joinToString("") { "%02x".format(it) }.take(24)
        return hex + ":" + count
    }
}

/** Pure snapshot diff used by ui.diff and dump mode=diff. */
object UiSnapshotDiff {
    fun diff(base: UiSnapshot, current: UiSnapshot, limit: Int = 50): JSONObject {
        val baseOccurrences = occurrenceMap(base.nodes)
        val currentOccurrences = occurrenceMap(current.nodes)
        val added = ArrayList<JSONObject>()
        val removed = ArrayList<JSONObject>()
        val changed = ArrayList<JSONObject>()
        val keys = (baseOccurrences.keys + currentOccurrences.keys).toSortedSet()
        for (key in keys) {
            val beforeList = baseOccurrences[key].orEmpty()
            val afterList = currentOccurrences[key].orEmpty()
            val common = min(beforeList.size, afterList.size)
            for (i in 0 until common) {
                val before = beforeList[i]
                val after = afterList[i]
                if (attributeChanges(before, after).isNotEmpty()) {
                    changed += JSONObject()
                        .put("key", key)
                        .put("before", before.toLegacyJson(fields = SUMMMARY_FIELDS, displayWidth = base.displayWidth, displayHeight = base.displayHeight))
                        .put("after", after.toLegacyJson(fields = SUMMMARY_FIELDS, displayWidth = current.displayWidth, displayHeight = current.displayHeight))
                        .put("changedAttributes", JSONArray(attributeChanges(before, after)))
                }
            }
            for (i in common until afterList.size) {
                if (added.size < limit * 4) {
                    added += afterList[i].toLegacyJson(fields = SUMMMARY_FIELDS, displayWidth = current.displayWidth, displayHeight = current.displayHeight)
                }
            }
            for (i in common until beforeList.size) {
                if (removed.size < limit * 4) {
                    removed += beforeList[i].toLegacyJson(fields = SUMMMARY_FIELDS, displayWidth = base.displayWidth, displayHeight = base.displayHeight)
                }
            }
        }
        val baseRefs = base.refNodes().mapNotNull { it.identity }.toSet()
        val currentRefs = current.refNodes().mapNotNull { it.identity }.toSet()
        return JSONObject()
            .put("ok", true)
            .put("baseFrameId", base.frameId)
            .put("frameId", current.frameId)
            .put("changed", base.fingerprint != current.fingerprint)
            .put("fingerprintBefore", base.fingerprint)
            .put("fingerprintAfter", current.fingerprint)
            .put("packageBefore", base.packageName ?: JSONObject.NULL)
            .put("packageAfter", current.packageName ?: JSONObject.NULL)
            .put("changedRefs", JSONObject()
                .put("newRefs", JSONArray(current.refNodes().filter { it.identity !in baseRefs }.take(limit).map { it.ref }))
                .put("removedRefs", JSONArray(base.refNodes().filter { it.identity !in currentRefs }.take(limit).map { it.ref })))
            .put("addedCount", added.size)
            .put("removedCount", removed.size)
            .put("changedCount", changed.size)
            .put("added", JSONArray(added.take(limit)))
            .put("removed", JSONArray(removed.take(limit)))
            .put("changedNodes", JSONArray(changed.take(limit)))
            .put("truncated", added.size > limit || removed.size > limit || changed.size > limit)
    }

    private fun occurrenceMap(nodes: List<UiNode>): Map<String, List<UiNode>> {
        val result = LinkedHashMap<String, MutableList<UiNode>>()
        for (node in nodes) {
            if (!node.visible) continue
            val key = diffKey(node)
            result.getOrPut(key) { ArrayList() }.add(node)
        }
        return result
    }

    private fun diffKey(node: UiNode): String = listOf(
        node.className ?: "",
        node.resource ?: "",
        node.text ?: "",
        node.description ?: "",
        node.bounds.left,
        node.bounds.top,
        node.bounds.right,
        node.bounds.bottom,
        node.depth,
    ).joinToString("|")

    private fun attributeChanges(before: UiNode, after: UiNode): List<String> {
        val changed = ArrayList<String>()
        if (before.enabled != after.enabled) changed += "enabled"
        if (before.clickable != after.clickable) changed += "clickable"
        if (before.editable != after.editable) changed += "editable"
        if (before.checked != after.checked) changed += "checked"
        if (before.selected != after.selected) changed += "selected"
        if (before.focused != after.focused) changed += "focused"
        if (before.scrollable != after.scrollable) changed += "scrollable"
        if (before.visible != after.visible) changed += "visible"
        if (before.ref != after.ref) changed += "ref"
        return changed
    }

    private val SUMMMARY_FIELDS = setOf(
        "index", "ref", "className", "text", "description", "resource", "package",
        "bounds", "boundsNormalized", "enabled", "clickable", "editable", "scrollable",
        "selected", "focused", "checked", "checkable", "visible", "depth", "parentIndex",
        "windowId",
    )
}
