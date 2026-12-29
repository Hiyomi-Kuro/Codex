package com.kaori.codex.bridge

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class CodexOcrGeometryTest {
    @Test
    fun defaultsToTheWholeDisplay() {
        assertEquals(NormalizedRegion(0f, 0f, 1f, 1f), CodexOcrGeometry.region(emptyMap()))
    }

    @Test
    fun acceptsAStrictNormalizedRegion() {
        val region = CodexOcrGeometry.region(
            mapOf("left" to "0.1", "top" to "0.2", "right" to "0.8", "bottom" to "0.9"),
        )
        assertEquals(NormalizedRegion(0.1f, 0.2f, 0.8f, 0.9f), region)
    }

    @Test(expected = IllegalArgumentException::class)
    fun rejectsNonFiniteRegionCoordinates() {
        CodexOcrGeometry.region(mapOf("left" to "NaN"))
    }

    @Test(expected = IllegalArgumentException::class)
    fun rejectsMalformedRegionCoordinates() {
        CodexOcrGeometry.region(mapOf("left" to "not-a-number"))
    }

    @Test(expected = IllegalArgumentException::class)
    fun rejectsAnInvertedRegion() {
        CodexOcrGeometry.region(mapOf("left" to "0.8", "right" to "0.2"))
    }

    @Test
    fun mapsScaledAnalysisBoxesBackToTheFullLandscapeDisplay() {
        val mapped = CodexCoordinateMath.normalizedBounds(
            PixelRect(1450, 350, 1550, 450),
            PixelRect(0, 0, 2800, 1260),
            1600f / 2800f,
            2800,
            1260,
        )
        assertEquals(0.90625f, mapped.left, 0.001f)
        assertEquals(0.96875f, mapped.right, 0.001f)
        assertTrue(mapped.right < 1f)
    }

    @Test
    fun preservesCropOffsetWhenMappingAnalysisBoxes() {
        val mapped = CodexCoordinateMath.normalizedBounds(
            PixelRect(0, 0, 100, 50),
            PixelRect(1400, 100, 2800, 1260),
            0.5f,
            2800,
            1260,
        )
        assertEquals(0.5f, mapped.left, 0.001f)
        assertEquals(0.079f, mapped.top, 0.001f)
        assertEquals(0.571f, mapped.right, 0.001f)
        assertEquals(0.159f, mapped.bottom, 0.001f)
    }

    @Test(expected = IllegalArgumentException::class)
    fun rejectsAnUnavailableAnalysisMapping() {
        CodexCoordinateMath.normalizedBounds(
            PixelRect(0, 0, 10, 10),
            PixelRect(0, 0, 100, 100),
            0f,
            100,
            100,
        )
    }
}
