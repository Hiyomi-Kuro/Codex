package com.kaori.codex.bridge

import org.junit.Assert.assertEquals
import org.junit.Test

class CodexGestureVerificationTest {
    @Test
    fun expectedTextAlreadyPresentIsNotAFalsePositive() {
        val result = CodexGestureVerification.evaluate(
            evidence(
                beforeText = "Home\\nQuests",
                afterText = "Home\\nQuests",
                expectedText = "Quests",
                expectedTextFoundBefore = true,
                expectedTextFoundAfter = true,
            ),
        )
        assertEquals(false, result.verified)
        assertEquals(false, result.stateChanged)
    }

    @Test
    fun newlyAppearedExpectedTextCanVerifyAChange() {
        val result = CodexGestureVerification.evaluate(
            evidence(
                beforeText = "Home",
                afterText = "Home\\nParty",
                expectedText = "Party",
                expectedTextFoundBefore = false,
                expectedTextFoundAfter = true,
            ),
        )
        assertEquals(true, result.verified)
        assertEquals(true, result.stateChanged)
    }

    @Test
    fun dispatchWithoutVisibleStateChangeIsNotVerified() {
        val result = CodexGestureVerification.evaluate(
            evidence(
                beforeText = "Home",
                afterText = "Home",
            ),
        )
        assertEquals(false, result.verified)
        assertEquals(false, result.stateChanged)
    }

    @Test
    fun expectedNotTextStillPresentIsNotVerified() {
        val result = CodexGestureVerification.evaluate(
            evidence(
                beforeText = "Task available",
                afterText = "Task available",
                expectedNotText = "Task available",
                expectedNotTextFoundBefore = true,
                expectedNotTextFoundAfter = true,
            ),
        )
        assertEquals(false, result.verified)
        assertEquals(false, result.stateChanged)
    }

    private fun evidence(
        beforeText: String,
        afterText: String,
        expectedText: String? = null,
        expectedTextFoundBefore: Boolean? = null,
        expectedTextFoundAfter: Boolean? = null,
        expectedNotText: String? = null,
        expectedNotTextFoundBefore: Boolean? = null,
        expectedNotTextFoundAfter: Boolean? = null,
    ): GestureVerificationEvidence = GestureVerificationEvidence(
        beforeText = beforeText,
        afterText = afterText,
        beforeRegions = "same-regions",
        afterRegions = "same-regions",
        expectedText = expectedText,
        expectedTextFoundBefore = expectedTextFoundBefore,
        expectedTextFoundAfter = expectedTextFoundAfter,
        expectedNotText = expectedNotText,
        expectedNotTextFoundBefore = expectedNotTextFoundBefore,
        expectedNotTextFoundAfter = expectedNotTextFoundAfter,
        expectedStateChange = false,
        accessibilityChanged = false,
    )
}
