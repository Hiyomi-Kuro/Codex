package com.kaori.codex.screen

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class CodexImageDiffTest {
    @Test
    fun identicalArraysHaveNoChanges() {
        val pixels = IntArray(16) { 0xff112233.toInt() }
        val result = CodexImageDiff.compare(pixels, pixels.copyOf(), 4, 4, 10)
        assertEquals(0, result.changedPixels)
        assertEquals(0.0, result.changedRatio, 0.0001)
        assertEquals(0.0, result.meanAbsoluteDifference, 0.0001)
        assertNull(result.boundingBox)
    }

    @Test
    fun detectsChangedPixelsRatioMeanAndBoundingBox() {
        val before = IntArray(16) { 0xff000000.toInt() }
        val after = before.copyOf()
        // Change two pixels: (1,1) red +200, (2,2) green +50 (below threshold 100 for green).
        after[1 * 4 + 1] = 0xffc80000.toInt()
        after[2 * 4 + 2] = 0xff003200.toInt()
        val result = CodexImageDiff.compare(before, after, 4, 4, threshold = 100)
        assertEquals(1, result.changedPixels)
        assertEquals(1.0 / 16.0, result.changedRatio, 0.0001)
        assertEquals(200, result.maxChannelDifference)
        assertTrue(result.meanAbsoluteDifference > 0)
        val box = result.boundingBox!!
        assertEquals(1, box.left)
        assertEquals(1, box.top)
        assertEquals(2, box.right)
        assertEquals(2, box.bottom)
    }

    @Test
    fun thresholdZeroCountsAnyDifference() {
        val before = IntArray(4) { 0xff000000.toInt() }
        val after = IntArray(4) { 0xff000001.toInt() }
        val result = CodexImageDiff.compare(before, after, 2, 2, threshold = 0)
        assertEquals(4, result.changedPixels)
        assertEquals(1, result.maxChannelDifference)
    }

    @Test(expected = IllegalArgumentException::class)
    fun rejectsInvalidDimensions() {
        CodexImageDiff.compare(IntArray(0), IntArray(0), 0, 0)
    }

    @Test
    fun selectedMarksSkipDuplicatesInvisibleTinyAndContainers() {
        val snapshot = org.json.JSONObject()
        val bounds = com.kaori.codex.ui.UiBounds(0, 0, 1000, 2000)
        val nodes = listOf(
            // Full-screen root container without label should be skipped.
            com.kaori.codex.ui.UiNode(
                index = 0, ref = "e1", className = "FrameLayout", resource = "root",
                bounds = bounds, visible = true, clickable = false,
            ),
            // Normal button.
            com.kaori.codex.ui.UiNode(
                index = 1, ref = "e2", className = "Button", text = "搜索",
                bounds = com.kaori.codex.ui.UiBounds(10, 20, 200, 80), visible = true, clickable = true,
            ),
            // Exact duplicate bounds + label should be skipped.
            com.kaori.codex.ui.UiNode(
                index = 2, ref = "e3", className = "Button", text = "搜索",
                bounds = com.kaori.codex.ui.UiBounds(10, 20, 200, 80), visible = true, clickable = true,
            ),
            // Invisible node.
            com.kaori.codex.ui.UiNode(
                index = 3, ref = "e4", className = "Button", text = "隐藏",
                bounds = com.kaori.codex.ui.UiBounds(10, 100, 200, 160), visible = false, clickable = true,
            ),
            // Tiny node.
            com.kaori.codex.ui.UiNode(
                index = 4, ref = "e5", className = "Button", text = "tiny",
                bounds = com.kaori.codex.ui.UiBounds(10, 200, 14, 204), visible = true, clickable = true,
            ),
            // Non-interactive container with same label as a smaller child should be skipped.
            com.kaori.codex.ui.UiNode(
                index = 5, ref = "e6", className = "LinearLayout", text = "设备名称",
                bounds = com.kaori.codex.ui.UiBounds(10, 300, 500, 420), visible = true, clickable = false,
            ),
            com.kaori.codex.ui.UiNode(
                index = 6, ref = "e7", className = "TextView", text = "设备名称",
                bounds = com.kaori.codex.ui.UiBounds(20, 320, 400, 380), visible = true, clickable = false,
            ),
        )
        val snap = com.kaori.codex.ui.UiSnapshot(
            frameId = "f",
            packageName = "com.example.app",
            className = "Main",
            windowId = 1,
            fingerprint = "fp",
            rotation = 0,
            displayWidth = 1000,
            displayHeight = 2000,
            nodes = nodes,
        )
        val marks = MarkSelector.select(snap, maxMarks = 10)
        assertEquals(listOf("e2", "e7"), marks.map { it.ref })
        val limited = MarkSelector.select(snap, maxMarks = 1)
        assertEquals(listOf("e2"), limited.map { it.ref })
        assertTrue(snapshot.length() == 0)
    }
}
