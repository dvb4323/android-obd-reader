package com.obdpi.trainer

internal enum class Exercise(
    val title: Int, val summary: Int, val instructions: Int, val symbol: Int,
    val requiredSignals: List<String>, val goal: Int,
) {
    BRAKE_HOLD(R.string.brake_hold, R.string.brake_hold_summary, R.string.brake_hold_help,
        R.drawable.ic_hold, listOf("brake_on"), R.string.prep_goal_brake_hold),
    BRAKE_REACTION(R.string.brake_reaction, R.string.brake_reaction_summary, R.string.brake_reaction_help,
        R.drawable.ic_reaction, listOf("brake_on"), R.string.prep_goal_brake_reaction),
    ACCEL_HOLD(R.string.accel_hold, R.string.accel_hold_summary, R.string.accel_hold_help,
        R.drawable.ic_accel, listOf("accel_pct", "rpm"), R.string.prep_goal_accel_hold),
    STEERING(R.string.steering, R.string.steering_summary, R.string.steering_help,
        R.drawable.ic_steering, listOf("steer_deg"), R.string.prep_goal_steering),
}
