package com.obdpi.trainer

import com.obdpi.client.ConnectionState
import com.obdpi.client.Hello
import com.obdpi.client.VehicleSnapshot
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.intOrNull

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
    val source = when (sample.link.type) {
        "simulator" -> R.string.source_sim
        "replay" -> R.string.source_replay
        "elm" -> R.string.source_elm
        "socketcan" -> R.string.source_can
        else -> return ChooserStatus(R.string.source_unknown)
    }
    if (!sample.link.isUp) return ChooserStatus(source, linkDown = true)

    val advertised = hello?.takeIf { it.raw["signals"] is JsonArray }?.signals
    return ChooserStatus(source, signals = Exercise.entries.associateWith { exercise ->
        // A silent pedal is only "waiting". Only explicit capability evidence can rule it out.
        val missing = advertised?.let { fields -> exercise.requiredSignals.firstOrNull { it !in fields } }
        when (missing) {
            "brake_on" -> R.string.signal_brake_missing
            "accel_pct" -> R.string.signal_accel_missing
            "rpm" -> R.string.signal_rpm_missing
            else -> {
                val hasData = when (exercise) {
                    Exercise.BRAKE_HOLD, Exercise.BRAKE_REACTION -> sample.brakeOn != null
                    Exercise.ACCEL_HOLD -> sample.accelPct != null && sample.rpm != null
                }
                if (hasData && exercise.requiredSignals.all(sample::isValid)) R.string.signal_ok
                else R.string.signal_wait
            }
        }
    })
}
