package com.obdpi.trainer

import com.obdpi.client.ConnectionState
import com.obdpi.client.Hello
import com.obdpi.client.VehicleSnapshot
import kotlin.math.floor

internal data class PreparationStatus(
    val source: Int,
    val linkDown: Boolean = false,
    val pedal: Int = R.string.prep_pedal_wait,
    val pedalPercent: Double? = null,
    val blocker: Int? = R.string.prep_connect_gateway,
    val showSimulatorGoal: Boolean = source == R.string.source_sim,
)

internal fun preparationStatus(
    exercise: Exercise,
    connection: ConnectionState,
    hello: Hello?,
    sample: VehicleSnapshot?,
    hasReceivedData: Boolean = false,
    previousSimulatorGoal: Boolean = false,
): PreparationStatus {
    val gateway = chooserStatus(connection, hello, sample)
    val source = gateway.source
    if (source == R.string.source_wait) {
        return if (hasReceivedData) {
            PreparationStatus(
                R.string.source_reconnecting,
                blocker = R.string.prep_reconnecting,
                showSimulatorGoal = previousSimulatorGoal,
            )
        } else PreparationStatus(source)
    }
    if (source == R.string.source_stale) {
        return PreparationStatus(source, blocker = source, showSimulatorGoal = previousSimulatorGoal)
    }
    if (sample == null || source in unavailableSources) return PreparationStatus(source, blocker = source)
    if (gateway.linkDown) {
        return PreparationStatus(source, linkDown = true, blocker = R.string.prep_link_down)
    }

    val signal = gateway.signals[exercise] ?: R.string.signal_wait
    val accelerator = exercise == Exercise.ACCEL_HOLD
    val accel = sample.accelPct?.takeIf { sample.isValid("accel_pct") && it in 0.0..100.0 }
    val rpm = sample.rpm?.takeIf { sample.isValid("rpm") && it.isFinite() && it >= 0 }
    val brake = sample.brakeOn?.takeIf { sample.isValid("brake_on") }
    val pedal = when {
        accelerator && accel != null -> R.string.prep_accel_position
        !accelerator && brake == true -> R.string.prep_brake_pressed
        !accelerator && brake == false -> R.string.prep_brake_released
        else -> R.string.prep_pedal_wait
    }

    val blocker = when {
        !sample.interlockOk -> interlockBlocker(sample.interlock.reasons.firstOrNull())
        signal != R.string.signal_ok -> if (signal == R.string.signal_wait) {
            if (accelerator) R.string.prep_accel_wait else R.string.prep_brake_wait
        } else signal
        !accelerator && brake == true -> R.string.prep_release_brake
        source != R.string.source_sim -> R.string.prep_profile_unconfirmed
        accelerator -> when {
            accel == null -> R.string.prep_accel_wait
            rpm == null -> R.string.prep_accel_wait
            rpm > SIM_RPM_LIMIT -> R.string.prep_high_rpm
            accel >= ACCEL_TARGET_MIN -> R.string.prep_release_accel
            else -> null
        }
        else -> null
    }

    return PreparationStatus(
        source = source,
        pedal = pedal,
        // Display tenths without rounding a value below the starting limit into the target band.
        pedalPercent = if (accelerator) accel?.let { floor(it * 10) / 10 } else null,
        blocker = blocker,
    )
}

/** A picture of what has to be done before practice can go on. Null when there is only waiting to do. */
internal fun blockerIcon(blocker: Int): Int? = when (blocker) {
    R.string.prep_settling -> null
    R.string.prep_release_brake -> R.drawable.ic_need_brake
    R.string.prep_release_accel, R.string.prep_high_rpm -> R.drawable.ic_need_accel
    R.string.prep_gear_neutral, R.string.prep_gear_unknown -> R.drawable.ic_need_neutral
    R.string.prep_stop_vehicle, R.string.prep_speed_unknown -> R.drawable.ic_need_still
    R.string.prep_engine_off, R.string.prep_rpm_unknown -> R.drawable.ic_need_engine
    R.string.prep_park_off, R.string.prep_park_unknown -> R.drawable.ic_need_park
    else -> R.drawable.ic_need_signal
}

private val unavailableSources = setOf(
    R.string.source_incompatible, R.string.source_unknown,
)

private fun interlockBlocker(reason: String?) = when (reason?.substringBefore(':')) {
    "link_down" -> R.string.prep_link_down
    "gear_unknown" -> R.string.prep_gear_unknown
    "gear_not_allowed" -> R.string.prep_gear_neutral
    "speed_unknown" -> R.string.prep_speed_unknown
    "vehicle_moving" -> R.string.prep_stop_vehicle
    "rpm_unknown" -> R.string.prep_rpm_unknown
    "engine_off" -> R.string.prep_engine_off
    "parking_brake_unknown" -> R.string.prep_park_unknown
    "parking_brake_off" -> R.string.prep_park_off
    "settling" -> R.string.prep_settling
    else -> R.string.prep_interlock_blocked
}
