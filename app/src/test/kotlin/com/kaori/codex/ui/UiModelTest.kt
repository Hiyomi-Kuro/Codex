package com.kaori.codex.ui

import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class UiModelTest {
    @Test
    fun assignsDeterministicRefsAndCompactLines() {
        val nodes = listOf(
            node(0, className = "android.widget.FrameLayout", bounds = UiBounds(0, 0, 1000, 2000), clickable = false),
            node(1, className = "android.widget.Button", text = "搜索", bounds = UiBounds(10, 20, 200, 80), clickable = true),
            node(2, className = "android.widget.EditText", text = "输入关键词", bounds = UiBounds(10, 100, 900, 160), editable = true, focused = true),
            node(3, className = "android.widget.TextView", text = "搜索结果", bounds = UiBounds(10, 200, 400, 240)),
            node(4, className = "android.widget.Button", text = "确定", bounds = UiBounds(10, 300, 200, 360), clickable = true),
            node(5, className = "android.widget.CheckBox", text = "记住设置", bounds = UiBounds(10, 400, 400, 460), clickable = true, checkable = true, checked = true),
            node(6, className = "android.view.View", bounds = UiBounds(0, 0, 0, 0), visible = false),
        ).mapIndexed { index, item -> item.copy(index = index, parentIndex = if (index == 0) null else 0) }
        val withRefs = UiSnapshotBuilder.assignRefs(nodes)
        val snapshot = snapshot(withRefs)
        assertEquals("e1", snapshot.nodeByIndex(1)!!.ref)
        assertEquals("e2", snapshot.nodeByIndex(2)!!.ref)
        assertEquals("e5", snapshot.nodeByIndex(5)!!.ref)
        assertNull(snapshot.nodeByIndex(0)!!.ref)
        assertNull(snapshot.nodeByIndex(6)!!.ref)

        assertTrue(snapshot.nodeByIndex(1)!!.compactLine().startsWith("[e1] Button \"搜索\""))
        assertTrue(snapshot.nodeByIndex(2)!!.compactLine().contains("focused"))
        assertTrue(snapshot.nodeByIndex(5)!!.compactLine().contains("checked"))
        assertTrue(snapshot.nodeByIndex(4)!!.compactLine().contains("enabled"))
        assertEquals(
            "[e5] CheckBox \"记住设置\" checked enabled",
            snapshot.nodeByIndex(5)!!.compactLine(),
        )
    }

    @Test
    fun treeRelationshipsAndTraversalWork() {
        val nodes = listOf(
            node(0, className = "Root", bounds = UiBounds(0, 0, 1000, 2000), parentIndex = null),
            node(1, className = "Container", bounds = UiBounds(0, 0, 1000, 1000), parentIndex = 0),
            node(2, className = "Button", text = "A", bounds = UiBounds(0, 0, 100, 100), parentIndex = 1, clickable = true),
            node(3, className = "Button", text = "B", bounds = UiBounds(100, 0, 200, 100), parentIndex = 1, clickable = true),
        )
        val snapshot = snapshot(nodes)
        assertEquals(listOf(2, 3), snapshot.childrenOf(snapshot.nodeByIndex(1)!!).map { it.index })
        assertEquals(listOf(1, 0), snapshot.ancestorsOf(snapshot.nodeByIndex(2)!!).map { it.index })
        assertEquals(listOf(2, 3), snapshot.descendantsOf(snapshot.nodeByIndex(1)!!).map { it.index })
        assertEquals(listOf(3), snapshot.siblingsOf(snapshot.nodeByIndex(2)!!).map { it.index })
    }

    @Test
    fun snapshotDiffDetectsAddedRemovedChangedAndDuplicateDuplicates() {
        val base = snapshot(
            listOf(
                node(0, className = "Button", text = "保存", bounds = UiBounds(0, 0, 100, 50), clickable = true, enabled = true),
                node(1, className = "TextView", text = "旧结果", bounds = UiBounds(0, 60, 200, 90)),
                node(2, className = "TextView", text = "重复", bounds = UiBounds(0, 100, 100, 120)),
                node(3, className = "TextView", text = "重复", bounds = UiBounds(0, 100, 100, 120)),
            ),
            fingerprint = "fp-a",
        )
        val current = snapshot(
            listOf(
                node(0, className = "Button", text = "保存", bounds = UiBounds(0, 0, 100, 50), clickable = true, enabled = false),
                node(1, className = "TextView", text = "新结果", bounds = UiBounds(0, 60, 200, 90)),
                node(2, className = "TextView", text = "重复", bounds = UiBounds(0, 100, 100, 120)),
            ),
            fingerprint = "fp-b",
        )
        val diff = UiSnapshotDiff.diff(base, current, limit = 10)
        assertEquals(true, diff.optBoolean("changed"))
        assertEquals("fp-a", diff.optString("fingerprintBefore"))
        assertEquals("fp-b", diff.optString("fingerprintAfter"))
        assertTrue(diff.optInt("changedCount") >= 1)
        assertTrue(diff.optInt("addedCount") >= 1)
        assertTrue(diff.optInt("removedCount") >= 1)
        assertTrue(diff.optJSONArray("changedNodes")!!.length() >= 1)
        val changedAttrs = diff.optJSONArray("changedNodes")!!.getJSONObject(0).optJSONArray("changedAttributes")
        assertNotNull(changedAttrs)
        assertTrue((0 until changedAttrs!!.length()).any { changedAttrs.optString(it) == "enabled" })
    }

    @Test
    fun boundsNormalizationAndIntersection() {
        val bounds = UiBounds(100, 200, 500, 600)
        assertEquals(400, bounds.width)
        assertEquals(400, bounds.height)
        val normalized = bounds.normalized(1000, 1000)
        assertEquals(0.1f, normalized.optDouble("left").toFloat(), 0.0001f)
        assertEquals(0.6f, normalized.optDouble("bottom").toFloat(), 0.0001f)
        assertTrue(bounds.intersects(UiBounds(400, 500, 800, 800)))
        assertFalse(bounds.intersects(UiBounds(500, 600, 800, 800)))
        assertTrue(bounds.contains(UiBounds(200, 300, 300, 400)))
    }

    private fun node(
        index: Int,
        className: String? = "android.widget.TextView",
        text: String? = null,
        description: String? = null,
        resource: String? = null,
        bounds: UiBounds = UiBounds(0, 0, 100, 100),
        clickable: Boolean = false,
        editable: Boolean = false,
        enabled: Boolean = true,
        checkable: Boolean = false,
        checked: Boolean = false,
        focused: Boolean = false,
        scrollable: Boolean = false,
        visible: Boolean = true,
        parentIndex: Int? = null,
    ): UiNode = UiNode(
        index = index,
        className = className,
        text = text,
        description = description,
        resource = resource,
        packageName = "com.example.app",
        bounds = bounds,
        clickable = clickable,
        editable = editable,
        enabled = enabled,
        checkable = checkable,
        checked = checked,
        focused = focused,
        scrollable = scrollable,
        visible = visible,
        parentIndex = parentIndex,
        windowId = 7,
    )

    private fun snapshot(
        nodes: List<UiNode>,
        fingerprint: String = "fp",
    ): UiSnapshot = UiSnapshot(
        frameId = "frame-test",
        packageName = "com.example.app",
        className = "Main",
        windowId = 7,
        fingerprint = fingerprint,
        rotation = 0,
        displayWidth = 1000,
        displayHeight = 2000,
        nodes = nodes,
    )
}
