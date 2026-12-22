package com.obdpi.trainer

import com.obdpi.client.VehicleSnapshot
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class PracticeSessionTest {
    private fun frame(seq: Int, time: Long, brake: Boolean = false, accel: Double = 0.0, rpm: Int = 850) =
        VehicleSnapshot(Json.parseToJsonElement("""
            {"seq":$seq,"brake_on":$brake,"accel_pct":$accel,"rpm":$rpm}
        """).jsonObject, time)

    private fun session(exercise: Exercise, at: Long = 100L) = PracticeSession(exercise).apply {
        arm()
        cueShown(at, frame(1, at))
    }

    @Test fun brakeHoldNeedsThreeContinuousSecondsAndFreshConfirmation() {
        val run = session(Exercise.BRAKE_HOLD)
        run.accept(frame(2, 200L, brake = true))
        run.accept(frame(3, 2100L, brake = true))
        run.accept(frame(4, 2200L))
        assertEquals(0L, run.heldMs)
        run.accept(frame(5, 2300L, brake = true))
        run.accept(frame(6, 5299L, brake = true))
        assertNull(run.outcome)
        run.tick(5300L)
        assertNull(run.outcome)
        run.accept(frame(7, 5300L, brake = true))
        assertEquals(PracticeOutcome.PASSED, run.outcome)
    }

    /** Arms, shows a cue at [at] and presses [after] ms later, or lets the cue run out when null. */
    private fun PracticeSession.answer(at: Long, after: Long?) {
        arm()
        cueShown(at, frame(1, at))
        if (after == null) tick(at + 1501) else accept(frame(2, at + after, brake = true))
    }

    @Test fun reactionIgnoresPreCueSamplesAndHonorsExactDeadline() {
        for (time in listOf(1599L, 1600L, 1601L)) {
            val run = session(Exercise.BRAKE_REACTION)
            run.accept(frame(2, 100L, brake = true))
            assertEquals(PracticePhase.RUNNING, run.phase)
            run.accept(frame(3, time, brake = true))
            assertEquals(PracticePhase.BETWEEN, run.phase)
            assertEquals(if (time <= 1600L) ReactionFeedback.IN_TIME else ReactionFeedback.MISSED, run.feedback)
            assertEquals(listOf(if (time <= 1600L) time - 100 else null), run.series.triesMs)
        }
    }

    @Test fun reactionSessionPassesWithOneMissAndFailsWithTwo() {
        val pass = PracticeSession(Exercise.BRAKE_REACTION)
        listOf(500L, 600L, null, 700L).forEachIndexed { i, ms -> pass.answer(10_000L * (i + 1), ms) }
        assertNull(pass.outcome)
        pass.answer(50_000L, 400L)
        assertEquals(PracticeOutcome.PASSED, pass.outcome)
        assertEquals(550L, pass.measuredMs)
        assertEquals(500L + 600 + 1500 + 700 + 400, pass.activeDurationMs(90_000L))

        val fail = PracticeSession(Exercise.BRAKE_REACTION)
        listOf(500L, null, 600L, null, 700L).forEachIndexed { i, ms -> fail.answer(10_000L * (i + 1), ms) }
        assertEquals(PracticeOutcome.TIMED_OUT, fail.outcome)
    }

    @Test fun earlyPressesRepeatTheCueUntilTheLimitEndsTheSession() {
        val run = PracticeSession(Exercise.BRAKE_REACTION)
        run.answer(1_000L, 99L) // Too soon after the cue to be a reaction to it.
        assertEquals(ReactionFeedback.FALSE_START, run.feedback)
        run.answer(5_000L, 100L)
        assertEquals(listOf<Long?>(100L), run.series.triesMs)
        run.arm()
        run.falseStart(8_000L)
        assertNull(run.outcome)
        assertEquals(2, run.series.falseStarts)
        run.falseStart(8_050L) // The same press, seen again before the next wait.
        assertEquals(2, run.series.falseStarts)
        run.arm()
        run.falseStart(12_000L)
        assertEquals(PracticeOutcome.FALSE_STARTS, run.outcome)
    }

    @Test fun aLatePressCountsAsAMissNotAnEarlyPressForTheNextCue() {
        val run = PracticeSession(Exercise.BRAKE_REACTION)
        run.answer(1_000L, null)
        run.accept(frame(3, 2_600L, brake = true))
        run.falseStart(2_600L)
        assertEquals(0, run.series.falseStarts)
        assertEquals(listOf<Long?>(null), run.series.triesMs)
        assertEquals(false, run.readyForNextCue(2_501L + REACTION_FEEDBACK_MS - 1))
        assertEquals(true, run.readyForNextCue(2_501L + REACTION_FEEDBACK_MS))
    }

    @Test fun pausingAReactionSessionKeepsFinishedCuesAndRepeatsTheOpenOne() {
        val run = PracticeSession(Exercise.BRAKE_REACTION)
        run.answer(1_000L, 500L)
        run.arm()
        run.cueShown(5_000L, frame(1, 5_000L))
        run.pause(R.string.practice_background, 5_300L)
        assertEquals(listOf<Long?>(500L), run.series.triesMs)
        run.answer(9_000L, 600L)
        assertEquals(listOf<Long?>(500L, 600L), run.series.triesMs)
    }

    /** Feeds accelerator positions at the given times after a cue at 100 ms. */
    private fun PracticeSession.drive(vararg samples: Pair<Long, Double>) =
        samples.forEachIndexed { i, (at, accel) -> accept(frame(i + 2, at, accel = accel)) }

    @Test fun acceleratorIncludesBothBoundariesAndChecksRpmBeforePass() {
        val run = session(Exercise.ACCEL_HOLD)
        run.drive(200L to 15.0, 5_000L to 25.0, 10_199L to 25.0)
        assertNull(run.outcome)
        run.accept(frame(5, 10_200L, accel = 25.0))
        assertEquals(PracticeOutcome.PASSED, run.outcome)
        assertEquals(100, (run.score as AccelScore).bandPercent)

        val highRpm = session(Exercise.ACCEL_HOLD)
        highRpm.accept(frame(2, 200L, accel = 17.0))
        highRpm.accept(frame(3, 10_200L, accel = 17.0, rpm = 2501))
        assertEquals(PracticeOutcome.HIGH_RPM, highRpm.outcome)
    }

    @Test fun acceleratorNeedsEightOfTenSecondsInTheBand() {
        for ((back, outcome) in listOf(3_200L to PracticeOutcome.PASSED, 3_201L to PracticeOutcome.TIMED_OUT)) {
            val run = session(Exercise.ACCEL_HOLD)
            run.drive(200L to 20.0, 1_200L to 30.0, back to 20.0, 10_200L to 20.0)
            assertEquals(outcome, run.outcome)
            assertEquals(1, (run.score as AccelScore).exits)
        }
    }

    @Test fun acceleratorThatNeverReachesTheBandTimesOutWithoutAScore() {
        val run = session(Exercise.ACCEL_HOLD)
        run.drive(200L to 5.0, 5_100L to 14.9)
        assertNull(run.outcome)
        run.tick(5_101L)
        assertEquals(PracticeOutcome.TIMED_OUT, run.outcome)
        assertNull(run.score)

        val reached = session(Exercise.ACCEL_HOLD)
        reached.drive(5_100L to 15.0)
        reached.tick(60_000L) // Scoring ends on data, not on the screen clock.
        assertNull(reached.outcome)
    }

    @Test fun pausingAScoredHoldStartsItAgain() {
        val run = session(Exercise.ACCEL_HOLD)
        run.drive(200L to 20.0, 6_200L to 20.0)
        run.pause(R.string.practice_background, 6_300L)
        assertNull(run.score)
        assertEquals(0L, run.measuredMs)
        assertEquals(6_200L, run.activeDurationMs(0))
        run.arm()
        run.cueShown(9_000L, frame(1, 9_000L))
        run.accept(frame(2, 9_500L, accel = 20.0))
        run.accept(frame(3, 15_000L, accel = 20.0))
        assertNull(run.outcome)
        run.accept(frame(4, 19_500L, accel = 20.0))
        assertEquals(PracticeOutcome.PASSED, run.outcome)
    }

    @Test fun brakeHoldCountsReleasesButNotPauses() {
        val run = session(Exercise.BRAKE_HOLD)
        run.accept(frame(2, 200L, brake = true))
        run.accept(frame(3, 900L))
        run.accept(frame(4, 1_000L))
        run.accept(frame(5, 1_100L, brake = true))
        run.pause(R.string.practice_background, 1_200L)
        run.arm()
        run.cueShown(5_000L, frame(1, 5_000L))
        run.accept(frame(2, 5_100L, brake = true))
        run.accept(frame(3, 8_100L, brake = true))
        assertEquals(PracticeOutcome.PASSED, run.outcome)
        assertEquals(BrakeHoldScore(1), run.score)
    }

    @Test fun missingSequencePausesAndNewCueResetsHoldWithoutCountingPause() {
        val run = session(Exercise.BRAKE_HOLD)
        run.accept(frame(2, 200L, brake = true))
        run.accept(frame(2, 3100L, brake = true))
        assertEquals(0L, run.heldMs)
        run.accept(frame(4, 3200L, brake = true))
        assertEquals(PracticePhase.PAUSED, run.phase)
        assertEquals(R.string.practice_sample_gap, run.pauseReason)
        assertEquals(3100L, run.activeDurationMs(0))
        run.tick(20000L)
        assertEquals(3100L, run.activeDurationMs(0))
        run.arm()
        run.cueShown(23000L, frame(1, 23000L))
        assertEquals(11900L, run.remainingMs(23000L))
        run.accept(frame(2, 23100L, brake = true))
        run.accept(frame(3, 26099L, brake = true))
        assertNull(run.outcome)
        run.accept(frame(4, 26100L, brake = true))
        assertEquals(PracticeOutcome.PASSED, run.outcome)
    }

    @Test fun endingDuringPauseRecordsItsCause() {
        val run = session(Exercise.BRAKE_HOLD)
        run.pause(R.string.prep_reconnecting, 300L)
        run.end(400L)
        assertEquals(PracticeOutcome.INTERRUPTED, run.outcome)
        assertEquals(R.string.prep_reconnecting, run.outcomeReason)
        assertEquals(200L, run.activeDurationMs(500L))
    }

    @Test fun endingWhileActiveRecordsTimeThroughTheEndAndFreezesIt() {
        val run = session(Exercise.ACCEL_HOLD)
        run.end(950L)
        assertEquals(PracticeOutcome.ENDED, run.outcome)
        assertEquals(850L, run.activeDurationMs(15000L))
    }

    @Test fun reactionPauseFreezesActiveTimeButResumeGetsTheFullReactionWindow() {
        val run = session(Exercise.BRAKE_REACTION)
        run.pause(R.string.practice_background, 500L)
        run.pause(R.string.prep_reconnecting, 600L)
        run.tick(4000L)
        assertEquals(400L, run.activeDurationMs(0))
        assertEquals(1, run.pauseCount)

        run.arm()
        run.cueShown(5000L, frame(1, 5000L))
        assertEquals(1500L, run.remainingMs(5000L))
        run.pause(R.string.prep_reconnecting, 5200L)
        assertEquals(600L, run.activeDurationMs(0))
        assertEquals(2, run.pauseCount)
    }
}
