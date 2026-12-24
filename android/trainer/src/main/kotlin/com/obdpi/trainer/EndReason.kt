package com.obdpi.trainer

import android.content.Context

/**
 * Why an attempt ended, saved as a code plus its numbers ("too_few:4:5"). History turns it into text when it is
 * opened, so it follows the chosen language. Codes are stored on the device: add new ones, never rename them.
 */
private val reasons = mapOf(
    "timed_out" to R.string.practice_timed_out,
    "too_few" to R.string.result_too_few,
    "false_starts" to R.string.result_false_starts,
    "band_not_reached" to R.string.result_band_not_reached,
    "steps_unfinished" to R.string.result_steps_unfinished,
    "band_too_short" to R.string.result_band_too_short,
    "high_rpm" to R.string.prep_high_rpm,
    "interrupted" to R.string.practice_interrupted_detail,
    "source_changed" to R.string.result_source_changed,
    "left_screen" to R.string.practice_background,
    "sample_gap" to R.string.practice_sample_gap,
    "connect_gateway" to R.string.prep_connect_gateway,
    "gateway_lost" to R.string.prep_reconnecting,
    "stale" to R.string.source_stale,
    "incompatible" to R.string.source_incompatible,
    "unknown_source" to R.string.source_unknown,
    "link_down" to R.string.prep_link_down,
    "not_simulator" to R.string.prep_profile_unconfirmed,
    "brake_missing" to R.string.signal_brake_missing,
    "accel_missing" to R.string.signal_accel_missing,
    "rpm_missing" to R.string.signal_rpm_missing,
    "steer_missing" to R.string.signal_steer_missing,
    "steer_wait" to R.string.prep_steer_wait,
    "wheel_off_centre" to R.string.prep_centre_wheel,
    "brake_wait" to R.string.prep_brake_wait,
    "accel_wait" to R.string.prep_accel_wait,
    "brake_pressed" to R.string.prep_release_brake,
    "accel_pressed" to R.string.prep_release_accel,
    "gear_unknown" to R.string.prep_gear_unknown,
    "gear_not_neutral" to R.string.prep_gear_neutral,
    "speed_unknown" to R.string.prep_speed_unknown,
    "moving" to R.string.prep_stop_vehicle,
    "rpm_unknown" to R.string.prep_rpm_unknown,
    "engine_off" to R.string.prep_engine_off,
    "park_unknown" to R.string.prep_park_unknown,
    "park_off" to R.string.prep_park_off,
    "settling" to R.string.prep_settling,
    "confirm" to R.string.prep_confirm,
    "interlock" to R.string.prep_interlock_blocked,
)

/** The code for a reason the session gave as text, or null when it has none. */
internal fun reasonCode(text: Int): String? = reasons.entries.find { it.value == text }?.key

/** The code for an attempt that ended by the rules of its exercise. */
internal fun reasonCode(exercise: Exercise, outcome: PracticeOutcome, scored: Boolean): String? = when (outcome) {
    PracticeOutcome.TIMED_OUT -> when (exercise) {
        Exercise.BRAKE_HOLD -> "timed_out"
        Exercise.BRAKE_REACTION -> "too_few:$REACTION_PASS_TRIES:$REACTION_TRIES"
        Exercise.ACCEL_HOLD -> if (scored) "band_too_short:$ACCEL_PASS_PERCENT" else "band_not_reached:$ACCEL_REACH_MS"
        Exercise.STEERING -> "steps_unfinished:${STEER_TARGETS.size}:${STEER_ATTEMPT_MS / 1000}"
    }
    PracticeOutcome.FALSE_STARTS -> "false_starts:$REACTION_FALSE_STARTS"
    PracticeOutcome.HIGH_RPM -> "high_rpm"
    PracticeOutcome.INTERRUPTED -> "interrupted"
    PracticeOutcome.PASSED, PracticeOutcome.ENDED -> null
}

internal data class EndReason(val text: Int, val numbers: List<Long>)

/** Null for attempts saved before codes existed, which hold a finished sentence instead. */
internal fun parseReason(saved: String): EndReason? {
    val parts = saved.split(':')
    val text = reasons[parts[0]] ?: return null
    return EndReason(text, parts.drop(1).map { it.toLongOrNull() ?: return null })
}

internal fun Context.reasonText(saved: String): String {
    val reason = parseReason(saved) ?: return saved
    val values = reason.numbers.map { if (reason.text == R.string.result_band_not_reached) plainSeconds(it) else it }
    return getString(reason.text, *values.toTypedArray())
}
