package com.kaori.codex.ui

import com.kaori.codex.protocol.CodexErrorCode
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class UiRefRegistryTest {
    @After
    fun cleanup() {
        UiRefRegistry.clear()
    }

    @Test
    fun resolvesRefAgainstUnchangedFreshSnapshot() {
        val frame = snapshot("frame-1", fingerprint = "fp1")
        UiRefRegistry.register(frame)
        val fresh = snapshot("fresh-1", fingerprint = "fp1")
        val result = UiRefRegistry.resolve("e1", "frame-1", fresh)
        assertNull(result.error)
        assertEquals("e1", result.node?.ref)
        assertEquals("frame-1", result.frame?.frameId)
    }

    @Test
    fun staleRefRejectedAfterFingerprintRotationPackageWindowOrNodeRemoval() {
        val frame = snapshot("frame-2", fingerprint = "fp1")
        UiRefRegistry.register(frame)

        val changedFingerprint = snapshot("fresh", fingerprint = "fp2")
        assertStale(UiRefRegistry.resolve("e1", "frame-2", changedFingerprint))

        val rotated = snapshot("fresh", fingerprint = "fp1", rotation = 1, displayWidth = 2000, displayHeight = 1000)
        assertStale(UiRefRegistry.resolve("e1", "frame-2", rotated))

        val otherPackage = snapshot("fresh", fingerprint = "fp1", packageName = "com.other")
        assertStale(UiRefRegistry.resolve("e1", "frame-2", otherPackage))

        val otherWindow = snapshot("fresh", fingerprint = "fp1", windowId = 99)
        assertStale(UiRefRegistry.resolve("e1", "frame-2", otherWindow))

        val nodeRemoved = snapshot("fresh", fingerprint = "fp1", nodes = snapshotNodes("frame-2").drop(1))
        assertStale(UiRefRegistry.resolve("e1", "frame-2", nodeRemoved))
    }

    @Test
    fun explicitWrongFrameAndUnknownFrameAreRejected() {
        UiRefRegistry.register(snapshot("frame-3", fingerprint = "fp1"))
        UiRefRegistry.register(snapshot("frame-4", fingerprint = "fp-other"))
        val fresh = snapshot("fresh", fingerprint = "fp1")
        val wrongFrame = UiRefRegistry.resolve("e1", "frame-4", fresh)
        assertNotNull(wrongFrame.error)
        assertEquals(CodexErrorCode.STALE_REFERENCE, wrongFrame.error?.code)
        val unknown = UiRefRegistry.resolve("e1", "missing-frame", fresh)
        assertEquals(CodexErrorCode.STALE_FRAME, unknown.error?.code)
        val unknownRef = UiRefRegistry.resolve("e99", "frame-3", fresh)
        assertEquals(CodexErrorCode.STALE_REFERENCE, unknownRef.error?.code)
    }

    @Test
    fun ambiguousRefAcrossFramesRequiresExplicitFrameId() {
        val frameA = snapshot("frame-amb-a", fingerprint = "fp1", nodes = snapshotNodes("a"))
        val nodesB = snapshotNodes("b").map { node ->
            if (node.ref == "e1") node.copy(text = "删除", bounds = UiBounds(300, 300, 500, 380)) else node
        }
        val frameB = snapshot("frame-amb-b", fingerprint = "fp1", nodes = nodesB)
        UiRefRegistry.register(frameA)
        UiRefRegistry.register(frameB)
        val fresh = snapshot("fresh", fingerprint = "fp1", nodes = nodesB)
        val ambiguous = UiRefRegistry.resolve("e1", null, fresh)
        assertNotNull(ambiguous.error)
        assertEquals(CodexErrorCode.STALE_REFERENCE, ambiguous.error?.code)
        assertTrue(ambiguous.error?.message?.contains("frameId") == true)
        val explicit = UiRefRegistry.resolve("e1", "frame-amb-b", fresh)
        assertNull(explicit.error)
        assertEquals("删除", explicit.node?.text)
    }

    @Test
    fun validateFrameDetectsStaleFrame() {
        UiRefRegistry.register(snapshot("frame-5", fingerprint = "fp1"))
        assertNull(UiRefRegistry.validateFrame("frame-5", snapshot("fresh", fingerprint = "fp1")))
        val stale = UiRefRegistry.validateFrame("frame-5", snapshot("fresh", fingerprint = "fp2"))
        assertNotNull(stale)
        assertEquals(CodexErrorCode.STALE_FRAME, stale?.code)
        assertTrue(stale?.message?.contains("stale", ignoreCase = true) == true)
    }

    @Test
    fun snapshotsAreBounded() {
        for (i in 1..30) {
            UiRefRegistry.register(snapshot("frame-b$i", fingerprint = "fp$i"))
        }
        assertTrue(UiRefRegistry.frameCount() <= 12)
        assertNotNull(UiRefRegistry.get("frame-b30"))
    }

    private fun assertStale(result: RefResolution) {
        assertNotNull("expected stale ref error", result.error)
        assertEquals(CodexErrorCode.STALE_REFERENCE, result.error?.code)
        assertTrue(result.error?.message?.contains("stale", ignoreCase = true) == true)
    }

    private fun snapshot(
        frameId: String,
        fingerprint: String,
        rotation: Int = 0,
        displayWidth: Int = 1000,
        displayHeight: Int = 2000,
        packageName: String? = "com.example.app",
        windowId: Int = 1,
        nodes: List<UiNode> = snapshotNodes(frameId),
    ): UiSnapshot = UiSnapshot(
        frameId = frameId,
        packageName = packageName,
        className = "Main",
        windowId = windowId,
        fingerprint = fingerprint,
        rotation = rotation,
        displayWidth = displayWidth,
        displayHeight = displayHeight,
        windowRight = displayWidth,
        windowBottom = displayHeight,
        nodes = nodes,
        capturedAt = System.currentTimeMillis(),
    )

    private fun snapshotNodes(frameId: String): List<UiNode> = listOf(
        UiNode(
            index = 0,
            ref = "e1",
            className = "android.widget.Button",
            text = "搜索",
            packageName = "com.example.app",
            bounds = UiBounds(0, 0, 200, 80),
            clickable = true,
            windowId = 1,
        ),
        UiNode(
            index = 1,
            ref = "e2",
            className = "android.widget.TextView",
            text = "结果",
            packageName = "com.example.app",
            bounds = UiBounds(0, 100, 300, 140),
            windowId = 1,
        ),
    )
}
