package com.obdpi.trainer

import kotlin.math.roundToInt

/**
 * A measurement at the two decimals shown to the learner. Samples arrive about every 33 ms, so more digits would
 * suggest precision the signal doesn't have. Rounds away from the target: 2,996 s held must not read as 3,00 s.
 */
internal fun shownMs(exercise: Exercise, ms: Long): Long =
    if (exercise == Exercise.BRAKE_REACTION || exercise == Exercise.STEERING) (ms + 9) / 10 * 10 else ms / 10 * 10

/** What the brake hold fell short by, in the same rounding, or null when that says nothing useful. */
internal fun marginMs(exercise: Exercise, outcome: PracticeOutcome, measuredMs: Long?): Long? {
    if (exercise != Exercise.BRAKE_HOLD || outcome == PracticeOutcome.PASSED || measuredMs == null) return null
    return (BRAKE_HOLD_MS - shownMs(exercise, measuredMs)).takeIf { it > 0 }
}

/** How far a car goes at 50 km/h in this time. */
internal fun travelMetres(ms: Long): Int = (ms * 50 / 3600.0).roundToInt()

/** Only names a direction when the average position was outside the band. Otherwise the foot was right but unsteady. */
internal fun accelAdvice(score: AccelScore): Int = when {
    score.meanPercent > ACCEL_TARGET_MAX -> R.string.coach_less_accel
    score.meanPercent < ACCEL_TARGET_MIN -> R.string.coach_more_accel
    score.exits == 0 -> R.string.accel_no_exits
    else -> R.string.coach_steady_foot
}

/**
 * The attempts that ran to an outcome under the current rules. Ended and interrupted ones say nothing about skill,
 * and older rules measured something else. A car and the simulator differ in pedal and delay, so only attempts from
 * the latest one's source count. [attempts] come newest first.
 */
internal fun comparableAttempts(exercise: Exercise, attempts: List<AttemptSummary>): List<AttemptSummary> {
    val finished = attempts.filter {
        it.exercise == exercise && it.ruleVersion == ruleVersion(exercise) && it.outcome in setOf(
            PracticeOutcome.PASSED, PracticeOutcome.TIMED_OUT, PracticeOutcome.HIGH_RPM, PracticeOutcome.FALSE_STARTS,
        )
    }
    return finished.filter { it.source == finished.first().source }
}

/**
 * Passes among the comparable attempts.
 * [best] is the best session average in ms for reactions, the shortest time in ms for steering, the highest share of time in the band for the accelerator,
 * and the number of passes without letting go for the brake hold.
 */
internal data class PracticeRecord(val passed: Int, val completed: Int, val best: Long?)

internal fun practiceRecord(exercise: Exercise, attempts: List<AttemptSummary>): PracticeRecord? {
    val completed = comparableAttempts(exercise, attempts)
    if (completed.isEmpty()) return null
    val passed = completed.filter { it.outcome == PracticeOutcome.PASSED }
    val best = when (exercise) {
        Exercise.BRAKE_HOLD -> passed.count { (it.score as? BrakeHoldScore)?.releases == 0 }.toLong().takeIf { it > 0 }
        Exercise.BRAKE_REACTION, Exercise.STEERING -> passed.mapNotNull { it.measuredMs }.minOrNull()
        Exercise.ACCEL_HOLD -> passed.mapNotNull { (it.score as? AccelScore)?.bandPercent?.toLong() }.maxOrNull()
    }
    return PracticeRecord(passed.size, completed.size, best)
}
