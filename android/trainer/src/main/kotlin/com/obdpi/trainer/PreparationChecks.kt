package com.obdpi.trainer

import com.obdpi.client.VehicleSnapshot
import kotlin.math.abs

/** The car doesn't report a [TO_CONFIRM] or [CONFIRMED] condition: the instructor looks and says so by tapping it. */
internal enum class CheckState { MET, NOT_MET, UNKNOWN, TO_CONFIRM, CONFIRMED }

internal data class PreparationCheck(
    val label: Int,
    val icon: Int,
    val state: CheckState,
    /** The item of the gateway's `confirm_manual` command, null when tapping does nothing. */
    val manual: String? = null,
)

/** Every starting condition at once, so the instructor can fix them together instead of one after another. */
internal fun preparationChecks(
    exercise: Exercise,
    status: PreparationStatus,
    sample: VehicleSnapshot?,
): List<PreparationCheck> {
    val live = sample?.takeIf { !status.linkDown && status.source in sourceNames.values }
    val reasons = live?.interlock?.reasons?.map { it.substringBefore(':') }?.toSet().orEmpty()
    fun condition(notMet: String, unknown: String) = when {
        live == null || "link_down" in reasons || unknown in reasons -> CheckState.UNKNOWN
        notMet in reasons -> CheckState.NOT_MET
        else -> CheckState.MET
    }
    val manual = live?.interlock?.manual?.takeIf { status.accepted }
    fun PreparationCheck.orConfirmed(item: String) = when {
        manual == null || item !in manual.canConfirm -> this
        item in manual.confirmed -> copy(state = CheckState.CONFIRMED, manual = item)
        else -> copy(state = CheckState.TO_CONFIRM, manual = item)
    }

    return buildList {
        add(PreparationCheck(R.string.check_engine, R.drawable.ic_need_engine, condition("engine_off", "rpm_unknown")))
        add(PreparationCheck(R.string.check_still, R.drawable.ic_need_still, condition("vehicle_moving", "speed_unknown")))
        add(PreparationCheck(R.string.check_gear, R.drawable.ic_need_neutral, condition("gear_not_allowed", "gear_unknown"))
            .orConfirmed("gear"))
        // The gateway only reports the parking brake as a reason when its profile requires it.
        val parking = PreparationCheck(R.string.check_park, R.drawable.ic_need_park,
            condition("parking_brake_off", "parking_brake_unknown")).orConfirmed("parking_brake")
        if (parking.state != CheckState.MET || live?.parkingBrake == true) add(parking)
        add(when (exercise) {
            Exercise.ACCEL_HOLD -> PreparationCheck(R.string.check_accel, R.drawable.ic_need_accel, when {
                live == null || status.accel == null -> CheckState.UNKNOWN
                status.accel < ACCEL_TARGET_MIN -> CheckState.MET
                else -> CheckState.NOT_MET
            })
            Exercise.STEERING -> PreparationCheck(R.string.check_wheel, R.drawable.ic_need_wheel, when {
                live == null || status.steer == null -> CheckState.UNKNOWN
                abs(status.steer) <= STEER_START_LIMIT -> CheckState.MET
                else -> CheckState.NOT_MET
            })
            Exercise.BRAKE_HOLD, Exercise.BRAKE_REACTION -> PreparationCheck(R.string.check_brake, R.drawable.ic_need_brake, when (status.brake) {
                false -> CheckState.MET
                true -> CheckState.NOT_MET
                null -> CheckState.UNKNOWN
            })
        })
    }
}
