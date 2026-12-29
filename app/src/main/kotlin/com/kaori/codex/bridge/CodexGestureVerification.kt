package com.kaori.codex.bridge

/** OCR and state evidence used to decide whether a gesture changed the visible screen. */
internal data class GestureVerificationEvidence(
    val beforeText: String?,
    val afterText: String,
    val beforeRegions: String?,
    val afterRegions: String,
    val expectedText: String?,
    val expectedTextFoundBefore: Boolean?,
    val expectedTextFoundAfter: Boolean?,
    val expectedNotText: String?,
    val expectedNotTextFoundBefore: Boolean?,
    val expectedNotTextFoundAfter: Boolean?,
    val expectedStateChange: Boolean,
    val accessibilityChanged: Boolean,
)

/** Result of comparing pre-action and post-action visual evidence. */
internal data class GestureVerificationDecision(
    val verified: Boolean,
    val stateChanged: Boolean,
    val reason: String,
)

/** Keeps gesture verification rules deterministic and unit-testable. */
internal object CodexGestureVerification {
    /** Evaluates visible state evidence without treating dispatch completion as visual proof. */
    fun evaluate(evidence: GestureVerificationEvidence): GestureVerificationDecision {
        val visualChanged = evidence.beforeText != null && (
            evidence.beforeText != evidence.afterText ||
                evidence.beforeRegions != evidence.afterRegions
            )
        val expectedSatisfied = (evidence.expectedText == null ||
            evidence.expectedTextFoundAfter == true) &&
            (evidence.expectedNotText == null || evidence.expectedNotTextFoundAfter != true)
        val expectedTransition = evidence.expectedText != null &&
            evidence.expectedTextFoundAfter == true &&
            evidence.expectedTextFoundBefore == false
        val absentTransition = evidence.expectedNotText != null &&
            evidence.expectedNotTextFoundAfter != true &&
            evidence.expectedNotTextFoundBefore == true
        val transitionEvidence = visualChanged || expectedTransition || absentTransition
        val verified = expectedSatisfied && when {
            evidence.expectedStateChange -> visualChanged
            evidence.expectedText != null || evidence.expectedNotText != null -> transitionEvidence
            else -> visualChanged
        }
        val reason = when {
            verified -> "Post-action OCR matches the requested state and differs from the pre-action frame"
            !visualChanged && evidence.expectedText == null && evidence.expectedNotText == null ->
                "Post-action OCR is unchanged; gesture dispatch is not visual evidence of a state change"
            !expectedSatisfied -> "Post-action OCR did not satisfy the requested text condition"
            else -> "Post-action OCR did not prove a state transition"
        }
        return GestureVerificationDecision(verified, visualChanged, reason)
    }
}
