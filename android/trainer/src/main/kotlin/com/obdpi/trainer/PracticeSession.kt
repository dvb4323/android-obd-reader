package com.obdpi.trainer

import com.obdpi.client.VehicleSnapshot
import java.util.UUID

internal const val BRAKE_HOLD_MS = 3_000L
internal const val BRAKE_REACTION_MS = 1_500L
internal const val ACCEL_HOLD_MS = 2_000L
internal const val ACCEL_TARGET_MIN = 15
internal const val ACCEL_TARGET_MAX = 25
internal const val SIM_RPM_LIMIT = 2500
internal const val HOLD_ATTEMPT_MS = 15_000L

internal enum class PracticePhase { CONNECTING, AWAIT_CUE, RUNNING, PAUSED, FINISHED }

internal enum class PracticeOutcome { PASSED, TIMED_OUT, HIGH_RPM, ENDED, INTERRUPTED }

internal class PracticeSession(
    val exercise: Exercise,
    val attemptId: String = UUID.randomUUID().toString(),
    val startedAtMs: Long = System.currentTimeMillis(),
    initialActiveMs: Long = 0,
    initialPauseCount: Int = 0,
) {
    var phase = PracticePhase.CONNECTING
        private set
    var pauseReason: Int? = null
        private set
    var pauseCount = initialPauseCount
        private set
    var outcome: PracticeOutcome? = null
        private set
    var outcomeReason: Int? = null
        private set
    var measuredMs = 0L
        private set
    var heldMs = 0L
        private set
    var resetHold = false
        private set

    private var activeMs = initialActiveMs
    private var cueAt = 0L
    private var holdStarted: Long? = null
    private var previousSeq = 0L

    val pausedActiveMs get() = activeMs

    private val reaction get() = exercise == Exercise.BRAKE_REACTION
    val targetMs get() = when (exercise) {
        Exercise.BRAKE_HOLD -> BRAKE_HOLD_MS
        Exercise.BRAKE_REACTION -> BRAKE_REACTION_MS
        Exercise.ACCEL_HOLD -> ACCEL_HOLD_MS
    }
    private val windowMs get() = if (reaction) BRAKE_REACTION_MS else HOLD_ATTEMPT_MS - activeMs

    fun arm() {
        if (phase == PracticePhase.CONNECTING || phase == PracticePhase.PAUSED) {
            phase = PracticePhase.AWAIT_CUE
            pauseReason = null
        }
    }

    fun cueShown(now: Long, baseline: VehicleSnapshot) {
        if (phase != PracticePhase.AWAIT_CUE) return
        cueAt = now
        previousSeq = baseline.seq
        phase = PracticePhase.RUNNING
    }

    fun accept(sample: VehicleSnapshot) {
        if (phase != PracticePhase.RUNNING || sample.seq <= previousSeq) return
        if (sample.seq != previousSeq + 1) {
            pause(R.string.practice_sample_gap, sample.receivedAtMs)
            return
        }
        previousSeq = sample.seq
        if (sample.receivedAtMs <= cueAt) return
        val sinceCue = sample.receivedAtMs - cueAt
        if (sinceCue > windowMs) {
            finish(PracticeOutcome.TIMED_OUT, now = sample.receivedAtMs)
            return
        }
        if (reaction) {
            // The cue is armed only after a fresh, released-brake baseline.
            if (sample.brakeOn == true) {
                measuredMs = sinceCue
                finish(PracticeOutcome.PASSED, now = sample.receivedAtMs)
            }
            return
        }

        if (exercise == Exercise.ACCEL_HOLD && (sample.rpm ?: 0.0) > SIM_RPM_LIMIT) {
            finish(PracticeOutcome.HIGH_RPM, now = sample.receivedAtMs)
            return
        }
        val inPosition = when (exercise) {
            Exercise.BRAKE_HOLD -> sample.brakeOn == true
            Exercise.ACCEL_HOLD -> sample.accelPct?.let { it >= ACCEL_TARGET_MIN && it <= ACCEL_TARGET_MAX } == true
            Exercise.BRAKE_REACTION -> false
        }
        if (!inPosition) {
            if (holdStarted != null) resetHold = true
            holdStarted = null
            heldMs = 0
            return
        }
        resetHold = false
        val started = holdStarted ?: sample.receivedAtMs.also { holdStarted = it }
        heldMs = sample.receivedAtMs - started
        measuredMs = maxOf(measuredMs, heldMs)
        if (heldMs >= targetMs) finish(PracticeOutcome.PASSED, now = sample.receivedAtMs)
    }

    fun tick(now: Long) {
        if (phase == PracticePhase.RUNNING && now - cueAt > windowMs) {
            finish(PracticeOutcome.TIMED_OUT, now = now)
        }
    }

    fun remainingMs(now: Long): Long = (windowMs - (now - cueAt)).coerceAtLeast(0)

    fun hasProcessed(sample: VehicleSnapshot): Boolean = sample.seq <= previousSeq

    fun pause(reason: Int, now: Long) {
        if (phase == PracticePhase.PAUSED || phase == PracticePhase.FINISHED) return
        activeMs = activeDurationMs(now)
        pauseCount++
        heldMs = 0
        holdStarted = null
        resetHold = false
        pauseReason = reason
        phase = PracticePhase.PAUSED
    }

    fun end(now: Long) {
        if (phase == PracticePhase.PAUSED) finish(PracticeOutcome.INTERRUPTED, reason = pauseReason)
        else finish(PracticeOutcome.ENDED, now = now)
    }

    fun activeDurationMs(now: Long): Long =
        if (phase == PracticePhase.RUNNING) activeMs + (now - cueAt).coerceIn(0, windowMs) else activeMs

    fun finish(result: PracticeOutcome, measurement: Long = measuredMs, reason: Int? = null, now: Long? = null) {
        if (phase == PracticePhase.FINISHED) return
        if (now != null) activeMs = activeDurationMs(now)
        measuredMs = measurement
        outcome = result
        outcomeReason = reason
        phase = PracticePhase.FINISHED
    }
}
