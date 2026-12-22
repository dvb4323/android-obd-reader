package com.obdpi.trainer

import com.obdpi.client.ConnectionState.CONNECTED
import com.obdpi.client.ConnectionState.DISCONNECTED
import com.obdpi.client.VehicleSnapshot
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Test

class PreparationStatusTest {
    private fun snapshot(
        source: String = "simulator",
        brake: Boolean = false,
        passInterlock: Boolean = true,
        accel: Double = 0.0,
        rpm: Int = 850,
    ) = VehicleSnapshot(
        Json.parseToJsonElement("""
            {
              "v":1, "link":{"type":"$source","state":"up"},
              "brake_on":$brake, "accel_pct":$accel, "rpm":$rpm,
              "valid":{"brake_on":true,"accel_pct":true,"rpm":true},
              "interlock":{"ok":$passInterlock,"reasons":["gear_not_allowed:D"]}
            }
        """).jsonObject, 0L,
    )

    @Test fun readyBrakeExercisesRequireReleasedPedalAndLiveInterlock() {
        val exercise = Exercise.BRAKE_REACTION
        val ready = preparationStatus(exercise, CONNECTED, null, snapshot())
        assertNull(ready.blocker)
        assertEquals(false, ready.brake)

        val pressed = preparationStatus(exercise, CONNECTED, null, snapshot(brake = true))
        assertEquals(true, pressed.brake)
        assertEquals(R.string.prep_release_brake, pressed.blocker)
        assertEquals(R.string.prep_gear_neutral,
            preparationStatus(exercise, CONNECTED, null, snapshot(passInterlock = false)).blocker)
        assertEquals(R.string.source_stale, preparationStatus(exercise, CONNECTED, null, null).blocker)
        assertEquals(R.string.prep_connect_gateway,
            preparationStatus(exercise, DISCONNECTED, null, snapshot()).blocker)
        assertEquals(R.string.prep_reconnecting,
            preparationStatus(exercise, DISCONNECTED, null, null, hasReceivedData = true).blocker)
    }

    @Test fun acceleratorInitialPositionAndRpmUseSimulatorLimits() {
        val exercise = Exercise.ACCEL_HOLD
        assertEquals(R.string.prep_release_accel,
            preparationStatus(exercise, CONNECTED, null, snapshot(accel = 15.0)).blocker)
        assertEquals(R.string.prep_high_rpm,
            preparationStatus(exercise, CONNECTED, null, snapshot(rpm = 2501)).blocker)
        assertNull(preparationStatus(exercise, CONNECTED, null, snapshot(accel = 14.0, rpm = 2500)).blocker)
        assertNull(preparationStatus(exercise, CONNECTED, null, snapshot(accel = 14.99)).blocker)
        assertEquals(R.string.prep_profile_unconfirmed,
            preparationStatus(exercise, CONNECTED, null, snapshot(source = "elm")).blocker)
    }

    @Test fun pedalsHaveNoReadingWithoutTrustedData() {
        val exercise = Exercise.ACCEL_HOLD
        val live = preparationStatus(exercise, CONNECTED, null, snapshot(accel = 8.0, brake = true))
        assertEquals(8.0, live.accel!!, 0.001)
        assertEquals(true, live.brake)
        for (status in listOf(
            preparationStatus(exercise, DISCONNECTED, null, null, hasReceivedData = true),
            preparationStatus(exercise, CONNECTED, null, null, hasReceivedData = true),
        )) {
            assertNotNull(status.blocker)
            assertNull(status.accel)
            assertNull(status.brake)
        }
    }

    @Test fun headlineNamesAnActionOnlyWhenTheLearnerCanTakeOne() {
        assertEquals(R.string.check_brake, blockerAction(R.string.prep_release_brake))
        assertEquals(R.string.check_accel, blockerAction(R.string.prep_high_rpm))
        assertEquals(R.string.prep_park_off, blockerAction(R.string.prep_park_off))
        assertNull(blockerAction(R.string.prep_reconnecting))
        assertNull(blockerAction(R.string.prep_gear_unknown))
    }
}
