package com.kaori.codex.ui

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class CodexSelectorTest {
    private val snapshot = UiSnapshot(
        frameId = "f1",
        packageName = "com.example.app",
        className = "Main",
        windowId = 1,
        fingerprint = "fp",
        rotation = 0,
        displayWidth = 1000,
        displayHeight = 2000,
        nodes = listOf(
            node(0, "android.widget.FrameLayout", parent = null, bounds = UiBounds(0, 0, 1000, 2000)),
            node(1, "android.widget.LinearLayout", parent = 0, resource = "com.example.app:id/row", bounds = UiBounds(0, 100, 1000, 300)),
            node(2, "android.widget.TextView", parent = 1, text = "蓝牙", bounds = UiBounds(0, 100, 400, 160)),
            node(3, "android.widget.Switch", parent = 1, text = "开关", checked = true, clickable = true, bounds = UiBounds(800, 100, 1000, 180)),
            node(4, "android.widget.Button", parent = 0, text = "搜索", clickable = true, bounds = UiBounds(0, 400, 200, 480), resource = "com.example.app:id/search"),
            node(5, "android.widget.Button", parent = 0, text = "搜索", clickable = true, bounds = UiBounds(200, 400, 400, 480)),
            node(6, "android.widget.Button", parent = 0, text = "确定", enabled = false, clickable = true, bounds = UiBounds(0, 600, 200, 680)),
            node(7, "android.widget.EditText", parent = 0, text = "输入关键词", editable = true, focused = true, bounds = UiBounds(0, 800, 900, 880)),
            node(8, "android.widget.TextView", parent = 0, text = "隐藏", visible = false, bounds = UiBounds(0, 0, 100, 100)),
            node(9, "android.widget.TextView", parent = 1, description = "设置项", bounds = UiBounds(400, 100, 600, 160)),
        ).mapIndexed { idx, n -> n.copy(index = idx, ref = if (n.visible && !n.bounds.isEmpty) "e${idx + 1}" else null, windowId = 1) },
    )

    @Test
    fun legacyExactFuzzyOrAndCaseSensitivity() {
        assertEquals(listOf(4, 5), select(mapOf("text" to "搜索")).map { it.index })
        assertEquals(emptyList<Int>(), select(mapOf("text" to "搜")).map { it.index })
        assertEquals(listOf(4, 5), select(mapOf("text" to "搜", "fuzzy" to "true")).map { it.index })
        assertEquals(listOf(4, 5), select(mapOf("text" to "搜", "matchMode" to "contains")).map { it.index })
        assertEquals(emptyList<Int>(), select(mapOf("className" to "button", "matchMode" to "contains", "caseSensitive" to "true")).map { it.index })
        assertEquals(listOf(2, 9), select(mapOf("text" to "蓝牙", "description" to "设置项", "mode" to "or")).map { it.index })
        assertEquals(listOf(2, 3), select(mapOf("textRegex" to "^(蓝牙|开关)$")).map { it.index })
        assertEquals(listOf(1), select(mapOf("resourceRegex" to "row$", "classNameRegex" to "Linear", "mode" to "or")).map { it.index })
        assertEquals(listOf(1), select(mapOf("resource" to "row", "fuzzy" to "true")).map { it.index })
        assertEquals(listOf(6), select(mapOf("className" to "android.widget.Button", "enabled" to "false")).map { it.index })
    }

    @Test
    fun stateFlagsAndBoundsFilters() {
        assertEquals(listOf(3), select(mapOf("checked" to "true")).map { it.index })
        assertEquals(listOf(6), select(mapOf("enabled" to "false")).map { it.index })
        assertEquals(listOf(3, 4, 5, 6), select(mapOf("clickable" to "true")).map { it.index })
        assertEquals(listOf(7), select(mapOf("editable" to "true", "focused" to "true")).map { it.index })
        val bounds = org.json.JSONObject().put("left", 0).put("top", 400).put("right", 200).put("bottom", 480).toString()
        assertEquals(listOf(4), select(mapOf("bounds" to bounds)).map { it.index })
        val intersects = org.json.JSONObject().put("left", 300).put("top", 400).put("right", 500).put("bottom", 450)
            .put("mode", "intersects").toString()
        assertEquals(listOf(5), select(mapOf("bounds" to intersects, "className" to "android.widget.Button")).map { it.index })
        assertEquals(listOf(8), select(mapOf("text" to "隐藏", "includeInvisible" to "true")).map { it.index })
        assertEquals(emptyList<Int>(), select(mapOf("text" to "隐藏")).map { it.index })
    }

    @Test
    fun refPackageAndCandidateIndex() {
        assertEquals(listOf(4), select(mapOf("ref" to "e5")).map { it.index })
        val parsed = CodexSelector.parse(mapOf("text" to "搜索", "index" to "1"))
        assertEquals(1, parsed.candidateIndex)
        assertEquals(listOf(4), select(mapOf("package" to "com.example.app", "ref" to "e5")).map { it.index })
        assertEquals(emptyList<Int>(), select(mapOf("package" to "other")).map { it.index })
    }

    @Test
    fun structuredJsonAndRelativeSelectors() {
        val json = org.json.JSONObject()
            .put("and", org.json.JSONArray(listOf(
                org.json.JSONObject().put("className", org.json.JSONObject().put("contains", "Button")),
                org.json.JSONObject().put("text", org.json.JSONObject().put("contains", "搜索")),
            )))
        assertEquals(listOf(4, 5), select(mapOf("selector" to json.toString())).map { it.index })

        assertEquals(
            listOf(3),
            select(mapOf("selector" to org.json.JSONObject()
                .put("className", "android.widget.Switch")
                .put("parent", org.json.JSONObject().put("resource", "com.example.app:id/row"))
                .toString())).map { it.index },
        )
        assertEquals(
            listOf(1),
            select(mapOf("selector" to org.json.JSONObject()
                .put("className", "android.widget.LinearLayout")
                .put("child", org.json.JSONObject().put("text", "蓝牙"))
                .toString())).map { it.index },
        )
        assertEquals(
            listOf(2),
            select(mapOf("selector" to org.json.JSONObject()
                .put("text", "蓝牙")
                .put("ancestor", org.json.JSONObject().put("className", "android.widget.FrameLayout"))
                .put("sibling", org.json.JSONObject()
                    .put("and", org.json.JSONArray(listOf(
                        org.json.JSONObject().put("checked", true),
                    ))))
                .toString())).map { it.index },
        )
        assertEquals(
            listOf(3),
            select(mapOf("selector" to org.json.JSONObject()
                .put("not", org.json.JSONObject().put("className", "android.widget.Button"))
                .put("className", "android.widget.Switch")
                .toString())).map { it.index },
        )
    }

    @Test
    fun xpathSubsetSupportsAttributesFunctionsAndPositions() {
        assertEquals(listOf(4, 5), select(mapOf("selector" to "//Button[@text='搜索']")).map { it.index })
        assertEquals(listOf(4), select(mapOf("selector" to "//Button[contains(@resource-id,'search')]")).map { it.index })
        assertEquals(listOf(7), select(mapOf("selector" to "//EditText[@focused='true' and @editable='true']")).map { it.index })
        assertEquals(listOf(3), select(mapOf("selector" to "//FrameLayout//LinearLayout/*[@checked='true']")).map { it.index })
        assertEquals(listOf(6), select(mapOf("selector" to "//Button[@enabled='false']")).map { it.index })
        assertEquals(listOf(2), select(mapOf("selector" to "//LinearLayout/TextView[1]")).map { it.index })
        assertEquals(listOf(4, 5), select(mapOf("selector" to "//*[@clickable='true' and @enabled='true' and not(@checked='true')]")).map { it.index })
        assertFalse(CodexSelector.hasSelector(mapOf("mode" to "or")))
    }

    private fun select(args: Map<String, String>): List<UiNode> {
        val selector = CodexSelector.parse(args)
        return selector.select(snapshot, 100)
    }

    private fun node(
        index: Int,
        className: String,
        parent: Int?,
        text: String? = null,
        description: String? = null,
        resource: String? = null,
        bounds: UiBounds = UiBounds(0, 0, 100, 100),
        clickable: Boolean = false,
        editable: Boolean = false,
        enabled: Boolean = true,
        checked: Boolean = false,
        focused: Boolean = false,
        visible: Boolean = true,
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
        checkable = checked || className.endsWith("Switch") || className.endsWith("CheckBox"),
        checked = checked,
        focused = focused,
        visible = visible,
        parentIndex = parent,
        windowId = 1,
    )
}
