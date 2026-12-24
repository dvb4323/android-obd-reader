package com.obdpi.trainer

import com.obdpi.client.ConnectionState
import com.obdpi.client.Hello
import com.obdpi.client.VehicleSnapshot
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.intOrNull

/** The contract's link types and their names on screen. Attempts are saved with the code, so never rename one. */
internal val sourceNames = mapOf(
    "simulator" to R.string.source_sim,
    "replay" to R.string.source_replay,
    "elm" to R.string.source_elm,
    "socketcan" to R.string.source_can,
)

/** Vehicle profiles whose brake switch and steering angle were checked on the car itself, see docs/VEHICLES.md. */
private val brakeAndSteeringConfirmed = setOf("toyota_vios_obd")

/**
 * Whether [exercise] may use readings from [source]. Says nothing about safety: the gateway's interlock decides
 * that, for every source alike.
 */
internal fun acceptsSource(exercise: Exercise, source: Int, hello: Hello?): Boolean = when (source) {
    R.string.source_sim -> true
    R.string.source_elm -> exercise != Exercise.ACCEL_HOLD && hello?.vehicleProfile in brakeAndSteeringConfirmed
    else -> false
}

private val Hello.vehicleProfile: String?
    get() = (((raw["vehicle"] as? JsonObject)?.get("profile") as? JsonObject)?.get("id") as? JsonPrimitive)?.contentOrNull

internal data class ChooserStatus(
    val source: Int = R.string.source_wait,
    val linkDown: Boolean = false,
    val signals: Map<Exercise, Int> = emptyMap(),
)

internal fun chooserStatus(connection: ConnectionState, hello: Hello?, sample: VehicleSnapshot?): ChooserStatus {
    if (connection != ConnectionState.CONNECTED) return ChooserStatus()
    val versions = listOfNotNull(hello?.raw, sample?.raw)
    if (versions.any { (it["v"] as? JsonPrimitive)?.intOrNull != 1 }) {
        return ChooserStatus(R.string.source_incompatible, signals = Exercise.entries.associateWith { R.string.signal_unavailable })
    }
    if (sample == null) return ChooserStatus(R.string.source_stale)
    val source = sourceNames[sample.link.type] ?: return ChooserStatus(R.string.source_unknown)
    if (!sample.link.isUp) return ChooserStatus(source, linkDown = true)

    val advertised = hello?.takeIf { it.raw["signals"] is JsonArray }?.signals
    return ChooserStatus(source, signals = Exercise.entries.associateWith { exercise ->
        // A silent pedal is only "waiting". Only explicit capability evidence can rule it out.
        val missing = advertised?.let { fields -> exercise.requiredSignals.firstOrNull { it !in fields } }
        when (missing) {
            "brake_on" -> R.string.signal_brake_missing
            "accel_pct" -> R.string.signal_accel_missing
            "rpm" -> R.string.signal_rpm_missing
            "steer_deg" -> R.string.signal_steer_missing
            else -> {
                val hasData = when (exercise) {
                    Exercise.BRAKE_HOLD, Exercise.BRAKE_REACTION -> sample.brakeOn != null
                    Exercise.ACCEL_HOLD -> sample.accelPct != null && sample.rpm != null
                    Exercise.STEERING -> sample.steerDeg != null
                }
                if (hasData && exercise.requiredSignals.all(sample::isValid)) R.string.signal_ok
                else R.string.signal_wait
            }
        }
    })
}
