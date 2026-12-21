package com.obdpi.trainer

/**
 * A measurement at the two decimals shown to the learner. Samples arrive about every 33 ms, so more digits would
 * suggest precision the signal doesn't have. Rounds away from the target: 2,996 s held must not read as 3,00 s.
 */
internal fun shownMs(exercise: Exercise, ms: Long): Long =
    if (exercise == Exercise.BRAKE_REACTION) (ms + 9) / 10 * 10 else ms / 10 * 10

/** What a hold fell short by, in the same rounding, or null when that says nothing useful. */
internal fun marginMs(exercise: Exercise, outcome: PracticeOutcome, measuredMs: Long?): Long? {
    // High RPM ends the attempt whatever the hold time was, so a time shortfall would name the wrong problem.
    if (measuredMs == null || outcome == PracticeOutcome.HIGH_RPM) return null
    val shown = shownMs(exercise, measuredMs)
    return when {
        exercise == Exercise.BRAKE_HOLD && outcome != PracticeOutcome.PASSED -> BRAKE_HOLD_MS - shown
        exercise == Exercise.ACCEL_HOLD && outcome != PracticeOutcome.PASSED -> ACCEL_HOLD_MS - shown
        else -> null
    }?.takeIf { it > 0 }
}

/** Passes among the attempts that ran to an outcome. Ended and interrupted attempts say nothing about skill. */
internal data class PracticeRecord(val passed: Int, val completed: Int, val bestAverageMs: Long?)

internal fun practiceRecord(exercise: Exercise, attempts: List<AttemptSummary>): PracticeRecord? {
    val completed = attempts.filter {
        it.exercise == exercise && it.outcome in setOf(
            PracticeOutcome.PASSED, PracticeOutcome.TIMED_OUT, PracticeOutcome.HIGH_RPM, PracticeOutcome.FALSE_STARTS,
        ) && (exercise != Exercise.BRAKE_REACTION || it.reaction != null) // One old single reaction isn't a session.
    }
    if (completed.isEmpty()) return null
    val passed = completed.filter { it.outcome == PracticeOutcome.PASSED }
    // A hold stops at its target, so only the reaction exercise has a best time worth showing.
    val best = if (exercise == Exercise.BRAKE_REACTION) passed.mapNotNull { it.measuredMs }.minOrNull() else null
    return PracticeRecord(passed.size, completed.size, best)
}
