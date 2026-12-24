package com.obdpi.trainer

import com.obdpi.client.ConnectionState.CONNECTED
import com.obdpi.client.Hello
import com.obdpi.client.VehicleSnapshot
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class SteeringTest {
    private var seq = 1L

    private fun frame(time: Long, degrees: Double?, source: String = "elm") = VehicleSnapshot(Json.parseToJsonElement("""
        {"v":1,"seq":${seq++},"link":{"type":"$source","state":"up"},"steer_deg":$degrees,
         "valid":{"steer_deg":${degrees != null}},"interlock":{"ok":true,"reasons":[]}}
    """).jsonObject, time)

    private fun session(at: Long = 0) = PracticeSession(Exercise.STEERING).apply { begin(at) }

    private fun PracticeSession.begin(at: Long) {
        arm()
        cueShown(at, frame(at, 0.0))
    }

    /** Keeps the wheel at [degrees] with a reading every 100 ms. */
    private fun PracticeSession.hold(degrees: Double, from: Long, until: Long) {
        for (time in from..until step 100) accept(frame(time, degrees))
    }

    @Test fun passesAfterEveryPositionWasHeldInOrder() {
        val run = session()
        run.hold(90.0, 1_000, 2_000)
        assertEquals(listOf(2_000L), run.steering.stepsMs)
        run.hold(0.0, 2_500, 3_500)
        run.hold(-90.0, 4_000, 5_000)
        assertNull(run.outcome)
        run.hold(0.0, 6_000, 7_000)
        assertEquals(PracticeOutcome.PASSED, run.outcome)
        assertEquals(SteeringScore(listOf(2_000L, 1_500L, 1_500L, 2_000L)), run.score)
        assertEquals(7_000L, run.measuredMs)
        assertEquals(7_000L, run.activeDurationMs(9_000))
    }

    @Test fun toleranceIncludesItsLimitsAndTheHoldItsLastMillisecond() {
        for ((degrees, counts) in listOf(74.9 to false, 75.0 to true, 105.0 to true, 105.1 to false, -90.0 to false)) {
            val run = session()
            run.accept(frame(100, degrees))
            run.accept(frame(1_099, degrees))
            assertEquals(0, run.steering.stepsMs.size)
            run.accept(frame(1_100, degrees))
            assertEquals("$degrees", if (counts) 1 else 0, run.steering.stepsMs.size)
        }
    }

    @Test fun turningRightFirstOrPassingThroughDoesNotCount() {
        val run = session()
        run.hold(-90.0, 100, 3_000)
        assertEquals(SteeringScore(), run.score)
        run.hold(90.0, 3_100, 3_900)
        run.hold(120.0, 4_000, 4_500)
        assertEquals(SteeringScore(exits = 1), run.score)
        run.hold(90.0, 4_600, 5_600)
        assertEquals(1, run.steering.stepsMs.size)
    }

    @Test fun timeRunsOutAfterThirtySecondsAndKeepsWhatWasDone() {
        val run = session()
        run.hold(90.0, 100, 1_100)
        run.tick(30_000)
        assertNull(run.outcome)
        run.tick(30_001)
        assertEquals(PracticeOutcome.TIMED_OUT, run.outcome)
        assertEquals(1, run.steering.stepsMs.size)
        assertEquals("steps_unfinished:4:30", reasonCode(Exercise.STEERING, run.outcome!!, scored = true))
        assertEquals(listOf(4L, 30L), parseReason("steps_unfinished:4:30")!!.numbers)
    }

    @Test fun resumingStartsFromTheFirstPosition() {
        val run = session()
        run.hold(90.0, 100, 1_100)
        run.pause(R.string.source_stale, 2_000)
        assertEquals(1, run.steering.stepsMs.size)
        run.begin(10_000)
        assertEquals(SteeringScore(), run.score)
        assertEquals(0L, run.measuredMs)
        run.hold(90.0, 10_100, 11_100)
        assertEquals(listOf(1_100L), run.steering.stepsMs)
    }

    @Test fun startNeedsTheWheelNearTheCentreOnACheckedSource() {
        fun blocker(degrees: Double?, source: String = "elm", profile: String = "toyota_vios_obd"): Int? {
            val hello = Hello(Json.parseToJsonElement("""{"v":1,"vehicle":{"profile":{"id":"$profile"}}}""").jsonObject)
            return preparationStatus(Exercise.STEERING, CONNECTED, hello, frame(0, degrees, source)).blocker
        }
        assertNull(blocker(-15.0))
        assertNull(blocker(30.0))
        assertEquals(R.string.prep_centre_wheel, blocker(-30.1))
        assertEquals(R.string.prep_steer_wait, blocker(null))
        assertNull(blocker(0.0, "simulator", "simulator"))
        assertEquals(R.string.prep_profile_unconfirmed, blocker(0.0, profile = "bmw_fg"))
        assertEquals(R.string.prep_profile_unconfirmed, blocker(0.0, "replay"))
    }

    @Test fun shownAngleAndAdviceAgreeWithTheRules() {
        for (tenths in 0..1800) for (sign in listOf(1, -1)) {
            val degrees = sign * tenths / 10.0
            val shown = sign * shownDegrees(degrees).toDouble()
            for (target in STEER_TARGETS) assertEquals("$degrees at $target", inSteerBand(target, degrees), inSteerBand(target, shown))
        }
        assertEquals(R.string.practice_steer_left, steerCue(90, 40.0))
        assertEquals(R.string.practice_steer_back, steerCue(90, 120.0))
        assertEquals(R.string.practice_steer_right, steerCue(-90, 20.0))
        assertEquals(R.string.practice_steer_back, steerCue(-90, -120.0))
        assertEquals(R.string.practice_steer_centre, steerCue(0, -40.0))
    }

    @Test fun scoreSurvivesSavingAndOnlyFinishedRunsAreCompared() {
        val done = SteeringScore(listOf(2_001L, 1_500L, 1_500L, 2_000L), 1)
        assertEquals(done, decodeScore(Exercise.STEERING, done.encode()))
        assertNull(decodeScore(Exercise.STEERING, "{}"))
        fun attempt(id: String, score: SteeringScore) = AttemptSummary(id, Exercise.STEERING,
            if (score.passed) PracticeOutcome.PASSED else PracticeOutcome.TIMED_OUT, 0, "elm", score.totalMs, score)
        val slower = SteeringScore(listOf(3_000L, 3_000L, 3_000L, 3_000L))
        val attempts = listOf(attempt("c", done), attempt("b", SteeringScore(listOf(2_000L))), attempt("a", slower))
        assertEquals(listOf(12.0, null, 7.01), sessions(Exercise.STEERING, attempts).map { it.value })
        assertEquals(PracticeRecord(2, 3, 7_001), practiceRecord(Exercise.STEERING, attempts))
        assertEquals(1, trend(Exercise.STEERING, sessions(Exercise.STEERING, listOf(attempts[0], attempts[2]))))
    }

    /** Both turns as the driver made them on the real car, without knowing the rules. */
    @Test fun recordedTurnsOnTheRealCarPass() {
        val rows = javaClass.getResource("/vios_steering.csv")!!.readText().lines().drop(2).filter { it.isNotEmpty() }
            .map { line -> line.split(",").let { it[0].toLong() to it[2].toDouble() } }
        val run = session()
        for ((time, degrees) in rows) run.accept(frame(time, degrees))
        assertEquals(PracticeOutcome.PASSED, run.outcome)
        assertTrue("${run.score}", run.measuredMs in 15_000L..18_000L)
        // The other way round, the same drive must not get past the first position in the time it took to turn left.
        val mirrored = session()
        for ((time, degrees) in rows.filter { it.first < 10_000 }) mirrored.accept(frame(time, -degrees))
        assertFalse(mirrored.steering.stepsMs.isNotEmpty())
    }
}
