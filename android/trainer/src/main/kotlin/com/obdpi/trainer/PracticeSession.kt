package com.obdpi.trainer

import com.obdpi.client.VehicleSnapshot
import java.util.UUID

internal const val BRAKE_HOLD_MS = 3_000L
internal const val BRAKE_REACTION_MS = 1_500L
internal const val ACCEL_TARGET_MIN = 15
internal const val ACCEL_TARGET_MAX = 25
internal const val SIM_RPM_LIMIT = 2500
internal const val HOLD_ATTEMPT_MS = 15_000L

internal enum class PracticePhase { CONNECTING, AWAIT_CUE, RUNNING, BETWEEN, PAUSED, FINISHED }

internal enum class PracticeOutcome { PASSED, TIMED_OUT, FALSE_STARTS, HIGH_RPM, ENDED, INTERRUPTED }

internal enum class ReactionFeedback { IN_TIME, MISSED, FALSE_START }

internal class PracticeSession(
    val exercise: Exercise,
    val attemptId: String = UUID.randomUUID().toString(),
    val startedAtMs: Long = System.currentTimeMillis(),
    initialActiveMs: Long = 0,
    initialPauseCount: Int = 0,
    initialScore: PracticeScore? = null,
    /** The contract's link type the attempt began with, null until there is one. An attempt never mixes sources. */
    var source: String? = null,
) {
    /** What the instructor had vouched for at any point of the attempt, because the car does not report it. */
    val confirmed: MutableSet<String> = mutableSetOf()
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

    /** Reaction exercise only: every cue so far, and what the last press meant while [PracticePhase.BETWEEN]. */
    var series = initialScore as? ReactionSeries ?: ReactionSeries()
        private set
    var feedback: ReactionFeedback? = null
        private set
    private var feedbackUntil = 0L
    private var releases = (initialScore as? BrakeHoldScore)?.releases ?: 0
    private var tracker: AccelTracker? = null
    private var accelScore = initialScore as? AccelScore
    private var steeringTracker: SteeringTracker? = null

    /** Steering exercise only: the positions done so far. */
    var steering = initialScore as? SteeringScore ?: SteeringScore()
        private set

    val score: PracticeScore? get() = when (exercise) {
        Exercise.BRAKE_HOLD -> BrakeHoldScore(releases)
        Exercise.BRAKE_REACTION -> series
        Exercise.ACCEL_HOLD -> accelScore
        Exercise.STEERING -> steering
    }

    /** The accelerator reached the band, so its position is being scored. */
    val scoring get() = tracker != null

    private var activeMs = initialActiveMs
    private var cueAt = 0L
    private var holdStarted: Long? = null
    private var previousSeq = 0L

    private val reaction get() = exercise == Exercise.BRAKE_REACTION
    val targetMs get() = when (exercise) {
        Exercise.BRAKE_HOLD -> BRAKE_HOLD_MS
        Exercise.BRAKE_REACTION -> BRAKE_REACTION_MS
        Exercise.ACCEL_HOLD -> ACCEL_SCORED_MS
        Exercise.STEERING -> STEER_HOLD_MS
    }
    private val windowMs get() = when (exercise) {
        Exercise.BRAKE_HOLD -> HOLD_ATTEMPT_MS - activeMs
        Exercise.BRAKE_REACTION -> BRAKE_REACTION_MS
        Exercise.ACCEL_HOLD -> if (scoring) Long.MAX_VALUE else ACCEL_REACH_MS
        Exercise.STEERING -> STEER_ATTEMPT_MS
    }

    fun arm() {
        if (phase == PracticePhase.CONNECTING || phase == PracticePhase.PAUSED || phase == PracticePhase.BETWEEN) {
            phase = PracticePhase.AWAIT_CUE
            pauseReason = null
            feedback = null
        }
    }

    fun cueShown(now: Long, baseline: VehicleSnapshot) {
        if (phase != PracticePhase.AWAIT_CUE) return
        cueAt = now
        previousSeq = baseline.seq
        if (exercise == Exercise.STEERING) {
            // The time over all positions only means something without a break, so resuming starts from the first.
            steeringTracker = SteeringTracker(now)
            steering = SteeringScore()
            measuredMs = 0
        }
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
            if (reaction) completeTry(null, sample.receivedAtMs)
            else finish(PracticeOutcome.TIMED_OUT, now = sample.receivedAtMs)
            return
        }
        if (reaction) {
            // The cue is armed only after a fresh, released-brake baseline.
            if (sample.brakeOn == true) {
                if (sinceCue < ANTICIPATION_MS) falseStart(sample.receivedAtMs)
                else completeTry(sinceCue, sample.receivedAtMs)
            }
            return
        }

        if (exercise == Exercise.ACCEL_HOLD) {
            acceptAccelerator(sample, sinceCue)
            return
        }
        if (exercise == Exercise.STEERING) {
            acceptSteering(sample)
            return
        }

        if (sample.brakeOn != true) {
            if (holdStarted != null) {
                resetHold = true
                releases++
            }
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

    private fun acceptAccelerator(sample: VehicleSnapshot, sinceCue: Long) {
        val now = sample.receivedAtMs
        if ((sample.rpm ?: 0.0) > SIM_RPM_LIMIT) {
            finish(PracticeOutcome.HIGH_RPM, now = now)
            return
        }
        val percent = sample.accelPct ?: return
        val running = tracker
        if (running == null) {
            if (inAccelBand(percent)) tracker = AccelTracker(sinceCue, now, percent)
            return
        }
        running.add(now, percent)
        val score = running.score() ?: return
        accelScore = score
        heldMs = score.scoredMs
        measuredMs = score.inBandMs
        if (running.done) finish(if (score.passed) PracticeOutcome.PASSED else PracticeOutcome.TIMED_OUT, now = now)
    }

    private fun acceptSteering(sample: VehicleSnapshot) {
        val tracker = steeringTracker ?: return
        tracker.add(sample.receivedAtMs, sample.steerDeg?.takeIf { it.isFinite() } ?: return)
        steering = tracker.score
        heldMs = tracker.heldMs
        measuredMs = steering.totalMs
        if (steering.passed) finish(PracticeOutcome.PASSED, now = sample.receivedAtMs)
    }

    fun tick(now: Long) {
        if (phase == PracticePhase.RUNNING && now - cueAt > windowMs) {
            if (reaction) completeTry(null, now) else finish(PracticeOutcome.TIMED_OUT, now = now)
        }
    }

    /** The brake went down before the cue, or too soon after it to be a reaction. The cue is repeated. */
    fun falseStart(now: Long) {
        if (!reaction || (phase != PracticePhase.AWAIT_CUE && phase != PracticePhase.RUNNING)) return
        activeMs = activeDurationMs(now)
        series = series.copy(falseStarts = series.falseStarts + 1)
        showFeedback(ReactionFeedback.FALSE_START, now)
        if (series.falseStarts > REACTION_FALSE_STARTS) finish(PracticeOutcome.FALSE_STARTS)
    }

    private fun completeTry(reactionMs: Long?, now: Long) {
        activeMs = activeDurationMs(now)
        series = series.copy(triesMs = series.triesMs + reactionMs)
        measuredMs = series.averageMs ?: 0
        showFeedback(if (reactionMs == null) ReactionFeedback.MISSED else ReactionFeedback.IN_TIME, now)
        if (series.triesMs.size >= REACTION_TRIES) {
            finish(if (series.passed) PracticeOutcome.PASSED else PracticeOutcome.TIMED_OUT)
        }
    }

    private fun showFeedback(value: ReactionFeedback, now: Long) {
        feedback = value
        feedbackUntil = now + REACTION_FEEDBACK_MS
        phase = PracticePhase.BETWEEN
    }

    /** Whether the last result has been on screen long enough to wait for the next cue. */
    fun readyForNextCue(now: Long) = phase == PracticePhase.BETWEEN && now >= feedbackUntil

    fun remainingMs(now: Long): Long = (windowMs - (now - cueAt)).coerceAtLeast(0)

    fun hasProcessed(sample: VehicleSnapshot): Boolean = sample.seq <= previousSeq

    fun pause(reason: Int, now: Long) {
        if (phase == PracticePhase.PAUSED || phase == PracticePhase.FINISHED) return
        activeMs = activeDurationMs(now)
        pauseCount++
        heldMs = 0
        holdStarted = null
        resetHold = false
        // Part of a scored hold can't be compared with a whole one, so resuming starts it again.
        if (scoring) {
            tracker = null
            accelScore = null
            measuredMs = 0
        }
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
