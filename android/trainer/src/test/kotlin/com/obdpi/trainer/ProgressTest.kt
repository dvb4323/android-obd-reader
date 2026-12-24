package com.obdpi.trainer

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class ProgressTest {
    private fun attempt(
        exercise: Exercise, score: PracticeScore?, outcome: PracticeOutcome = PracticeOutcome.PASSED,
        rule: Int = ruleVersion(exercise),
    ) = AttemptSummary("id", exercise, outcome, 0L, "simulator", null, score, rule)

    private fun accel(inBandMs: Long, scoredMs: Long = 10_000L) = AccelScore(500L, scoredMs, inBandMs, 20.0, 1.0, 0)

    @Test fun sessionsRunFromOldestToNewestAndKeepGaps() {
        val exercise = Exercise.ACCEL_HOLD
        val newestFirst = listOf(
            attempt(exercise, accel(9_100L)),
            attempt(exercise, null, PracticeOutcome.TIMED_OUT), // Never reached the band.
            attempt(exercise, accel(3_000L, 3_000L), PracticeOutcome.HIGH_RPM), // Too short to compare.
            attempt(exercise, null, PracticeOutcome.ENDED),
            attempt(exercise, accel(4_000L), PracticeOutcome.TIMED_OUT),
            attempt(exercise, null, rule = 1),
            attempt(Exercise.BRAKE_HOLD, BrakeHoldScore(1)),
        )
        val progress = progress(exercise, newestFirst)!!
        assertEquals(listOf(40.0, null, null, 91.0), progress.points.map { it.value })
        assertEquals(listOf(1, 2, 3, 4), progress.points.map { it.number })
        assertEquals(listOf(false, false, false, true), progress.points.map { it.passed })
        assertEquals(80.0, progress.goal!!, 0.0)
    }

    @Test fun carAndSimulatorSessionsAreNotCompared() {
        val exercise = Exercise.BRAKE_HOLD
        val simulated = List(3) { attempt(exercise, BrakeHoldScore(it)) }
        val onCar = List(2) { attempt(exercise, BrakeHoldScore(0)).copy(source = "elm") }
        assertEquals(2, sessions(exercise, onCar + simulated).size)
        assertEquals(3, sessions(exercise, simulated + onCar).size)
    }

    @Test fun oneMeasuredSessionIsNotProgress() {
        val exercise = Exercise.BRAKE_HOLD
        assertNull(progress(exercise, emptyList()))
        assertNull(progress(exercise, listOf(attempt(exercise, BrakeHoldScore(0)), attempt(exercise, null))))
    }

    @Test fun longHistoriesKeepTheLatestSessionsAndTheirNumbers() {
        val exercise = Exercise.BRAKE_HOLD
        val points = progress(exercise, List(42) { attempt(exercise, BrakeHoldScore(it)) })!!.points
        assertEquals(PROGRESS_MAX, points.size)
        assertEquals(13, points.first().number)
        assertEquals(42, points.last().number)
        assertEquals(0.0, points.last().value!!, 0.0)
    }

    @Test fun theAxisCoversEveryValueInRoundSteps() {
        fun reaction(vararg ms: Long) = progress(
            Exercise.BRAKE_REACTION, ms.map { attempt(Exercise.BRAKE_REACTION, ReactionSeries(listOf(it))) },
        )!!
        assertEquals(0.75, reaction(420L, 610L).top, 1e-9)
        assertEquals(1.5, reaction(420L, 1_500L).top, 1e-9)
        fun releases(vararg count: Int) = progress(
            Exercise.BRAKE_HOLD, count.map { attempt(Exercise.BRAKE_HOLD, BrakeHoldScore(it)) },
        )!!
        assertEquals(2.0, releases(0, 0).top, 0.0)
        assertEquals(9.0, releases(1, 9).top, 0.0)
        assertEquals(3.0, releases(1, 9).step, 0.0)
    }

    @Test fun aPassBeatsAMissWhateverTheFigures() {
        val exercise = Exercise.BRAKE_REACTION
        val slowPass = attempt(exercise, ReactionSeries(listOf(1_400L)))
        val fastMiss = attempt(exercise, ReactionSeries(listOf(300L)), PracticeOutcome.TIMED_OUT)
        assertEquals(1, trend(exercise, sessions(exercise, listOf(slowPass, fastMiss))))
        assertEquals(-1, trend(exercise, sessions(exercise, listOf(fastMiss, slowPass))))
        assertNull(trend(exercise, sessions(exercise, listOf(fastMiss, fastMiss))))
        assertNull(trend(exercise, sessions(exercise, listOf(slowPass))))
    }

    @Test fun lessIsBetterExceptForTimeInTheBand() {
        val reaction = Exercise.BRAKE_REACTION
        fun time(ms: Long) = attempt(reaction, ReactionSeries(listOf(ms)))
        assertEquals(1, trend(reaction, sessions(reaction, listOf(time(400L), time(500L)))))
        assertEquals(0, trend(reaction, sessions(reaction, listOf(time(400L), time(400L)))))
        val hold = Exercise.BRAKE_HOLD
        assertEquals(-1, trend(hold, sessions(hold, listOf(attempt(hold, BrakeHoldScore(2)), attempt(hold, BrakeHoldScore(0))))))
        val gas = Exercise.ACCEL_HOLD
        assertEquals(1, trend(gas, sessions(gas, listOf(attempt(gas, accel(9_000L)), attempt(gas, accel(8_500L))))))
    }
}
