package com.kaori.codex.event

import com.kaori.codex.protocol.CodexToolException
import com.kaori.codex.ui.UiBounds
import com.kaori.codex.ui.UiNode
import com.kaori.codex.ui.UiSnapshot
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class CodexEventBusTest {
    @After
    fun cleanup() {
        CodexEventBus.clear()
    }

    @Test
    fun filtersByTypePackageAndTextAndSupportsSinceSeq() {
        val all = CodexEventBus.subscribe(mapOf("types" to "all"))
        val textSub = CodexEventBus.subscribe(mapOf("types" to "text,window_state,scroll", "package" to "com.example.app"))
        val keywordSub = CodexEventBus.subscribe(mapOf("textContains" to "hello"))
        CodexEventBus.record("text_changed", "com.example.app", "EditText", "Hello World")
        CodexEventBus.record("scrolled", "com.example.app")
        CodexEventBus.record("text_changed", "com.other", "TextView", "other")

        val allPoll = CodexEventBus.poll(all.optString("subscriptionId"), 0, 50, null)
        assertEquals(3, allPoll.optInt("count"))
        val textPoll = CodexEventBus.poll(textSub.optString("subscriptionId"), 0, 50, null)
        assertEquals(2, textPoll.optInt("count"))
        assertEquals("text_changed", textPoll.optJSONArray("events")!!.getJSONObject(0).optString("type"))
        val keywordPoll = CodexEventBus.poll(keywordSub.optString("subscriptionId"), 0, 50, null)
        assertEquals(1, keywordPoll.optInt("count"))
        assertEquals("Hello World", keywordPoll.optJSONArray("events")!!.getJSONObject(0).optString("text"))
        val firstSeq = textPoll.optJSONArray("events")!!.getJSONObject(0).optLong("seq")
        val sincePoll = CodexEventBus.poll(textSub.optString("subscriptionId"), 0, 50, firstSeq)
        assertEquals(1, sincePoll.optInt("count"))
    }

    @Test
    fun debounceMergesRepeatedEventsWithinWindow() {
        val sub = CodexEventBus.subscribe(mapOf("types" to "text_changed", "debounceMs" to "500"))
        val id = sub.optString("subscriptionId")
        CodexEventBus.record("text_changed", "com.example.app", "EditText", "A")
        CodexEventBus.record("text_changed", "com.example.app", "EditText", "A")
        CodexEventBus.record("text_changed", "com.example.app", "EditText", "A")
        val poll = CodexEventBus.poll(id, 0, 50, null)
        assertEquals(1, poll.optInt("count"))
        assertEquals(3, poll.optJSONArray("events")!!.getJSONObject(0).optInt("count"))
    }

    @Test
    fun bufferIsBoundedAndUnsubscribeReleasesResources() {
        val sub = CodexEventBus.subscribe(mapOf("types" to "all", "maxBuffer" to "5"))
        val id = sub.optString("subscriptionId")
        for (i in 1..20) {
            CodexEventBus.record("content_changed", "com.example.app", text = "item-$i")
        }
        val poll = CodexEventBus.poll(id, 0, 100, null)
        assertEquals(5, poll.optInt("count"))
        assertEquals("item-16", poll.optJSONArray("events")!!.getJSONObject(0).optString("text"))
        val unsubscribe = CodexEventBus.unsubscribe(id)
        assertTrue(unsubscribe.optBoolean("unsubscribed"))
        try {
            CodexEventBus.poll(id, 0, 10, null)
            throw AssertionError("expected released subscription error")
        } catch (exception: CodexToolException) {
            assertEquals("not_found", exception.code.wire)
        }
        assertEquals(0, CodexEventBus.subscriptionCount())
    }

    @Test
    fun longPollWakesOnNewEventAndTimesOut() {
        val sub = CodexEventBus.subscribe(mapOf("types" to "rotation"))
        val id = sub.optString("subscriptionId")
        val timeout = CodexEventBus.poll(id, 80, 10, null)
        assertTrue(timeout.optBoolean("timedOut"))
        assertEquals(0, timeout.optInt("count"))

        val started = System.currentTimeMillis()
        val thread = Thread {
            Thread.sleep(120)
            CodexEventBus.record("rotation_changed", details = JSONObject().put("rotation", 1))
        }
        thread.start()
        val polled = CodexEventBus.poll(id, 2000, 10, null)
        thread.join(2000)
        assertEquals(1, polled.optInt("count"))
        assertEquals("rotation_changed", polled.optJSONArray("events")!!.getJSONObject(0).optString("type"))
        assertTrue(System.currentTimeMillis() - started >= 100)
    }

    @Test
    fun snapshotPublishingEmitsAppearedAndDisappearedEvents() {
        val sub = CodexEventBus.subscribe(mapOf("types" to "appeared,disappeared"))
        val id = sub.optString("subscriptionId")
        CodexEventBus.publishSnapshot(snapshot(listOf("保存", "取消")))
        val initialPoll = CodexEventBus.poll(id, 0, 50, null)
        assertEquals(2, initialPoll.optInt("count"))
        CodexEventBus.publishSnapshot(snapshot(listOf("保存", "完成")))
        val poll = CodexEventBus.poll(id, 0, 50, null)
        assertEquals(2, poll.optInt("count"))
        val types = (0 until poll.optJSONArray("events")!!.length()).map {
            poll.optJSONArray("events")!!.getJSONObject(it).optString("type")
        }
        assertTrue(types.contains("node_appeared"))
        assertTrue(types.contains("node_disappeared"))
    }

    @Test
    fun awaitSequenceAfterNoticesEvents() {
        val seq = CodexEventBus.currentSequence()
        val thread = Thread {
            Thread.sleep(80)
            CodexEventBus.record("focus_changed")
        }
        thread.start()
        assertTrue(CodexEventBus.awaitSequenceAfter(seq, 1000))
        assertFalse(CodexEventBus.awaitSequenceAfter(CodexEventBus.currentSequence(), 50))
        thread.join(1000)
    }

    private fun snapshot(texts: List<String>): UiSnapshot {
        val nodes = texts.mapIndexed { index, text ->
            UiNode(
                index = index,
                ref = "e${index + 1}",
                className = "android.widget.Button",
                text = text,
                packageName = "com.example.app",
                bounds = UiBounds(0, index * 100, 200, index * 100 + 80),
                clickable = true,
                windowId = 1,
            )
        }
        return UiSnapshot(
            frameId = "f-$texts",
            packageName = "com.example.app",
            className = "Main",
            windowId = 1,
            fingerprint = texts.joinToString(":"),
            rotation = 0,
            displayWidth = 1000,
            displayHeight = 2000,
            nodes = nodes,
        )
    }
}
