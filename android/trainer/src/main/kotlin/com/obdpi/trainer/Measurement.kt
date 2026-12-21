package com.obdpi.trainer

/**
 * A measurement at the two decimals shown to the learner. Samples arrive about every 33 ms, so more digits would
 * suggest precision the signal doesn't have. Rounds away from the target: 2,996 s held must not read as 3,00 s.
 */
internal fun shownMs(exercise: Exercise, ms: Long): Long =
    if (exercise == Exercise.BRAKE_REACTION) (ms + 9) / 10 * 10 else ms / 10 * 10

/** What the brake hold fell short by, in the same rounding, or null when that says nothing useful. */
internal fun marginMs(exercise: Exercise, outcome: PracticeOutcome, measuredMs: Long?): Long? {
    if (exercise != Exercise.BRAKE_HOLD || outcome == PracticeOutcome.PASSED || measuredMs == null) return null
    return (BRAKE_HOLD_MS - shownMs(exercise, measuredMs)).takeIf { it > 0 }
}

/**
 * Passes among the attempts that ran to an outcome. Ended and interrupted attempts say nothing about skill.
 * [best] is the best session average in ms for reactions, the highest share of time in the band for the accelerator,
 * and the number of passes without letting go for the brake hold.
 */
internal data class PracticeRecord(val passed: Int, val completed: Int, val best: Long?)

internal fun practiceRecord(exercise: Exercise, attempts: List<AttemptSummary>): PracticeRecord? {
    val completed = attempts.filter {
        it.exercise == exercise && it.ruleVersion == ruleVersion(exercise) && it.outcome in setOf(
            PracticeOutcome.PASSED, PracticeOutcome.TIMED_OUT, PracticeOutcome.HIGH_RPM, PracticeOutcome.FALSE_STARTS,
        )
    }
    if (completed.isEmpty()) return null
    val passed = completed.filter { it.outcome == PracticeOutcome.PASSED }
    val best = when (exercise) {
        Exercise.BRAKE_HOLD -> passed.count { (it.score as? BrakeHoldScore)?.releases == 0 }.toLong().takeIf { it > 0 }
        Exercise.BRAKE_REACTION -> passed.mapNotNull { it.measuredMs }.minOrNull()
        Exercise.ACCEL_HOLD -> passed.mapNotNull { (it.score as? AccelScore)?.bandPercent?.toLong() }.maxOrNull()
    }
    return PracticeRecord(passed.size, completed.size, best)
}
