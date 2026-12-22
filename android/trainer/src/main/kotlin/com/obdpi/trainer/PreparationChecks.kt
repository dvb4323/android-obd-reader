package com.obdpi.trainer

import com.obdpi.client.VehicleSnapshot

internal enum class CheckState { MET, NOT_MET, UNKNOWN }

internal data class PreparationCheck(val label: Int, val icon: Int, val state: CheckState)

/** Every starting condition at once, so the instructor can fix them together instead of one after another. */
internal fun preparationChecks(
    exercise: Exercise,
    status: PreparationStatus,
    sample: VehicleSnapshot?,
): List<PreparationCheck> {
    val live = sample?.takeIf { !status.linkDown && status.source in liveSources }
    val reasons = live?.interlock?.reasons?.map { it.substringBefore(':') }?.toSet().orEmpty()
    fun condition(notMet: String, unknown: String) = when {
        live == null || "link_down" in reasons || unknown in reasons -> CheckState.UNKNOWN
        notMet in reasons -> CheckState.NOT_MET
        else -> CheckState.MET
    }

    return buildList {
        add(PreparationCheck(R.string.check_engine, R.drawable.ic_need_engine, condition("engine_off", "rpm_unknown")))
        add(PreparationCheck(R.string.check_still, R.drawable.ic_need_still, condition("vehicle_moving", "speed_unknown")))
        add(PreparationCheck(R.string.check_gear, R.drawable.ic_need_neutral, condition("gear_not_allowed", "gear_unknown")))
        // The gateway only reports the parking brake as a reason when its profile requires it.
        val parking = condition("parking_brake_off", "parking_brake_unknown")
        if (parking != CheckState.MET || live?.parkingBrake == true) {
            add(PreparationCheck(R.string.check_park, R.drawable.ic_need_park, parking))
        }
        add(if (exercise == Exercise.ACCEL_HOLD) {
            PreparationCheck(R.string.check_accel, R.drawable.ic_need_accel, when {
                live == null || status.accel == null -> CheckState.UNKNOWN
                status.accel < ACCEL_TARGET_MIN -> CheckState.MET
                else -> CheckState.NOT_MET
            })
        } else {
            PreparationCheck(R.string.check_brake, R.drawable.ic_need_brake, when (status.brake) {
                false -> CheckState.MET
                true -> CheckState.NOT_MET
                null -> CheckState.UNKNOWN
            })
        })
    }
}

private val liveSources = setOf(
    R.string.source_sim, R.string.source_replay, R.string.source_elm, R.string.source_can,
)
