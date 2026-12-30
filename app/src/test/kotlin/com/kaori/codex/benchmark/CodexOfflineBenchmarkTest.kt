package com.kaori.codex.benchmark

import com.kaori.codex.ui.CodexSelector
import com.kaori.codex.ui.UiBounds
import com.kaori.codex.ui.UiNode
import com.kaori.codex.ui.UiSnapshot
import com.kaori.codex.ui.UiSnapshotBuilder
import com.kaori.codex.ui.UiSnapshotDiff
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertTrue
import org.junit.Test

class CodexOfflineBenchmarkTest {
    @Test
    fun benchmarkPureUiModelOperations() {
        val nodes = buildNodes(600)
        val snapshot = UiSnapshot(
            frameId = "bench-frame",
            packageName = "com.example.bench",
            className = "Main",
            windowId = 1,
            fingerprint = "bench-fp",
            rotation = 0,
            displayWidth = 1080,
            displayHeight = 2400,
            nodes = nodes,
        )
        val iterations = 30

        val fullJson = JSONArray(snapshot.nodes.map {
            it.toLegacyJson(null, snapshot.displayWidth, snapshot.displayHeight)
        }).toString()
        val compactText = snapshot.nodes.joinToString("\n") { it.compactLine() }
        val compression = 1.0 - compactText.toByteArray(Charsets.UTF_8).size.toDouble() /
            fullJson.toByteArray(Charsets.UTF_8).size.toDouble()

        val refAssignMs = benchmarkMs(iterations) { UiSnapshotBuilder.assignRefs(nodes) }
        val compactMs = benchmarkMs(iterations) { snapshot.nodes.joinToString("\n") { it.compactLine() } }
        val selector = CodexSelector.parse(mapOf("selector" to "//*[@clickable='true' or @text!='']"))
        val findMs = benchmarkMs(iterations) { selector.select(snapshot, 600) }
        val diffMs = benchmarkMs(iterations) { UiSnapshotDiff.diff(snapshot, snapshot.copy(fingerprint = "fp2"), 50) }
        val jsonMs = benchmarkMs(iterations) { JSONObject().put("nodes", JSONArray(snapshot.nodes.map { it.toLegacyJson() })).toString() }

        println("BENCH ui_nodes=${nodes.size} full_bytes=${fullJson.length} compact_bytes=${compactText.length} compression=${"%.3f".format(compression)}")
        println("BENCH ref_assign_ms=${"%.3f".format(refAssignMs)} compact_format_ms=${"%.3f".format(compactMs)} selector_find_ms=${"%.3f".format(findMs)} diff_ms=${"%.3f".format(diffMs)} json_serialize_ms=${"%.3f".format(jsonMs)}")

        assertTrue(compression > 0.3)
        assertTrue(findMs > 0)
        assertTrue(diffMs > 0)
    }

    private fun buildNodes(count: Int): List<UiNode> {
        val list = ArrayList<UiNode>(count)
        for (index in 0 until count) {
            val row = index / 6
            val col = index % 6
            list += UiNode(
                index = index,
                ref = if (index > 0 && index % 5 != 0) "e$index" else null,
                className = when (index % 4) {
                    0 -> "android.widget.TextView"
                    1 -> "android.widget.Button"
                    2 -> "android.widget.EditText"
                    else -> "android.widget.ImageView"
                },
                text = if (index % 5 == 0) null else "Item $index 蓝牙设置搜索结果",
                description = if (index % 6 == 0) "描述 $index" else null,
                resource = "com.example.bench:id/item_$index",
                packageName = "com.example.bench",
                bounds = UiBounds(col * 170, row * 80, col * 170 + 160, row * 80 + 70),
                clickable = index % 2 == 0,
                editable = index % 7 == 0,
                enabled = index % 11 != 0,
                checked = index % 13 == 0,
                focused = index % 17 == 0,
                scrollable = index % 19 == 0,
                depth = 3 + (index % 4),
                parentIndex = if (index < 6) 0 else index - 6,
                childCount = 0,
                windowId = 1,
            )
        }
        return list
    }

    private fun benchmarkMs(iterations: Int, block: () -> Unit): Double {
        repeat(3) { block() }
        val started = System.nanoTime()
        repeat(iterations) { block() }
        val elapsedNs = System.nanoTime() - started
        return elapsedNs / 1_000_000.0 / iterations
    }
}
