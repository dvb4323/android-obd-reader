package com.obdpi.trainer

import com.obdpi.client.ConnectionState.CONNECTED
import com.obdpi.client.ConnectionState.DISCONNECTED
import com.obdpi.client.Hello
import com.obdpi.client.VehicleSnapshot
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import org.junit.Assert.assertEquals
import org.junit.Test

class ChooserStatusTest {
    private fun sample(brake: String = "false", version: Int = 1) = VehicleSnapshot(
        Json.parseToJsonElement("""
            {"v":$version,"link":{"type":"elm","state":"up"},"brake_on":$brake,
             "accel_pct":0,"rpm":800,"steer_deg":0,"valid":{"steer_deg":true,"brake_on":true,"accel_pct":true,"rpm":true}}
        """).jsonObject, 0L
    )

    @Test fun releasedBrakeAndZeroAcceleratorAreUsableSignals() {
        val screen = chooserStatus(CONNECTED, null, sample())
        assertEquals(R.string.source_elm, screen.source)
        for (exercise in Exercise.entries) assertEquals(R.string.signal_ok, screen.signals[exercise])
    }

    @Test fun missingValueWaitsWhileExplicitlyUnsupportedSignalHasAReason() {
        val screen = chooserStatus(CONNECTED, null, sample(brake = "null"))
        assertEquals(R.string.signal_wait, screen.signals[Exercise.BRAKE_HOLD])
        val hello = Hello(Json.parseToJsonElement("""{"v":1,"signals":["brake_on","accel_pct"]}""").jsonObject)
        assertEquals(R.string.signal_rpm_missing, chooserStatus(CONNECTED, hello, sample()).signals[Exercise.ACCEL_HOLD])
        assertEquals(R.string.signal_steer_missing, chooserStatus(CONNECTED, hello, sample()).signals[Exercise.STEERING])
    }

    @Test fun staleDisconnectedAndIncompatibleDataDoNotReportUsableSignals() {
        assertEquals(R.string.source_stale, chooserStatus(CONNECTED, null, null).source)
        assertEquals(ChooserStatus(), chooserStatus(DISCONNECTED, null, sample()))
        val screen = chooserStatus(CONNECTED, null, sample(version = 2))
        assertEquals(R.string.source_incompatible, screen.source)
        assertEquals(R.string.signal_unavailable, screen.signals[Exercise.BRAKE_REACTION])
    }
}
