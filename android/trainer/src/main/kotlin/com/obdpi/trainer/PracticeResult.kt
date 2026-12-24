package com.obdpi.trainer

import android.os.Bundle

internal data class PracticeResult(
    val attemptId: String,
    val exercise: Exercise,
    val outcome: PracticeOutcome,
    /** A code from EndReason.kt. */
    val reason: String?,
    val measuredMs: Long?,
    val activeMs: Long,
    val pauseCount: Int,
    val startedAtMs: Long,
    val endedAtMs: Long,
    /** The contract's link type, or [UNKNOWN_SOURCE] when no data ever arrived. */
    val source: String,
    val score: PracticeScore? = null,
    /** Null for the guest. */
    val learnerId: String? = null,
    /** Conditions the car did not report and the instructor vouched for, as `confirm_manual` items. */
    val confirmed: Set<String> = emptySet(),
) {
    fun toBundle() = Bundle().apply {
        putString("attemptId", attemptId)
        putString("exercise", exercise.name)
        putString("outcome", outcome.name)
        putString("reason", reason)
        measuredMs?.let { putLong("measuredMs", it) }
        putLong("activeMs", activeMs)
        putInt("pauseCount", pauseCount)
        putLong("startedAtMs", startedAtMs)
        putLong("endedAtMs", endedAtMs)
        putString("source", source)
        putString("score", score?.encode())
        putString("learnerId", learnerId)
        putStringArrayList("confirmed", ArrayList(confirmed))
    }

    companion object {
        const val UNKNOWN_SOURCE = "unknown"

        fun fromBundle(bundle: Bundle): PracticeResult? {
            val id = bundle.getString("attemptId") ?: return null
            val exercise = Exercise.entries.find { it.name == bundle.getString("exercise") } ?: return null
            val outcome = PracticeOutcome.entries.find { it.name == bundle.getString("outcome") } ?: return null
            return PracticeResult(
                id, exercise, outcome, bundle.getString("reason"),
                bundle.getLong("measuredMs").takeIf { bundle.containsKey("measuredMs") },
                bundle.getLong("activeMs"), bundle.getInt("pauseCount"),
                bundle.getLong("startedAtMs"), bundle.getLong("endedAtMs"),
                bundle.getString("source") ?: UNKNOWN_SOURCE,
                decodeScore(exercise, bundle.getString("score")), bundle.getString("learnerId"),
                bundle.getStringArrayList("confirmed").orEmpty().toSet(),
            )
        }
    }
}
