package com.obdpi.trainer

import kotlin.math.ceil

/** More sessions than this would crowd the chart, so it shows the latest ones. */
internal const val PROGRESS_MAX = 30

/**
 * One session on the chart. [number] counts the learner's finished sessions of the exercise from 1.
 * [value] is null when the session has nothing that can be compared, which leaves a gap instead of a made-up score.
 */
internal data class ProgressPoint(val number: Int, val value: Double?, val passed: Boolean, val endedAtMs: Long)

/** Sessions from oldest to newest on an axis from 0 to [top], with a line every [step]. */
internal data class Progress(val points: List<ProgressPoint>, val step: Double, val top: Double, val goal: Double?)

/** The comparable attempts from oldest to newest. [attempts] come newest first, the way the store lists them. */
internal fun sessions(exercise: Exercise, attempts: List<AttemptSummary>): List<ProgressPoint> =
    comparableAttempts(exercise, attempts).asReversed().mapIndexed { index, attempt ->
        ProgressPoint(
            index + 1, progressValue(exercise, attempt), attempt.outcome == PracticeOutcome.PASSED, attempt.endedAtMs,
        )
    }

/**
 * The latest session against the one before: above 0 when it went better, below when worse. A pass beats a miss.
 * Null when there is nothing fair to say. The times and early releases of two misses don't tell which was better.
 */
internal fun trend(exercise: Exercise, sessions: List<ProgressPoint>): Int? {
    if (sessions.size < 2) return null
    val (before, latest) = sessions.takeLast(2)
    if (latest.passed != before.passed) return latest.passed.compareTo(before.passed)
    val was = before.value ?: return null
    val now = latest.value ?: return null
    return if (exercise == Exercise.ACCEL_HOLD) now.compareTo(was) else if (latest.passed) was.compareTo(now) else null
}

/** Null until there are two sessions to compare. */
internal fun progress(exercise: Exercise, attempts: List<AttemptSummary>): Progress? {
    val points = sessions(exercise, attempts).takeLast(PROGRESS_MAX)
    val values = points.mapNotNull { it.value }
    if (values.size < 2) return null
    val highest = values.max()
    return when (exercise) {
        Exercise.ACCEL_HOLD -> Progress(points, 50.0, 100.0, ACCEL_PASS_PERCENT.toDouble())
        Exercise.BRAKE_REACTION -> {
            val step = if (highest <= 1.0) 0.25 else 0.5
            Progress(points, step, ceil(highest / step) * step, null)
        }
        Exercise.BRAKE_HOLD -> {
            val step = ceil(highest / 4).coerceAtLeast(1.0)
            Progress(points, step, (ceil(highest / step) * step).coerceAtLeast(2.0), null)
        }
        Exercise.STEERING -> {
            val step = ceil(highest / 4).coerceAtLeast(1.0)
            Progress(points, step, ceil(highest / step) * step, null)
        }
    }
}

/** Seconds for reactions and for all steering positions, percent of the time in the band for the accelerator, early releases for the brake hold. */
private fun progressValue(exercise: Exercise, attempt: AttemptSummary): Double? = when (val score = attempt.score) {
    is ReactionSeries -> score.averageMs?.let { shownMs(exercise, it) / 1000.0 }
    // A hold cut short by high engine speed covers less time, so its share means something else.
    is AccelScore -> score.bandPercent.toDouble().takeIf { score.scoredMs >= ACCEL_SCORED_MS }
    is BrakeHoldScore -> score.releases.toDouble()
    is SteeringScore -> if (score.passed) shownMs(exercise, score.totalMs) / 1000.0 else null
    null -> null
}
