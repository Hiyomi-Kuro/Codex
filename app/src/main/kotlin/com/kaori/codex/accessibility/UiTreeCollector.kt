package com.kaori.codex.accessibility

import android.graphics.Rect
import android.os.Build
import android.view.accessibility.AccessibilityNodeInfo
import com.kaori.codex.bridge.CodexAccessibilityService
import com.kaori.codex.bridge.DisplayGeometry
import com.kaori.codex.ui.UiBounds
import com.kaori.codex.ui.UiNode
import com.kaori.codex.ui.UiSnapshot
import com.kaori.codex.ui.UiSnapshotBuilder
import java.util.UUID

/** Options controlling bounded accessibility tree traversal. */
data class UiTreeOptions(
    val maxDepth: Int = 32,
    val maxNodes: Int = 600,
    val assignRefs: Boolean = true,
    val maxRefs: Int = 300,
)

/** A snapshot plus the temporary NodeInfo handles from the same traversal (never cached). */
data class CollectedTree(
    val snapshot: UiSnapshot,
    val nodeInfos: List<AccessibilityNodeInfo>,
)

/** Builds immutable UiSnapshot models from AccessibilityNodeInfo trees on the main thread. */
object UiTreeCollector {
    private const val MAX_TEXT_LENGTH = 160

    fun collect(
        service: CodexAccessibilityService,
        root: AccessibilityNodeInfo,
        geometry: DisplayGeometry,
        options: UiTreeOptions = UiTreeOptions(),
        frameId: String = "read-" + UUID.randomUUID().toString().take(8),
        capturedAt: Long = System.currentTimeMillis(),
    ): CollectedTree {
        val nodeInfos = ArrayList<AccessibilityNodeInfo>()
        val nodes = ArrayList<UiNode>()
        val screen = UiBounds(0, 0, geometry.width, geometry.height)
        var truncated = false

        fun visit(node: AccessibilityNodeInfo, depth: Int, parentIndex: Int?): Int? {
            if (nodes.size >= options.maxNodes.coerceIn(1, 600)) {
                truncated = true
                return null
            }
            val bounds = Rect()
            node.getBoundsInScreen(bounds)
            val uiBounds = UiBounds(bounds.left, bounds.top, bounds.right, bounds.bottom)
            val visible = node.isVisibleToUser && !uiBounds.isEmpty && uiBounds.intersects(screen)
            val index = nodes.size
            val childCount = node.childCount
            nodeInfos.add(node)
            nodes.add(
                UiNode(
                    index = index,
                    className = node.className?.toString(),
                    text = node.text?.toString()?.take(MAX_TEXT_LENGTH),
                    description = node.contentDescription?.toString()?.take(MAX_TEXT_LENGTH),
                    resource = node.viewIdResourceName,
                    packageName = node.packageName?.toString(),
                    bounds = uiBounds,
                    clickable = node.isClickable,
                    editable = node.isEditable,
                    enabled = node.isEnabled,
                    checkable = node.isCheckable,
                    checked = node.isChecked,
                    selected = node.isSelected,
                    focused = node.isFocused,
                    scrollable = node.isScrollable,
                    visible = visible,
                    password = node.isPassword,
                    depth = depth,
                    parentIndex = parentIndex,
                    childCount = childCount,
                    hint = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                        node.hintText?.toString()?.take(MAX_TEXT_LENGTH)
                    } else {
                        null
                    },
                    windowId = root.windowId,
                ),
            )
            if (depth < options.maxDepth.coerceIn(1, 32)) {
                for (childIndex in 0 until childCount) {
                    if (nodes.size >= options.maxNodes.coerceIn(1, 600)) {
                        truncated = true
                        break
                    }
                    val child = runCatching { node.getChild(childIndex) }.getOrNull() ?: continue
                    visit(child, depth + 1, index)
                }
            } else if (childCount > 0) {
                truncated = true
            }
            return index
        }

        visit(root, 0, null)
        val packageName = root.packageName?.toString() ?: geometry.packageName
        val windowId = root.windowId
        val fingerprint = UiSnapshotBuilder.fingerprint(
            nodes,
            packageName,
            windowId,
            geometry.rotation,
        )
        val withRefs = if (options.assignRefs) {
            UiSnapshotBuilder.assignRefs(nodes, options.maxRefs.coerceIn(1, 600))
        } else {
            nodes
        }
        val snapshot = UiSnapshot(
            frameId = frameId,
            packageName = packageName,
            className = root.className?.toString(),
            windowId = windowId,
            fingerprint = fingerprint,
            rotation = geometry.rotation,
            displayWidth = geometry.width,
            displayHeight = geometry.height,
            windowLeft = geometry.windowLeft,
            windowTop = geometry.windowTop,
            windowRight = geometry.windowRight,
            windowBottom = geometry.windowBottom,
            capturedAt = capturedAt,
            nodes = withRefs,
            truncated = truncated,
        )
        return CollectedTree(snapshot, nodeInfos)
    }
}
