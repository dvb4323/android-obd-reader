package com.obdpi.trainer

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class MeasurementTest {
    private fun attempt(
        exercise: Exercise, outcome: PracticeOutcome, measuredMs: Long? = null, score: PracticeScore? = null,
        rule: Int = ruleVersion(exercise),
    ) = AttemptSummary("id", exercise, outcome, 0L, PracticeResult.SOURCE, measuredMs, score, rule)

    @Test fun roundingNeverMakesAFailedHoldLookLikeAPass() {
        assertEquals(2990L, shownMs(Exercise.BRAKE_HOLD, 2996L))
        assertEquals(10L, marginMs(Exercise.BRAKE_HOLD, PracticeOutcome.TIMED_OUT, 2996L))
        assertEquals(630L, shownMs(Exercise.BRAKE_REACTION, 621L))
        assertEquals(620L, shownMs(Exercise.BRAKE_REACTION, 620L))
    }

    @Test fun onlyAnUnfinishedBrakeHoldHasAMargin() {
        assertEquals(1500L, marginMs(Exercise.BRAKE_HOLD, PracticeOutcome.TIMED_OUT, 1500L))
        assertNull(marginMs(Exercise.BRAKE_HOLD, PracticeOutcome.PASSED, 3002L))
        assertNull(marginMs(Exercise.BRAKE_HOLD, PracticeOutcome.TIMED_OUT, null))
        assertNull(marginMs(Exercise.ACCEL_HOLD, PracticeOutcome.TIMED_OUT, 1500L))
    }

    @Test fun recordCountsOnlyFinishedAttemptsUnderTheCurrentRules() {
        fun accel(inBandMs: Long) = AccelScore(500L, 10_000L, inBandMs, 20.0, 1.0, 0)
        val attempts = listOf(
            attempt(Exercise.BRAKE_REACTION, PracticeOutcome.PASSED, 700L),
            attempt(Exercise.BRAKE_REACTION, PracticeOutcome.PASSED, 540L),
            attempt(Exercise.BRAKE_REACTION, PracticeOutcome.FALSE_STARTS, 300L),
            attempt(Exercise.BRAKE_REACTION, PracticeOutcome.PASSED, 200L, rule = 1),
            attempt(Exercise.BRAKE_REACTION, PracticeOutcome.ENDED),
            attempt(Exercise.BRAKE_REACTION, PracticeOutcome.INTERRUPTED),
            attempt(Exercise.BRAKE_HOLD, PracticeOutcome.PASSED, 3001L), // Saved before releases were counted.
            attempt(Exercise.BRAKE_HOLD, PracticeOutcome.PASSED, 3001L, BrakeHoldScore(0)),
            attempt(Exercise.BRAKE_HOLD, PracticeOutcome.PASSED, 3001L, BrakeHoldScore(2)),
            attempt(Exercise.ACCEL_HOLD, PracticeOutcome.PASSED, 8_200L, accel(8_200L)),
            attempt(Exercise.ACCEL_HOLD, PracticeOutcome.PASSED, 9_100L, accel(9_100L)),
            attempt(Exercise.ACCEL_HOLD, PracticeOutcome.TIMED_OUT),
        )
        assertEquals(PracticeRecord(2, 3, 540L), practiceRecord(Exercise.BRAKE_REACTION, attempts))
        assertEquals(PracticeRecord(3, 3, 1L), practiceRecord(Exercise.BRAKE_HOLD, attempts))
        assertEquals(PracticeRecord(2, 3, 91L), practiceRecord(Exercise.ACCEL_HOLD, attempts))
        assertNull(practiceRecord(Exercise.ACCEL_HOLD, emptyList()))
    }
}
