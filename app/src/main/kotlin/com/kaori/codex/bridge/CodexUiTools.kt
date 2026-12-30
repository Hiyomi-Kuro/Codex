package com.kaori.codex.bridge

import android.content.Context
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.view.accessibility.AccessibilityNodeInfo
import com.kaori.codex.accessibility.CollectedTree
import com.kaori.codex.accessibility.UiTreeCollector
import com.kaori.codex.accessibility.UiTreeOptions
import com.kaori.codex.event.CodexEventBus
import com.kaori.codex.protocol.CodexArgs
import com.kaori.codex.protocol.CodexErrorCode
import com.kaori.codex.protocol.CodexProtocol
import com.kaori.codex.protocol.CodexRequestContext
import com.kaori.codex.protocol.CodexToolException
import com.kaori.codex.ui.CodexSelector
import com.kaori.codex.ui.UiNode
import com.kaori.codex.ui.UiRefRegistry
import com.kaori.codex.ui.UiSelector
import com.kaori.codex.ui.UiSnapshot
import com.kaori.codex.ui.UiSnapshotBuilder
import com.kaori.codex.ui.UiSnapshotDiff
import org.json.JSONArray
import org.json.JSONObject
import java.util.UUID

/** Implements the UI inspection, selector, text and waiting tools on top of AccessibilityService. */
object CodexUiTools {
    private const val MAX_NODES = 600
    private const val MAX_CANDIDATES = 20
    private const val DEFAULT_WAIT_MS = 1200L
    private const val MAX_WAIT_MS = 30_000L

    internal fun requireService(): CodexAccessibilityService? = CodexAccessibilityService.connected()

    internal fun unavailable(action: String, executed: Boolean = false): JSONObject = CodexProtocol.error(
        CodexErrorCode.ACCESSIBILITY_UNAVAILABLE,
        "Accessibility service is not connected; enable Codex in Android Accessibility settings",
        extra = JSONObject()
            .put("action", action)
            .put("executed", executed)
            .put("verified", false)
            .put("before", JSONObject.NULL)
            .put("after", JSONObject.NULL)
            .put("visualEvidenceAvailable", false),
    )

    internal fun foregroundError(snapshot: UiSnapshot, args: Map<String, String>): JSONObject? {
        val requested = args["targetPackage"]?.takeIf { it.isNotBlank() } ?: return null
        val pattern = Regex("[A-Za-z][A-Za-z0-9_]*(\\.[A-Za-z0-9_]+)+")
        if (!requested.matches(pattern)) {
            return CodexProtocol.error(CodexErrorCode.INVALID_ARGUMENT, "Invalid targetPackage")
        }
        val actual = snapshot.packageName
            ?: return CodexProtocol.error(CodexErrorCode.ACCESSIBILITY_UNAVAILABLE, "No active accessibility window")
        if (requested != actual) {
            return CodexProtocol.error(
                CodexErrorCode.ACCESSIBILITY_ERROR,
                "Foreground package does not match targetPackage",
                extra = JSONObject().put("expectedPackage", requested).put("actualPackage", actual),
            )
        }
        return null
    }

    private fun newFrameId(): String = "frame-" + UUID.randomUUID().toString().take(12)

    private fun geometryOf(snapshot: UiSnapshot): DisplayGeometry = DisplayGeometry(
        width = snapshot.displayWidth,
        height = snapshot.displayHeight,
        rotation = snapshot.rotation,
        windowLeft = snapshot.windowLeft,
        windowTop = snapshot.windowTop,
        windowRight = snapshot.windowRight,
        windowBottom = snapshot.windowBottom,
        packageName = snapshot.packageName,
    )

    internal fun registerSnapshot(snapshot: UiSnapshot): UiSnapshot {
        UiRefRegistry.register(snapshot)
        CodexFrameRegistry.registerUiWithId(
            snapshot.frameId,
            geometryOf(snapshot),
            snapshot.fingerprint,
            snapshot.windowId,
        )
        return snapshot
    }

    internal fun collectTree(
        service: CodexAccessibilityService,
        options: UiTreeOptions = UiTreeOptions(),
        frameId: String = newFrameId(),
    ): CollectedTree? = service.collectTreeOnMain(options, frameId)

    internal fun snapshotJson(snapshot: UiSnapshot, fields: Set<String>? = null): JSONObject =
        JSONObject()
            .put("frameId", snapshot.frameId)
            .put("package", snapshot.packageName ?: JSONObject.NULL)
            .put("windowId", snapshot.windowId)
            .put("fingerprint", snapshot.fingerprint)
            .put("rotation", snapshot.rotation)
            .put("coordinateSpace", "display")
            .put("displaySize", JSONObject()
                .put("width", snapshot.displayWidth)
                .put("height", snapshot.displayHeight))
            .put("windowInsets", JSONObject()
                .put("left", snapshot.windowLeft)
                .put("top", snapshot.windowTop)
                .put("right", snapshot.displayWidth - snapshot.windowRight)
                .put("bottom", snapshot.displayHeight - snapshot.windowBottom))
            .put("frame", JSONObject()
                .put("id", snapshot.frameId)
                .put("width", snapshot.displayWidth)
                .put("height", snapshot.displayHeight)
                .put("rotation", snapshot.rotation)
                .put("coordinateSpace", "display")
                .put("windowInsets", JSONObject()
                    .put("left", snapshot.windowLeft)
                    .put("top", snapshot.windowTop)
                    .put("right", snapshot.displayWidth - snapshot.windowRight)
                    .put("bottom", snapshot.displayHeight - snapshot.windowBottom))
                .put("package", snapshot.packageName ?: JSONObject.NULL))
            .put("timestamp", snapshot.capturedAt)
            .put("nodeCount", snapshot.nodes.size)
            .put("refCount", snapshot.refNodes().size)
            .put("truncated", snapshot.truncated)

    internal fun nodeJson(node: UiNode, snapshot: UiSnapshot, fields: Set<String>? = null): JSONObject =
        node.toLegacyJson(fields, snapshot.displayWidth, snapshot.displayHeight)
            .put("frameId", snapshot.frameId)

    private fun fields(args: Map<String, String>): Set<String>? =
        args["fields"]?.split(',')?.map { it.trim() }?.filter { it.isNotEmpty() }?.toSet()

    fun dump(context: Context, service: CodexAccessibilityService, args: Map<String, String>): JSONObject {
        return try {
        val mode = (args["mode"] ?: "full").lowercase()
        val maxDepth = (args["maxDepth"]?.toIntOrNull() ?: 24).coerceIn(1, 32)
        val limit = (args["limit"]?.toIntOrNull() ?: MAX_NODES).coerceIn(1, MAX_NODES)
        val offset = (args["offset"]?.toIntOrNull() ?: 0).coerceAtLeast(0)
        val includeRefs = args["includeRefs"]?.lowercase()?.toBooleanStrictOrNull() ?: true
        val includeInvisible = args["includeInvisible"]?.lowercase()?.toBooleanStrictOrNull() ?: false
        val interactiveOnly = args["interactiveOnly"]?.lowercase()?.toBooleanStrictOrNull() ?: (mode == "interactive")
        val frameId = newFrameId()
        val tree = collectTree(
            service,
            UiTreeOptions(
                maxDepth = 32,
                maxNodes = MAX_NODES,
                assignRefs = includeRefs,
            ),
            frameId,
        ) ?: return CodexProtocol.error(CodexErrorCode.ACCESSIBILITY_UNAVAILABLE, "No active accessibility window")
        val snapshot = tree.snapshot
        foregroundError(snapshot, args)?.let { return it }
        if (mode == "diff") {
            val base = args["sinceFrameId"]?.takeIf { it.isNotBlank() }?.let { UiRefRegistry.get(it) }
                ?: UiRefRegistry.previous(frameId)
                ?: return CodexProtocol.error(
                    CodexErrorCode.NOT_FOUND,
                    "No baseline UI snapshot is available for diff",
                ).put("frameId", frameId)
            registerSnapshot(snapshot)
            val diff = UiSnapshotDiff.diff(base, snapshot, limit.coerceAtMost(200))
            return diff.put("mode", "diff").put("package", snapshot.packageName ?: JSONObject.NULL)
        }
        val selector = if (CodexSelector.hasSelector(args)) {
            try {
                CodexSelector.parse(args)
            } catch (exception: Exception) {
                return CodexProtocol.error(
                    CodexErrorCode.INVALID_ARGUMENT,
                    exception.message ?: "Invalid selector",
                )
            }
        } else {
            null
        }
        val filtered = snapshot.nodes.filter { node ->
            if (node.depth > maxDepth) return@filter false
            if (!includeInvisible && !snapshot.isUsable(node)) return@filter false
            if (interactiveOnly && !node.interactive) return@filter false
            selector == null || selector.matches(snapshot, node)
        }
        registerSnapshot(snapshot)
        val page = filtered.drop(offset).take(limit)
        val result = snapshotJson(snapshot)
            .put("ok", true)
            .put("mode", mode)
            .put("offset", offset)
            .put("limit", limit)
            .put("total", filtered.size)
            .put("count", page.size)
            .put("hasMore", offset + page.size < filtered.size)
            .put("truncated", snapshot.truncated || offset + page.size < filtered.size)
        when (mode) {
            "compact", "interactive" -> {
                val lines = JSONArray()
                page.forEach { lines.put(it.compactLine()) }
                result.put("compact", lines)
                result.put("text", page.joinToString("\n") { it.compactLine() })
            }
            "tree" -> {
                val allowed = page.map { it.index }.toSet()
                val roots = JSONArray()
                fun build(node: UiNode): JSONObject? {
                    if (node.index !in allowed) return null
                    val children = JSONArray()
                    snapshot.childrenOf(node).forEach { child ->
                        build(child)?.let { children.put(it) }
                    }
                    return nodeJson(node, snapshot, fields(args)).put("children", children)
                }
                snapshot.nodes.filter { it.parentIndex == null }.forEach { root ->
                    build(root)?.let { roots.put(it) }
                    // Nodes whose parent was filtered out become top-level roots.
                }
                if (roots.length() == 0 && page.isNotEmpty()) {
                    page.forEach { roots.put(nodeJson(it, snapshot, fields(args))) }
                } else {
                    val includedIndexes = mutableSetOf<Int>()
                    fun collectIncluded(node: JSONObject) {
                        val children = node.optJSONArray("children")
                        if (children != null) for (i in 0 until children.length()) {
                            children.optJSONObject(i)?.let { collectIncluded(it) }
                        }
                    }
                    // Add matched nodes whose ancestor chain was excluded as standalone roots.
                    page.forEach { node ->
                        val parentIncluded = node.parentIndex?.let { parent ->
                            allowed.contains(parent) && snapshot.ancestorsOf(node).all { it.index in allowed || it.parentIndex == null }
                        } ?: true
                        if (!parentIncluded) roots.put(nodeJson(node, snapshot, fields(args)))
                    }
                }
                result.put("tree", JSONObject()
                    .put("roots", roots)
                    .put("nodeCount", page.size)
                    .put("truncated", snapshot.truncated || offset + page.size < filtered.size))
            }
            else -> {
                val nodes = JSONArray()
                page.forEach { nodes.put(nodeJson(it, snapshot, fields(args))) }
                result.put("nodes", nodes)
            }
        }
        result
    } catch (exception: CodexToolException) {
        codexError(exception)
    } catch (exception: Exception) {
        CodexProtocol.error(CodexErrorCode.INTERNAL_ERROR, exception.message ?: exception.javaClass.simpleName)
    }
    }

    fun find(context: Context, service: CodexAccessibilityService, args: Map<String, String>): JSONObject =
        findInternal(service, args, single = true)

    fun findElement(context: Context, service: CodexAccessibilityService, args: Map<String, String>): JSONObject =
        findInternal(service, args, single = true, includeAmbiguousCandidates = true)

    private fun findInternal(
        service: CodexAccessibilityService,
        args: Map<String, String>,
        single: Boolean,
        includeAmbiguousCandidates: Boolean = true,
    ): JSONObject {
        return try {
        if (!CodexSelector.hasSelector(args)) {
            return CodexProtocol.error(CodexErrorCode.INVALID_ARGUMENT, "A selector is required")
        }
        val selector = parseSelector(args)
        val frameId = newFrameId()
        val tree = collectTree(service, UiTreeOptions(assignRefs = true), frameId)
            ?: return CodexProtocol.error(CodexErrorCode.ACCESSIBILITY_UNAVAILABLE, "No active accessibility window")
        val snapshot = tree.snapshot
        foregroundError(snapshot, args)?.let { return it }
        val nodes = selector.select(snapshot, MAX_NODES)
        if (nodes.isEmpty()) {
            return CodexProtocol.error(CodexErrorCode.NOT_FOUND, "No visible UI node matched the selector")
                .put("frameId", snapshot.frameId)
                .put("package", snapshot.packageName ?: JSONObject.NULL)
                .put("fingerprint", snapshot.fingerprint)
        }
        val requestedIndex = selector.candidateIndex
        val chosen = when {
            requestedIndex != null -> nodes.getOrNull(requestedIndex) ?: return CodexProtocol.error(
                CodexErrorCode.INVALID_ARGUMENT,
                "Selector index is out of range",
            )
            nodes.size > 1 -> {
                val candidates = JSONArray()
                nodes.take(MAX_CANDIDATES).forEachIndexed { index, node ->
                    candidates.put(nodeJson(node, snapshot).put("index", index))
                }
                return CodexProtocol.error(
                    CodexErrorCode.AMBIGUOUS_SELECTOR,
                    "Selector matched multiple visible UI nodes",
                    extra = JSONObject()
                        .put("candidates", candidates)
                        .put("count", nodes.size)
                        .put("frameId", snapshot.frameId),
                )
            }
            else -> nodes.single()
        }
        registerSnapshot(snapshot)
        JSONObject()
            .put("ok", true)
            .put("frameId", snapshot.frameId)
            .put("fingerprint", snapshot.fingerprint)
            .put("package", snapshot.packageName ?: JSONObject.NULL)
            .put("windowId", snapshot.windowId)
            .put("matched", nodeJson(chosen, snapshot))
            .put("ref", chosen.ref ?: JSONObject.NULL)
            .put("count", nodes.size)
    } catch (exception: CodexToolException) {
        codexError(exception)
    } catch (exception: Exception) {
        CodexProtocol.error(
            if (exception is IllegalArgumentException) CodexErrorCode.INVALID_ARGUMENT else CodexErrorCode.INTERNAL_ERROR,
            exception.message ?: exception.javaClass.simpleName,
        )
    }
    }

    fun findAll(context: Context, service: CodexAccessibilityService, args: Map<String, String>): JSONObject {
        return try {
        if (!CodexSelector.hasSelector(args)) {
            return CodexProtocol.error(CodexErrorCode.INVALID_ARGUMENT, "A selector is required")
        }
        val selector = parseSelector(args)
        val limit = (args["limit"]?.toIntOrNull() ?: 50).coerceIn(1, 200)
        val offset = (args["offset"]?.toIntOrNull() ?: 0).coerceAtLeast(0)
        val frameId = newFrameId()
        val tree = collectTree(service, UiTreeOptions(assignRefs = true), frameId)
            ?: return CodexProtocol.error(CodexErrorCode.ACCESSIBILITY_UNAVAILABLE, "No active accessibility window")
        val snapshot = tree.snapshot
        foregroundError(snapshot, args)?.let { return it }
        val all = selector.select(snapshot, MAX_NODES)
        val page = all.drop(offset).take(limit)
        registerSnapshot(snapshot)
        val array = JSONArray()
        page.forEach { array.put(nodeJson(it, snapshot)) }
        JSONObject()
            .put("ok", true)
            .put("frameId", snapshot.frameId)
            .put("fingerprint", snapshot.fingerprint)
            .put("package", snapshot.packageName ?: JSONObject.NULL)
            .put("offset", offset)
            .put("limit", limit)
            .put("count", page.size)
            .put("total", all.size)
            .put("truncated", snapshot.truncated || offset + page.size < all.size)
            .put("nodes", array)
    } catch (exception: CodexToolException) {
        codexError(exception)
    } catch (exception: Exception) {
        CodexProtocol.error(
            if (exception is IllegalArgumentException) CodexErrorCode.INVALID_ARGUMENT else CodexErrorCode.INTERNAL_ERROR,
            exception.message ?: exception.javaClass.simpleName,
        )
    }
    }

    fun exists(context: Context, service: CodexAccessibilityService, args: Map<String, String>): JSONObject =
        countInternal(service, args, asExists = true)

    fun count(context: Context, service: CodexAccessibilityService, args: Map<String, String>): JSONObject =
        countInternal(service, args, asExists = false)

    private fun countInternal(service: CodexAccessibilityService, args: Map<String, String>, asExists: Boolean): JSONObject {
        return try {
        if (!CodexSelector.hasSelector(args)) {
            return CodexProtocol.error(CodexErrorCode.INVALID_ARGUMENT, "A selector is required")
        }
        val selector = parseSelector(args)
        val tree = collectTree(service, UiTreeOptions(assignRefs = false), newFrameId())
            ?: return CodexProtocol.error(CodexErrorCode.ACCESSIBILITY_UNAVAILABLE, "No active accessibility window")
        val snapshot = tree.snapshot
        foregroundError(snapshot, args)?.let { return it }
        val matches = selector.select(snapshot, MAX_NODES)
        val result = JSONObject()
            .put("ok", true)
            .put("package", snapshot.packageName ?: JSONObject.NULL)
            .put("fingerprint", snapshot.fingerprint)
            .put("count", matches.size)
            .put("truncated", snapshot.truncated)
        if (asExists) {
            result.put("exists", matches.isNotEmpty())
        }
        result
    } catch (exception: CodexToolException) {
        codexError(exception)
    } catch (exception: Exception) {
        CodexProtocol.error(
            if (exception is IllegalArgumentException) CodexErrorCode.INVALID_ARGUMENT else CodexErrorCode.INTERNAL_ERROR,
            exception.message ?: exception.javaClass.simpleName,
        )
    }
    }

    fun getElement(context: Context, service: CodexAccessibilityService, args: Map<String, String>): JSONObject {
        val ref = args["ref"]?.takeIf { it.isNotBlank() }
        if (ref != null) {
            val tree = collectTree(service, UiTreeOptions(assignRefs = true), newFrameId()) ?: return unavailable("get_element")
            val snapshot = tree.snapshot
            foregroundError(snapshot, args)?.let { return it }
            val resolution = UiRefRegistry.resolve(ref, args["frameId"]?.takeIf { it.isNotBlank() }, snapshot)
            resolution.error?.let { return codexError(it) }
            val node = resolution.node!!
            val frame = resolution.frame!!
            return JSONObject()
                .put("ok", true)
                .put("frameId", frame.frameId)
                .put("package", frame.packageName ?: JSONObject.NULL)
                .put("fingerprint", frame.fingerprint)
                .put("matched", nodeJson(node, frame))
                .put("ref", ref)
        }
        if (!CodexSelector.hasSelector(args)) {
            return CodexProtocol.error(CodexErrorCode.INVALID_ARGUMENT, "ref or selector is required")
        }
        return findInternal(service, args, single = true)
    }

    fun getAttribute(context: Context, service: CodexAccessibilityService, args: Map<String, String>): JSONObject {
        val attribute = args["attribute"]?.takeIf { it.isNotBlank() }
            ?: return CodexProtocol.error(CodexErrorCode.INVALID_ARGUMENT, "Missing attribute argument")
        val element = getElement(context, service, args)
        if (!element.optBoolean("ok")) return element
        val matched = element.optJSONObject("matched")
            ?: return CodexProtocol.error(CodexErrorCode.INTERNAL_ERROR, "Element data is unavailable")
        val value: Any = when (attribute) {
            "text" -> matched.opt("text") ?: JSONObject.NULL
            "description" -> matched.opt("description") ?: JSONObject.NULL
            "resource" -> matched.opt("resource") ?: JSONObject.NULL
            "className" -> matched.opt("className") ?: JSONObject.NULL
            "package" -> matched.opt("package") ?: JSONObject.NULL
            "bounds" -> matched.optJSONObject("bounds") ?: JSONObject.NULL
            "boundsNormalized" -> matched.optJSONObject("boundsNormalized") ?: JSONObject.NULL
            "ref" -> matched.opt("ref") ?: JSONObject.NULL
            "clickable" -> matched.optBoolean("clickable")
            "editable" -> matched.optBoolean("editable")
            "enabled" -> matched.optBoolean("enabled")
            "checked" -> matched.optBoolean("checked")
            "selected" -> matched.optBoolean("selected")
            "focused" -> matched.optBoolean("focused")
            "scrollable" -> matched.optBoolean("scrollable")
            "visible" -> matched.optBoolean("visible")
            "checkable" -> matched.optBoolean("checkable")
            "depth" -> matched.optInt("depth")
            "index" -> matched.optInt("index")
            "windowId" -> matched.optInt("windowId")
            "hint" -> matched.opt("hint") ?: JSONObject.NULL
            else -> return CodexProtocol.error(
                CodexErrorCode.INVALID_ARGUMENT,
                "Unsupported attribute: $attribute",
                extra = JSONObject().put("supported", JSONArray(listOf(
                    "text", "description", "resource", "className", "package", "bounds",
                    "boundsNormalized", "ref", "clickable", "editable", "enabled", "checked",
                    "selected", "focused", "scrollable", "visible", "checkable", "depth",
                    "index", "windowId", "hint",
                ))),
            )
        }
        return JSONObject(element.toString())
            .put("attribute", attribute)
            .put("value", value)
    }

    fun scrollTo(context: Context, service: CodexAccessibilityService, args: Map<String, String>): JSONObject {
        if (!CodexSelector.hasSelector(args)) {
            return CodexProtocol.error(CodexErrorCode.INVALID_ARGUMENT, "A selector is required")
        }
        val selector = try {
            parseSelector(args)
        } catch (exception: CodexToolException) {
            return codexError(exception)
        }
        val direction = (args["direction"] ?: "down").lowercase()
        if (direction !in setOf("up", "down", "left", "right")) {
            return CodexProtocol.error(CodexErrorCode.INVALID_ARGUMENT, "Unsupported scroll direction: $direction")
        }
        val maxScrolls = (args["maxScrolls"]?.toIntOrNull() ?: 10).coerceIn(1, 20)
        val maxDurationMs = (args["maxDurationMs"]?.toLongOrNull() ?: 10_000L).coerceIn(100L, 30_000L)
        val pollMs = (args["pollMs"]?.toLongOrNull() ?: 150L).coerceIn(50L, 1000L)
        val started = System.currentTimeMillis()
        val deadline = started + maxDurationMs
        var scrolls = 0
        while (true) {
            val frameId = newFrameId()
            val tree = collectTree(service, UiTreeOptions(assignRefs = true), frameId)
                ?: return unavailable("scroll_to")
            val snapshot = tree.snapshot
            foregroundError(snapshot, args)?.let { return it }
            val matches = selector.select(snapshot, MAX_NODES)
            if (matches.isNotEmpty()) {
                val chosen = if (selector.candidateIndex != null) {
                    matches.getOrNull(selector.candidateIndex!!) ?: return CodexProtocol.error(
                        CodexErrorCode.INVALID_ARGUMENT,
                        "Selector index is out of range",
                    )
                } else if (matches.size == 1) {
                    matches.single()
                } else {
                    return CodexProtocol.error(
                        CodexErrorCode.AMBIGUOUS_SELECTOR,
                        "Selector matched multiple visible UI nodes",
                    ).put("count", matches.size)
                }
                registerSnapshot(snapshot)
                return JSONObject()
                    .put("ok", true)
                    .put("found", true)
                    .put("scrolls", scrolls)
                    .put("durationMs", System.currentTimeMillis() - started)
                    .put("frameId", snapshot.frameId)
                    .put("fingerprint", snapshot.fingerprint)
                    .put("package", snapshot.packageName ?: JSONObject.NULL)
                    .put("matched", nodeJson(chosen, snapshot))
                    .put("ref", chosen.ref ?: JSONObject.NULL)
            }
            if (scrolls >= maxScrolls || System.currentTimeMillis() >= deadline) {
                return CodexProtocol.error(
                    CodexErrorCode.NOT_FOUND,
                    "Element did not appear after $scrolls scroll action(s)",
                ).put("found", false).put("scrolls", scrolls)
                    .put("durationMs", System.currentTimeMillis() - started)
                    .put("frameId", snapshot.frameId)
            }
            val scrollableNode = snapshot.nodes.filter { it.visible && it.scrollable }
                .maxByOrNull { it.bounds.area }
                ?: return CodexProtocol.error(
                    CodexErrorCode.NOT_ACTIONABLE,
                    "No scrollable container is visible",
                ).put("found", false).put("scrolls", scrolls)
            val scrollableInfo = tree.nodeInfos.getOrNull(scrollableNode.index)
                ?: return CodexProtocol.error(CodexErrorCode.ACCESSIBILITY_ERROR, "Scrollable node is unavailable")
            val action = when (direction) {
                "up", "left" -> AccessibilityNodeInfo.ACTION_SCROLL_BACKWARD
                else -> AccessibilityNodeInfo.ACTION_SCROLL_FORWARD
            }
            val performed = service.runOnMainThread { scrollableInfo.performAction(action) }
            if (!performed) {
                return CodexProtocol.error(
                    CodexErrorCode.NOT_ACTIONABLE,
                    "Scroll action was rejected by the container",
                ).put("found", false).put("scrolls", scrolls)
            }
            scrolls++
            val sequence = CodexEventBus.currentSequence()
            CodexEventBus.awaitSequenceAfter(sequence, pollMs)
            if (System.currentTimeMillis() >= deadline) {
                return CodexProtocol.error(
                    CodexErrorCode.NOT_FOUND,
                    "Element did not appear before maxDurationMs",
                ).put("found", false).put("scrolls", scrolls)
            }
        }
    }

    fun diff(context: Context, service: CodexAccessibilityService, args: Map<String, String>): JSONObject {
        return try {
        val baseId = args["baseFrameId"]?.takeIf { it.isNotBlank() }
        val base = if (baseId != null) {
            UiRefRegistry.get(baseId) ?: return CodexProtocol.error(
                CodexErrorCode.STALE_FRAME,
                "Unknown or expired baseFrameId: $baseId",
            )
        } else {
            UiRefRegistry.latest() ?: return CodexProtocol.error(
                CodexErrorCode.NOT_FOUND,
                "No previous UI snapshot is available",
            )
        }
        val tree = collectTree(service, UiTreeOptions(assignRefs = true), newFrameId())
            ?: return unavailable("diff")
        val snapshot = tree.snapshot
        foregroundError(snapshot, args)?.let { return it }
        registerSnapshot(snapshot)
        UiSnapshotDiff.diff(base, snapshot, (args["limit"]?.toIntOrNull() ?: 50).coerceIn(1, 200))
    } catch (exception: CodexToolException) {
        codexError(exception)
    } catch (exception: Exception) {
        CodexProtocol.error(CodexErrorCode.INTERNAL_ERROR, exception.message ?: exception.javaClass.simpleName)
    }
    }

    fun getText(context: Context, service: CodexAccessibilityService, args: Map<String, String>): JSONObject {
        return try {
        val resolved = resolveLiveNode(service, args)
        if (resolved.error != null) return resolved.error
        val info = resolved.nodeInfo!!
        val node = resolved.node!!
        val result = JSONObject()
            .put("ok", true)
            .put("action", "get_text")
            .put("text", info.text?.toString() ?: JSONObject.NULL)
            .put("description", info.contentDescription?.toString() ?: JSONObject.NULL)
            .put("hint", if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                info.hintText?.toString() ?: JSONObject.NULL
            } else {
                JSONObject.NULL
            })
            .put("editable", info.isEditable)
            .put("focused", info.isFocused)
            .put("password", info.isPassword)
            .put("ref", node.ref ?: JSONObject.NULL)
            .put("frameId", resolved.frameId ?: JSONObject.NULL)
            .put("node", nodeJson(node, resolved.snapshot!!))
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.JELLY_BEAN_MR2) {
            result.put("selectionStart", info.textSelectionStart)
                .put("selectionEnd", info.textSelectionEnd)
        }
        result
    } catch (exception: CodexToolException) {
        codexError(exception)
    } catch (exception: Exception) {
        CodexProtocol.error(CodexErrorCode.INTERNAL_ERROR, exception.message ?: exception.javaClass.simpleName)
    }
    }

    fun clearText(context: Context, service: CodexAccessibilityService, args: Map<String, String>): JSONObject {
        val mutable = LinkedHashMap(args)
        mutable["text"] = ""
        return service.inputText(mutable).put("action", "clear_text")
    }

    fun replaceText(context: Context, service: CodexAccessibilityService, args: Map<String, String>): JSONObject {
        val text = args["text"] ?: return CodexProtocol.error(CodexErrorCode.INVALID_ARGUMENT, "Missing text argument")
        return service.inputText(args).put("action", "replace_text").put("expectedText", text)
    }

    fun selectText(context: Context, service: CodexAccessibilityService, args: Map<String, String>): JSONObject {
        return try {
        val start = args["start"]?.toIntOrNull()
            ?: return CodexProtocol.error(CodexErrorCode.INVALID_ARGUMENT, "Missing start argument")
        val end = args["end"]?.toIntOrNull()
            ?: return CodexProtocol.error(CodexErrorCode.INVALID_ARGUMENT, "Missing end argument")
        if (start < 0 || end < 0) {
            return CodexProtocol.error(CodexErrorCode.INVALID_ARGUMENT, "Selection range must be non-negative")
        }
        val resolved = resolveLiveNode(service, args)
        if (resolved.error != null) return resolved.error
        val info = resolved.nodeInfo!!
        val result = service.runOnMainThread {
            if (!info.isEditable) {
                return@runOnMainThread CodexProtocol.error(CodexErrorCode.NOT_EDITABLE, "Selected node is not editable")
            }
            info.performAction(AccessibilityNodeInfo.ACTION_FOCUS)
            val bundle = android.os.Bundle().apply {
                putInt(AccessibilityNodeInfo.ACTION_ARGUMENT_SELECTION_START_INT, start)
                putInt(AccessibilityNodeInfo.ACTION_ARGUMENT_SELECTION_END_INT, end)
            }
            val accepted = info.performAction(AccessibilityNodeInfo.ACTION_SET_SELECTION, bundle)
            if (!accepted) {
                return@runOnMainThread CodexProtocol.error(
                    CodexErrorCode.ACCESSIBILITY_ERROR,
                    "UI node rejected selection action",
                ).put("executed", false).put("verified", false)
            }
            info.refresh()
            val observedStart = info.textSelectionStart
            val observedEnd = info.textSelectionEnd
            val verified = observedStart == start && observedEnd == end
            JSONObject()
                .put("ok", true)
                .put("action", "select_text")
                .put("executed", true)
                .put("verified", verified)
                .put("selectionStart", start)
                .put("selectionEnd", end)
                .put("observedSelectionStart", observedStart)
                .put("observedSelectionEnd", observedEnd)
                .put("reason", if (verified) {
                    "Selection range confirmed by node readback"
                } else {
                    "Selection action dispatched but readback differs"
                })
        }
        result.put("ref", resolved.node?.ref ?: JSONObject.NULL)
            .put("frameId", resolved.frameId ?: JSONObject.NULL)
    } catch (exception: CodexToolException) {
        codexError(exception)
    } catch (exception: Exception) {
        CodexProtocol.error(CodexErrorCode.INTERNAL_ERROR, exception.message ?: exception.javaClass.simpleName)
    }
    }

    fun submit(context: Context, service: CodexAccessibilityService, args: Map<String, String>): JSONObject {
        return try {
        val before = currentFingerprint(service)
        val resolved = resolveLiveNode(service, args, allowFocused = true)
        if (resolved.error != null) return resolved.error
        val info = resolved.nodeInfo!!
        val targetPackage = args["targetPackage"]
        val waitMs = (args["waitMs"]?.toLongOrNull() ?: DEFAULT_WAIT_MS).coerceIn(0L, MAX_WAIT_MS)
        val accessibilityResult = service.runOnMainThread {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                if (!info.isFocused) {
                    info.performAction(AccessibilityNodeInfo.ACTION_FOCUS)
                    info.performAction(AccessibilityNodeInfo.ACTION_CLICK)
                }
                info.performAction(AccessibilityNodeInfo.AccessibilityAction.ACTION_IME_ENTER.id)
            } else {
                false
            }
        }
        val executedViaAccessibility = accessibilityResult
        var backend = "accessibility"
        var performed = accessibilityResult
        if (!performed) {
            val adb = runAdbKey(context, "KEYCODE_ENTER")
            backend = "adb"
            performed = adb.optBoolean("ok", false)
            if (!performed) {
                return CodexProtocol.error(
                    CodexErrorCode.BACKEND_UNAVAILABLE,
                    "Ime enter action and ADB ENTER fallback both failed",
                    extra = JSONObject().put("adb", adb),
                ).put("executed", false).put("verified", false)
            }
        }
        val after = awaitSnapshotChange(service, before, waitMs)
        val changed = after?.fingerprint != null && after.fingerprint != before
        JSONObject()
            .put("ok", true)
            .put("action", "submit")
            .put("backend", backend)
            .put("executed", performed)
            .put("verified", changed)
            .put("changed", changed)
            .put("reason", if (changed) "UI changed after submit action" else "Submit dispatched; no UI state change observed")
            .apply {
                if (targetPackage != null) put("targetPackage", targetPackage)
                after?.let { put("afterFingerprint", it.fingerprint).put("frameId", it.frameId) }
                if (resolved.frameId != null) put("sourceFrameId", resolved.frameId)
            }
    } catch (exception: CodexToolException) {
        codexError(exception)
    } catch (exception: Exception) {
        CodexProtocol.error(CodexErrorCode.INTERNAL_ERROR, exception.message ?: exception.javaClass.simpleName)
    }
    }

    fun pressKey(context: Context, service: CodexAccessibilityService, args: Map<String, String>): JSONObject {
        val key = (args["key"] ?: "").trim().lowercase()
        if (key.isEmpty()) {
            return CodexProtocol.error(CodexErrorCode.INVALID_ARGUMENT, "Missing key argument")
        }
        val waitMs = (args["waitMs"]?.toLongOrNull() ?: 500L).coerceIn(0L, MAX_WAIT_MS)
        val before = currentFingerprint(service)
        val globalActions = mapOf(
            "back" to AccessibilityServiceConstants.GLOBAL_BACK,
            "home" to AccessibilityServiceConstants.GLOBAL_HOME,
            "recents" to AccessibilityServiceConstants.GLOBAL_RECENTS,
            "app_switch" to AccessibilityServiceConstants.GLOBAL_RECENTS,
            "notifications" to AccessibilityServiceConstants.GLOBAL_NOTIFICATIONS,
            "quick_settings" to AccessibilityServiceConstants.GLOBAL_QUICK_SETTINGS,
        )
        var backend = "accessibility"
        var executed = false
        val globalAction = globalActions[key]
        if (globalAction != null) {
            executed = service.runOnMainThread {
                performGlobalActionSafely(service, globalAction)
            }
        } else if (key == "lock" || key == "lock_screen") {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
                executed = service.runOnMainThread {
                    performGlobalActionSafely(service, AccessibilityServiceConstants.GLOBAL_LOCK_SCREEN)
                }
            }
        } else if (key == "dismiss_notifications") {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                executed = service.runOnMainThread {
                    performGlobalActionSafely(service, AccessibilityServiceConstants.GLOBAL_DISMISS_NOTIFICATIONS)
                }
            }
        }
        if (!executed) {
            val keyCode = keyEventCode(key)
            if (keyCode == null) {
                return CodexProtocol.error(
                    CodexErrorCode.UNSUPPORTED_OPERATION,
                    "Unsupported key or Android version: $key",
                ).put("executed", false).put("verified", false)
            }
            val adb = runAdbKey(context, keyCode)
            backend = "adb"
            executed = adb.optBoolean("ok", false)
            if (!executed) {
                return adb
                    .put("ok", false)
                    .put("action", "press_key")
                    .put("errorCode", CodexErrorCode.BACKEND_UNAVAILABLE.wire)
                    .put("executed", false)
                    .put("verified", false)
                    .put("error", adb.optString("error").ifBlank { "ADB keyevent failed" })
            }
        }
        val after = awaitSnapshotChange(service, before, waitMs)
        val changed = after != null && after.fingerprint != before
        return JSONObject()
            .put("ok", true)
            .put("action", "press_key")
            .put("key", key)
            .put("backend", backend)
            .put("executed", executed)
            .put("verified", changed)
            .put("changed", changed)
            .put("reason", if (changed) "UI changed after key event" else "Key event dispatched; no UI change observed")
            .apply {
                after?.let { put("frameId", it.frameId).put("afterFingerprint", it.fingerprint) }
            }
    }

    private fun performGlobalActionSafely(
        service: CodexAccessibilityService,
        action: Int,
    ): Boolean = service.runOnMainThread { service.performGlobalAction(action) }

    internal fun runAdbKey(context: Context, keyCode: String): JSONObject {
        val result = AdbServerClient.exec("input keyevent $keyCode", timeoutMs = 5000, maxOutputBytes = 32 * 1024)
        val ok = result.exitCode == 0 && !result.timedOut
        return JSONObject()
            .put("ok", ok)
            .put("backend", "adb")
            .put("exitCode", result.exitCode ?: JSONObject.NULL)
            .put("timedOut", result.timedOut)
            .put("output", result.outputText.take(4096))
            .apply { if (!ok) put("error", "ADB input keyevent failed") }
    }

    private fun keyEventCode(key: String): String? = when (key) {
        "enter", "return", "done", "go", "send", "search" -> "KEYCODE_ENTER"
        "delete", "backspace" -> "KEYCODE_DEL"
        "forward_delete" -> "KEYCODE_FORWARD_DEL"
        "tab" -> "KEYCODE_TAB"
        "escape", "esc" -> "KEYCODE_ESCAPE"
        "menu" -> "KEYCODE_MENU"
        "volume_up" -> "KEYCODE_VOLUME_UP"
        "volume_down" -> "KEYCODE_VOLUME_DOWN"
        "mute", "volume_mute" -> "KEYCODE_VOLUME_MUTE"
        "power" -> "KEYCODE_POWER"
        "camera" -> "KEYCODE_CAMERA"
        "dpad_up" -> "KEYCODE_DPAD_UP"
        "dpad_down" -> "KEYCODE_DPAD_DOWN"
        "dpad_left" -> "KEYCODE_DPAD_LEFT"
        "dpad_right" -> "KEYCODE_DPAD_RIGHT"
        "dpad_center", "dpad_ok" -> "KEYCODE_DPAD_CENTER"
        "move_home" -> "KEYCODE_MOVE_HOME"
        "move_end" -> "KEYCODE_MOVE_END"
        "page_up" -> "KEYCODE_PAGE_UP"
        "page_down" -> "KEYCODE_PAGE_DOWN"
        else -> null
    }

    fun recents(context: Context, service: CodexAccessibilityService, args: Map<String, String>): JSONObject =
        service.globalAction(AccessibilityServiceConstants.GLOBAL_RECENTS, "recents", args)

    fun notifications(context: Context, service: CodexAccessibilityService, args: Map<String, String>): JSONObject =
        service.globalAction(AccessibilityServiceConstants.GLOBAL_NOTIFICATIONS, "notifications", args)

    fun quickSettings(context: Context, service: CodexAccessibilityService, args: Map<String, String>): JSONObject =
        service.globalAction(AccessibilityServiceConstants.GLOBAL_QUICK_SETTINGS, "quick_settings", args)

    fun dismissNotifications(context: Context, service: CodexAccessibilityService, args: Map<String, String>): JSONObject {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.S) {
            return CodexProtocol.error(
                CodexErrorCode.UNSUPPORTED_SDK,
                "ui.dismiss_notifications requires Android 12 (API 31) or newer",
            )
        }
        return service.globalAction(AccessibilityServiceConstants.GLOBAL_DISMISS_NOTIFICATIONS, "dismiss_notifications", args)
    }

    fun lockScreen(context: Context, service: CodexAccessibilityService, args: Map<String, String>): JSONObject {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.P) {
            return CodexProtocol.error(
                CodexErrorCode.UNSUPPORTED_SDK,
                "ui.lock_screen requires Android 9 (API 28) or newer",
            )
        }
        return service.globalAction(AccessibilityServiceConstants.GLOBAL_LOCK_SCREEN, "lock_screen", args)
    }

    // --- waiting -----------------------------------------------------------

    fun waitChanged(context: Context, service: CodexAccessibilityService, args: Map<String, String>): JSONObject {
        val timeoutMs = waitTimeout(args, 5000L)
        val pollMs = (args["pollMs"]?.toLongOrNull() ?: 100L).coerceIn(20L, 2000L)
        val baseFrameId = args["baseFrameId"]?.takeIf { it.isNotBlank() }
        val explicitBase = baseFrameId?.let { UiRefRegistry.get(it) }
        if (baseFrameId != null && explicitBase == null) {
            return CodexProtocol.error(CodexErrorCode.STALE_FRAME, "Unknown or expired baseFrameId: $baseFrameId")
        }
        val initial = collectSnapshot(service, assignRefs = false, frameId = newFrameId())
            ?: return unavailable("wait_changed")
        foregroundError(initial, args)?.let { return it }
        val baseFingerprint = explicitBase?.fingerprint ?: initial.fingerprint
        val started = System.currentTimeMillis()
        val deadline = started + timeoutMs
        while (true) {
            val sequence = CodexEventBus.currentSequence()
            val tree = collectTree(service, UiTreeOptions(assignRefs = true), newFrameId())
                ?: return unavailable("wait_changed")
            val snapshot = tree.snapshot
            foregroundError(snapshot, args)?.let { return it }
            if (snapshot.fingerprint != baseFingerprint) {
                registerSnapshot(snapshot)
                return JSONObject()
                    .put("ok", true)
                    .put("changed", true)
                    .put("baseFrameId", baseFrameId ?: JSONObject.NULL)
                    .put("frameId", snapshot.frameId)
                    .put("fingerprintBefore", baseFingerprint)
                    .put("fingerprintAfter", snapshot.fingerprint)
                    .put("package", snapshot.packageName ?: JSONObject.NULL)
                    .put("durationMs", System.currentTimeMillis() - started)
            }
            val remaining = deadline - System.currentTimeMillis()
            if (remaining <= 0) {
                return CodexProtocol.error(
                    CodexErrorCode.TIMEOUT,
                    "UI did not change within ${timeoutMs}ms",
                ).put("changed", false)
                    .put("timeoutMs", timeoutMs)
                    .put("frameId", snapshot.frameId)
                    .put("fingerprint", snapshot.fingerprint)
                    .put("package", snapshot.packageName ?: JSONObject.NULL)
                    .put("durationMs", System.currentTimeMillis() - started)
            }
            CodexEventBus.awaitSequenceAfter(sequence, minOf(pollMs, remaining))
        }
    }

    fun waitStable(context: Context, service: CodexAccessibilityService, args: Map<String, String>): JSONObject {
        val stableMs = (args["stableMs"]?.toLongOrNull() ?: 500L).coerceIn(50L, 10_000L)
        val timeoutMs = waitTimeout(args, 5000L)
        val pollMs = (args["pollMs"]?.toLongOrNull() ?: 100L).coerceIn(20L, 2000L)
        val started = System.currentTimeMillis()
        val deadline = started + timeoutMs
        var sequence = CodexEventBus.currentSequence()
        var lastSnapshot = collectSnapshot(service, assignRefs = true, frameId = newFrameId())
            ?: return unavailable("wait_stable")
        foregroundError(lastSnapshot, args)?.let { return it }
        var stableSince = started
        while (true) {
            val wait = minOf(pollMs, maxOf(0L, deadline - System.currentTimeMillis()))
            if (wait > 0) CodexEventBus.awaitSequenceAfter(sequence, wait)
            sequence = CodexEventBus.currentSequence()
            val snapshot = collectSnapshot(service, assignRefs = true, frameId = newFrameId())
                ?: return unavailable("wait_stable")
            foregroundError(snapshot, args)?.let { return it }
            val now = System.currentTimeMillis()
            if (snapshot.fingerprint != lastSnapshot.fingerprint) {
                lastSnapshot = snapshot
                stableSince = now
            } else if (now - stableSince >= stableMs) {
                registerSnapshot(snapshot)
                return JSONObject()
                    .put("ok", true)
                    .put("stable", true)
                    .put("stableMs", stableMs)
                    .put("elapsedMs", now - started)
                    .put("frameId", snapshot.frameId)
                    .put("fingerprint", snapshot.fingerprint)
                    .put("package", snapshot.packageName ?: JSONObject.NULL)
            }
            if (now >= deadline) {
                return CodexProtocol.error(
                    CodexErrorCode.TIMEOUT,
                    "UI did not remain stable for ${stableMs}ms within ${timeoutMs}ms",
                ).put("stable", false)
                    .put("stableMs", stableMs)
                    .put("elapsedMs", now - started)
                    .put("frameId", snapshot.frameId)
                    .put("fingerprint", snapshot.fingerprint)
            }
        }
    }

    fun waitAppeared(context: Context, service: CodexAccessibilityService, args: Map<String, String>): JSONObject =
        waitForSelector(service, args, expectPresent = true)

    fun waitDisappeared(context: Context, service: CodexAccessibilityService, args: Map<String, String>): JSONObject =
        waitForSelector(service, args, expectPresent = false)

    private fun waitForSelector(
        service: CodexAccessibilityService,
        args: Map<String, String>,
        expectPresent: Boolean,
    ): JSONObject {
        if (!CodexSelector.hasSelector(args)) {
            return CodexProtocol.error(CodexErrorCode.INVALID_ARGUMENT, "A selector is required")
        }
        val selector = try {
            parseSelector(args)
        } catch (exception: CodexToolException) {
            return codexError(exception)
        }
        val timeoutMs = waitTimeout(args, 5000L)
        val pollMs = (args["pollMs"]?.toLongOrNull() ?: 100L).coerceIn(20L, 2000L)
        val started = System.currentTimeMillis()
        val deadline = started + timeoutMs
        while (true) {
            val sequence = CodexEventBus.currentSequence()
            val frameId = newFrameId()
            val tree = collectTree(service, UiTreeOptions(assignRefs = true), frameId)
                ?: return unavailable(if (expectPresent) "wait_appeared" else "wait_disappeared")
            val snapshot = tree.snapshot
            foregroundError(snapshot, args)?.let { return it }
            val matches = selector.select(snapshot, MAX_NODES)
            val present = matches.isNotEmpty()
            if ((expectPresent && present) || (!expectPresent && !present)) {
                registerSnapshot(snapshot)
                val result = JSONObject()
                    .put("ok", true)
                    .put("appeared", expectPresent)
                    .put("disappeared", !expectPresent)
                    .put("present", present)
                    .put("count", matches.size)
                    .put("elapsedMs", System.currentTimeMillis() - started)
                    .put("frameId", snapshot.frameId)
                    .put("fingerprint", snapshot.fingerprint)
                    .put("package", snapshot.packageName ?: JSONObject.NULL)
                if (present) {
                    val chosen = matches.firstOrNull()
                    result.put("matched", if (chosen != null) nodeJson(chosen, snapshot) else JSONObject.NULL)
                        .put("ref", chosen?.ref ?: JSONObject.NULL)
                }
                return result
            }
            val remaining = deadline - System.currentTimeMillis()
            if (remaining <= 0) {
                return CodexProtocol.error(
                    CodexErrorCode.TIMEOUT,
                    if (expectPresent) "Selector did not appear within ${timeoutMs}ms"
                    else "Selector did not disappear within ${timeoutMs}ms",
                ).put("present", present)
                    .put("timeoutMs", timeoutMs)
                    .put("elapsedMs", System.currentTimeMillis() - started)
                    .put("frameId", snapshot.frameId)
            }
            CodexEventBus.awaitSequenceAfter(sequence, minOf(pollMs, remaining))
        }
    }

    fun waitPackage(context: Context, service: CodexAccessibilityService, args: Map<String, String>): JSONObject {
        val expected = args["package"]?.takeIf { it.isNotBlank() }
            ?: return CodexProtocol.error(CodexErrorCode.INVALID_ARGUMENT, "Missing package argument")
        if (!expected.matches(Regex("[A-Za-z][A-Za-z0-9_]*(\\.[A-Za-z0-9_]+)+"))) {
            return CodexProtocol.error(CodexErrorCode.INVALID_ARGUMENT, "Invalid package argument")
        }
        val absent = args["absent"]?.lowercase()?.toBooleanStrictOrNull() ?: false
        val timeoutMs = waitTimeout(args, 5000L)
        val pollMs = (args["pollMs"]?.toLongOrNull() ?: 100L).coerceIn(20L, 2000L)
        val started = System.currentTimeMillis()
        val deadline = started + timeoutMs
        while (true) {
            val sequence = CodexEventBus.currentSequence()
            val snapshot = collectSnapshot(service, assignRefs = false, frameId = newFrameId())
                ?: return unavailable("wait_package")
            val current = snapshot.packageName
            val matched = if (absent) current != expected else current == expected
            if (matched) {
                return JSONObject()
                    .put("ok", true)
                    .put("package", current ?: JSONObject.NULL)
                    .put("expectedPackage", expected)
                    .put("absent", absent)
                    .put("elapsedMs", System.currentTimeMillis() - started)
                    .put("frameId", snapshot.frameId)
                    .put("fingerprint", snapshot.fingerprint)
            }
            val remaining = deadline - System.currentTimeMillis()
            if (remaining <= 0) {
                return CodexProtocol.error(
                    CodexErrorCode.TIMEOUT,
                    "Foreground package condition was not met within ${timeoutMs}ms",
                ).put("package", current ?: JSONObject.NULL)
                    .put("expectedPackage", expected)
                    .put("absent", absent)
                    .put("timeoutMs", timeoutMs)
                    .put("frameId", snapshot.frameId)
            }
            CodexEventBus.awaitSequenceAfter(sequence, minOf(pollMs, remaining))
        }
    }

    // --- helpers -----------------------------------------------------------

    internal fun parseSelector(args: Map<String, String>): UiSelector {
        return try {
            CodexSelector.parse(args)
        } catch (exception: CodexToolException) {
            throw exception
        } catch (exception: Exception) {
            throw CodexToolException(
                CodexErrorCode.INVALID_ARGUMENT,
                exception.message ?: "Invalid selector",
            )
        }
    }

    internal fun codexError(exception: CodexToolException): JSONObject =
        CodexProtocol.error(exception.code, exception.message ?: exception.code.wire, exception.details)

    internal fun waitTimeout(args: Map<String, String>, default: Long): Long =
        (args["timeoutMs"]?.toLongOrNull() ?: default).coerceIn(1L, 60_000L)

    private fun currentFingerprint(service: CodexAccessibilityService): String? =
        collectSnapshot(service, assignRefs = false, frameId = newFrameId())?.fingerprint

    private fun awaitSnapshotChange(
        service: CodexAccessibilityService,
        before: String?,
        waitMs: Long,
    ): UiSnapshot? {
        val deadline = System.currentTimeMillis() + waitMs
        while (true) {
            val sequence = CodexEventBus.currentSequence()
            val snapshot = collectSnapshot(service, assignRefs = true, frameId = newFrameId())
            if (snapshot != null && (before == null || snapshot.fingerprint != before)) {
                registerSnapshot(snapshot)
                return snapshot
            }
            val remaining = deadline - System.currentTimeMillis()
            if (remaining <= 0) {
                if (snapshot != null) registerSnapshot(snapshot)
                return snapshot
            }
            CodexEventBus.awaitSequenceAfter(sequence, minOf(100L, remaining))
        }
    }

    private fun collectSnapshot(
        service: CodexAccessibilityService,
        assignRefs: Boolean,
        frameId: String,
        options: UiTreeOptions = UiTreeOptions(assignRefs = assignRefs),
    ): UiSnapshot? = collectTree(service, options.copy(assignRefs = assignRefs), frameId)?.snapshot

    private data class LiveNodeResolution(
        val node: UiNode? = null,
        val nodeInfo: AccessibilityNodeInfo? = null,
        val snapshot: UiSnapshot? = null,
        val frameId: String? = null,
        val error: JSONObject? = null,
    )

    private fun resolveLiveNode(
        service: CodexAccessibilityService,
        args: Map<String, String>,
        allowFocused: Boolean = false,
    ): LiveNodeResolution {
        val tree = collectTree(service, UiTreeOptions(assignRefs = true), newFrameId())
            ?: return LiveNodeResolution(error = unavailable("ui_node"))
        val snapshot = tree.snapshot
        foregroundError(snapshot, args)?.let { return LiveNodeResolution(error = it) }
        val ref = args["ref"]?.takeIf { it.isNotBlank() }
        if (ref != null) {
            val resolution = UiRefRegistry.resolve(ref, args["frameId"]?.takeIf { it.isNotBlank() }, snapshot)
            resolution.error?.let { return LiveNodeResolution(error = codexError(it)) }
            val node = resolution.node!!
            val info = tree.nodeInfos.getOrNull(node.index)
                ?: return LiveNodeResolution(error = CodexProtocol.error(CodexErrorCode.ACCESSIBILITY_ERROR, "Referenced node is unavailable"))
            return LiveNodeResolution(node, info, resolution.frame ?: snapshot, resolution.frame?.frameId, null)
        }
        if (CodexSelector.hasSelector(args)) {
            val selector = try {
                parseSelector(args)
            } catch (exception: CodexToolException) {
                return LiveNodeResolution(error = codexError(exception))
            }
            val matches = selector.select(snapshot, MAX_NODES)
            if (matches.isEmpty()) {
                return LiveNodeResolution(
                    error = CodexProtocol.error(CodexErrorCode.NOT_FOUND, "No visible UI node matched the selector"),
                )
            }
            val chosen = when {
                selector.candidateIndex != null -> matches.getOrNull(selector.candidateIndex!!)
                    ?: return LiveNodeResolution(
                        error = CodexProtocol.error(CodexErrorCode.INVALID_ARGUMENT, "Selector index is out of range"),
                    )
                matches.size > 1 -> {
                    val candidates = JSONArray()
                    matches.take(MAX_CANDIDATES).forEachIndexed { index, item ->
                        candidates.put(nodeJson(item, snapshot).put("index", index))
                    }
                    return LiveNodeResolution(
                        error = CodexProtocol.error(
                            CodexErrorCode.AMBIGUOUS_SELECTOR,
                            "Selector matched multiple visible UI nodes",
                            extra = JSONObject().put("candidates", candidates).put("count", matches.size),
                        ),
                    )
                }
                else -> matches.single()
            }
            registerSnapshot(snapshot)
            val info = tree.nodeInfos.getOrNull(chosen.index)
                ?: return LiveNodeResolution(error = CodexProtocol.error(CodexErrorCode.ACCESSIBILITY_ERROR, "Selected node is unavailable"))
            return LiveNodeResolution(chosen, info, snapshot, snapshot.frameId, null)
        }
        if (allowFocused) {
            val focused = snapshot.nodes.firstOrNull { it.visible && it.focused && it.editable }
                ?: snapshot.nodes.firstOrNull { it.visible && it.focused }
                ?: return LiveNodeResolution(
                    error = CodexProtocol.error(CodexErrorCode.NOT_FOUND, "No focused node is available"),
                )
            val info = tree.nodeInfos.getOrNull(focused.index)
                ?: return LiveNodeResolution(error = CodexProtocol.error(CodexErrorCode.ACCESSIBILITY_ERROR, "Focused node is unavailable"))
            return LiveNodeResolution(focused, info, snapshot, snapshot.frameId, null)
        }
        return LiveNodeResolution(
            error = CodexProtocol.error(CodexErrorCode.INVALID_ARGUMENT, "ref or selector is required"),
        )
    }

    private object AccessibilityServiceConstants {
        const val GLOBAL_BACK = android.accessibilityservice.AccessibilityService.GLOBAL_ACTION_BACK
        const val GLOBAL_HOME = android.accessibilityservice.AccessibilityService.GLOBAL_ACTION_HOME
        const val GLOBAL_RECENTS = android.accessibilityservice.AccessibilityService.GLOBAL_ACTION_RECENTS
        const val GLOBAL_NOTIFICATIONS = android.accessibilityservice.AccessibilityService.GLOBAL_ACTION_NOTIFICATIONS
        const val GLOBAL_QUICK_SETTINGS = android.accessibilityservice.AccessibilityService.GLOBAL_ACTION_QUICK_SETTINGS
        const val GLOBAL_LOCK_SCREEN = android.accessibilityservice.AccessibilityService.GLOBAL_ACTION_LOCK_SCREEN
        const val GLOBAL_DISMISS_NOTIFICATIONS =
            android.accessibilityservice.AccessibilityService.GLOBAL_ACTION_DISMISS_NOTIFICATION_SHADE
    }
}