package com.obdpi.trainer

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class MeasurementTest {
    private fun attempt(exercise: Exercise, outcome: PracticeOutcome, measuredMs: Long? = null) =
        AttemptSummary("id", exercise, outcome, 0L, PracticeResult.SOURCE, measuredMs,
            ReactionSeries().takeIf { exercise == Exercise.BRAKE_REACTION })

    @Test fun roundingNeverMakesAFailedHoldLookLikeAPass() {
        assertEquals(2990L, shownMs(Exercise.BRAKE_HOLD, 2996L))
        assertEquals(10L, marginMs(Exercise.BRAKE_HOLD, PracticeOutcome.TIMED_OUT, 2996L))
        assertEquals(630L, shownMs(Exercise.BRAKE_REACTION, 621L))
        assertEquals(620L, shownMs(Exercise.BRAKE_REACTION, 620L))
    }

    @Test fun marginMatchesTheShownMeasurement() {
        assertEquals(500L, marginMs(Exercise.ACCEL_HOLD, PracticeOutcome.TIMED_OUT, 1500L))
        assertNull(marginMs(Exercise.ACCEL_HOLD, PracticeOutcome.HIGH_RPM, 1500L))
        assertNull(marginMs(Exercise.BRAKE_HOLD, PracticeOutcome.PASSED, 3002L))
        assertNull(marginMs(Exercise.BRAKE_REACTION, PracticeOutcome.TIMED_OUT, null))
    }

    @Test fun recordCountsOnlyFinishedAttemptsOfTheExercise() {
        val attempts = listOf(
            attempt(Exercise.BRAKE_REACTION, PracticeOutcome.PASSED, 700L),
            attempt(Exercise.BRAKE_REACTION, PracticeOutcome.PASSED, 540L),
            attempt(Exercise.BRAKE_REACTION, PracticeOutcome.FALSE_STARTS, 300L),
            attempt(Exercise.BRAKE_REACTION, PracticeOutcome.PASSED, 200L).copy(reaction = null), // Old single reaction.
            attempt(Exercise.BRAKE_REACTION, PracticeOutcome.ENDED),
            attempt(Exercise.BRAKE_REACTION, PracticeOutcome.INTERRUPTED),
            attempt(Exercise.BRAKE_HOLD, PracticeOutcome.PASSED, 3001L),
        )
        assertEquals(PracticeRecord(2, 3, 540L), practiceRecord(Exercise.BRAKE_REACTION, attempts))
        assertEquals(PracticeRecord(1, 1, null), practiceRecord(Exercise.BRAKE_HOLD, attempts))
        assertNull(practiceRecord(Exercise.ACCEL_HOLD, attempts))
    }
}
