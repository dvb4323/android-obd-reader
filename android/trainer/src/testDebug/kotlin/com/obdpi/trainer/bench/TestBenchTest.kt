package com.obdpi.trainer.bench

import com.obdpi.client.VehicleClient
import com.obdpi.client.VehicleSnapshot
import com.obdpi.trainer.AccelScore
import com.obdpi.trainer.Exercise
import com.obdpi.trainer.PracticeOutcome
import com.obdpi.trainer.PracticePhase
import com.obdpi.trainer.PracticeSession
import com.obdpi.trainer.R
import com.obdpi.trainer.preparationStatus
import java.io.File
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

/** Runs exercises over the real path: simulated CAN, decoder, interlock, WebSocket, SDK, then the Trainer rules. */
class TestBenchTest {
    private val bench = TestBench(File("../../config/mock.yaml"), port = 0)
    private lateinit var client: VehicleClient
    private val scope = CoroutineScope(Dispatchers.IO)

    @Before fun open() {
        bench.start()
        client = VehicleClient(bench.url).start()
    }

    @After fun close() {
        scope.cancel()
        client.close()
        bench.stop()
    }

    private fun <T : Any> await(what: String, timeoutMs: Long = 8_000, read: () -> T?): T {
        val end = System.currentTimeMillis() + timeoutMs
        while (System.currentTimeMillis() < end) {
            read()?.let { return it }
            Thread.sleep(10)
        }
        throw AssertionError("Timed out waiting for $what")
    }

    private fun blocker(exercise: Exercise) =
        preparationStatus(exercise, client.connection.value, client.hello.value, client.latest()).blocker

    private fun awaitBlocker(exercise: Exercise, expected: Int?) =
        await("blocker $expected") { true.takeIf { client.latest() != null && blocker(exercise) == expected } }

    private fun begin(exercise: Exercise): PracticeSession {
        awaitBlocker(exercise, null)
        val session = PracticeSession(exercise)
        session.arm()
        session.cueShown(System.currentTimeMillis(), client.latest()!!)
        scope.launch { client.statePackets.collect { sample: VehicleSnapshot -> session.accept(sample) } }
        return session
    }

    @Test fun brakeHoldPassesWithTheBrakeHeld() {
        val session = begin(Exercise.BRAKE_HOLD)
        bench.set("brake_on" to true)
        await("result") { session.outcome }
        assertEquals(PracticeOutcome.PASSED, session.outcome)
        assertTrue("held ${session.measuredMs} ms", session.measuredMs >= 3_000)
    }

    @Test fun acceleratorInTheBandIsScored() {
        val session = begin(Exercise.ACCEL_HOLD)
        bench.set("accel_pct" to 20)
        val score = await("one second of scoring") { (session.score as AccelScore?)?.takeIf { it.scoredMs >= 1_000 } }
        assertEquals(100, score.bandPercent)
        assertEquals(20.0, score.meanPercent, 1.0)
        assertTrue("reached after ${score.reachMs} ms", score.reachMs in 1L..1_000L)
    }

    @Test fun acceleratorAboveTheRpmLimitFails() {
        val session = begin(Exercise.ACCEL_HOLD)
        bench.set("accel_pct" to 60)
        assertEquals(PracticeOutcome.HIGH_RPM, await("result") { session.outcome })
    }

    @Test fun reactionSessionMeasuresEveryCue() {
        val session = PracticeSession(Exercise.BRAKE_REACTION)
        scope.launch { client.statePackets.collect { sample: VehicleSnapshot -> session.accept(sample) } }
        while (session.outcome == null) {
            bench.set("brake_on" to false)
            awaitBlocker(Exercise.BRAKE_REACTION, null)
            val done = session.series.triesMs.size
            session.arm()
            session.cueShown(System.currentTimeMillis(), client.latest()!!)
            Thread.sleep(300)
            bench.set("brake_on" to true)
            await("cue ${done + 1}") { true.takeIf { session.series.triesMs.size > done } }
        }
        assertEquals(PracticeOutcome.PASSED, session.outcome)
        assertEquals(5, session.series.inTime)
        assertTrue("tries ${session.series.triesMs}", session.series.triesMs.all { it!! in 300L..600L })
    }

    @Test fun steeringPassesThroughEveryPosition() {
        bench.set("steer_deg" to 60)
        awaitBlocker(Exercise.STEERING, R.string.prep_centre_wheel)
        bench.set("steer_deg" to 0)
        val session = begin(Exercise.STEERING)
        for ((step, degrees) in listOf(90, 0, -90, 0).withIndex()) {
            bench.set("steer_deg" to degrees)
            await("step ${step + 1}") { true.takeIf { session.steering.stepsMs.size > step } }
        }
        assertEquals(PracticeOutcome.PASSED, session.outcome)
        assertTrue("${session.steering}", session.steering.exits == 0 && session.steering.stepsMs.all { it in 1_000L..1_500L })
        bench.set("steer_deg" to 0)
    }

    @Test fun carConditionsBlockPracticeAndRecover() {
        awaitBlocker(Exercise.BRAKE_REACTION, null)
        bench.set("gear" to "D")
        awaitBlocker(Exercise.BRAKE_REACTION, R.string.prep_gear_neutral)
        bench.set("gear" to "N", "parking_brake" to false)
        awaitBlocker(Exercise.BRAKE_REACTION, R.string.prep_park_off)
        bench.set("parking_brake" to true, "brake_on" to true)
        awaitBlocker(Exercise.BRAKE_REACTION, R.string.prep_release_brake)
    }

    @Test fun stoppingTheSourceLeavesNoUsableSample() {
        val session = begin(Exercise.BRAKE_HOLD)
        bench.stop()
        await("lost data") { true.takeIf { client.latest() == null } }
        assertEquals(PracticePhase.RUNNING, session.phase)
        assertTrue(blocker(Exercise.BRAKE_HOLD) != null)
    }
}
