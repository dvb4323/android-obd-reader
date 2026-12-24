package com.obdpi.trainer

import com.obdpi.client.ConnectionState
import com.obdpi.client.Hello
import com.obdpi.client.InterlockInfo
import com.obdpi.client.VehicleSnapshot
import kotlin.math.abs

internal data class PreparationStatus(
    val source: Int,
    val linkDown: Boolean = false,
    /** The exercise may use this source, so its goal applies. */
    val accepted: Boolean = false,
    /** Pedal and steering readings, null while there are none to trust. */
    val brake: Boolean? = null,
    val accel: Double? = null,
    val steer: Double? = null,
    val blocker: Int? = R.string.prep_connect_gateway,
)

internal fun preparationStatus(
    exercise: Exercise,
    connection: ConnectionState,
    hello: Hello?,
    sample: VehicleSnapshot?,
    hasReceivedData: Boolean = false,
): PreparationStatus {
    val gateway = chooserStatus(connection, hello, sample)
    val source = gateway.source
    if (source == R.string.source_wait) {
        return if (hasReceivedData) PreparationStatus(R.string.source_reconnecting, blocker = R.string.prep_reconnecting)
        else PreparationStatus(source)
    }
    if (source == R.string.source_stale) {
        return PreparationStatus(source, blocker = source)
    }
    if (sample == null || source in unavailableSources) return PreparationStatus(source, blocker = source)
    if (gateway.linkDown) {
        return PreparationStatus(source, linkDown = true, blocker = R.string.prep_link_down)
    }

    val accepted = acceptsSource(exercise, source, hello)
    val signal = gateway.signals[exercise] ?: R.string.signal_wait
    val accelerator = exercise == Exercise.ACCEL_HOLD
    val steering = exercise == Exercise.STEERING
    val accel = sample.accelPct?.takeIf { sample.isValid("accel_pct") && it in 0.0..100.0 }
    val rpm = sample.rpm?.takeIf { sample.isValid("rpm") && it.isFinite() && it >= 0 }
    val brake = sample.brakeOn?.takeIf { sample.isValid("brake_on") }
    val steer = sample.steerDeg?.takeIf { sample.isValid("steer_deg") && it.isFinite() }

    val blocker = when {
        !sample.interlockOk -> interlockBlocker(sample.interlock).let {
            // No point in asking the instructor to confirm for an exercise this car can't run.
            if (it == R.string.prep_confirm && !accepted) R.string.prep_profile_unconfirmed else it
        }
        // Before the pedals: waiting for a signal would never end on a car that doesn't send it.
        !accepted -> R.string.prep_profile_unconfirmed
        signal != R.string.signal_ok -> if (signal == R.string.signal_wait) {
            if (accelerator) R.string.prep_accel_wait
            else if (steering) R.string.prep_steer_wait
            else R.string.prep_brake_wait
        } else signal
        steering -> when {
            steer == null -> R.string.prep_steer_wait
            abs(steer) > STEER_START_LIMIT -> R.string.prep_centre_wheel
            else -> null
        }
        !accelerator && brake == true -> R.string.prep_release_brake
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
        accepted = accepted,
        brake = brake,
        accel = accel,
        steer = steer,
        blocker = blocker,
    )
}

/** What the learner can do about it, short enough for a headline. Null when it takes a sentence to explain. */
internal fun blockerAction(blocker: Int): Int? = when (blocker) {
    R.string.prep_release_brake -> R.string.check_brake
    R.string.prep_release_accel, R.string.prep_high_rpm -> R.string.check_accel
    R.string.prep_centre_wheel -> R.string.check_wheel
    R.string.prep_gear_neutral, R.string.prep_stop_vehicle, R.string.prep_engine_off, R.string.prep_park_off -> blocker
    else -> null
}

/** A picture of what has to be done before practice can go on. Null when there is only waiting to do. */
internal fun blockerIcon(blocker: Int): Int? = when (blocker) {
    R.string.prep_settling -> null
    R.string.prep_release_brake -> R.drawable.ic_need_brake
    R.string.prep_release_accel, R.string.prep_high_rpm -> R.drawable.ic_need_accel
    R.string.prep_centre_wheel -> R.drawable.ic_need_wheel
    R.string.prep_gear_neutral, R.string.prep_gear_unknown, R.string.prep_confirm -> R.drawable.ic_need_neutral
    R.string.prep_stop_vehicle, R.string.prep_speed_unknown -> R.drawable.ic_need_still
    R.string.prep_engine_off, R.string.prep_rpm_unknown -> R.drawable.ic_need_engine
    R.string.prep_park_off, R.string.prep_park_unknown -> R.drawable.ic_need_park
    else -> R.drawable.ic_need_signal
}

private val unavailableSources = setOf(
    R.string.source_incompatible, R.string.source_unknown,
)

/** What the car doesn't report, and the item of the gateway's `confirm_manual` that stands in for it. */
private val confirmable = mapOf("gear_unknown" to "gear", "parking_brake_unknown" to "parking_brake")

private fun interlockBlocker(interlock: InterlockInfo): Int {
    // Whatever the car does report comes first: the gateway takes a confirmation only once the rest is in order.
    val reason = interlock.reasons.firstOrNull { it !in confirmable } ?: interlock.reasons.firstOrNull()
    return if (confirmable[reason] in interlock.manual.canConfirm) R.string.prep_confirm else reasonBlocker(reason)
}

private fun reasonBlocker(reason: String?) = when (reason?.substringBefore(':')) {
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
