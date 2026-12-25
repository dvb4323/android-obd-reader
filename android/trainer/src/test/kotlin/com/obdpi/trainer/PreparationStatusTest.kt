package com.obdpi.trainer

import com.obdpi.client.ConnectionState.CONNECTED
import com.obdpi.client.ConnectionState.DISCONNECTED
import com.obdpi.client.VehicleSnapshot
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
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
        assertEquals(R.string.prep_brake_released, ready.pedal)

        val pressed = preparationStatus(exercise, CONNECTED, null, snapshot(brake = true))
        assertEquals(R.string.prep_brake_pressed, pressed.pedal)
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
        val belowLimit = preparationStatus(exercise, CONNECTED, null, snapshot(accel = 14.99))
        assertNull(belowLimit.blocker)
        assertEquals(14.9, belowLimit.pedalPercent!!, 0.001)
        assertEquals(R.string.prep_profile_unconfirmed,
            preparationStatus(exercise, CONNECTED, null, snapshot(source = "elm")).blocker)
    }

    @Test fun simulatorGoalSurvivesConnectionGapsAndClearsWhenSourceChanges() {
        val exercise = Exercise.ACCEL_HOLD
        assertFalse(preparationStatus(exercise, DISCONNECTED, null, null).showSimulatorGoal)

        val simulator = preparationStatus(exercise, CONNECTED, null, snapshot(accel = 8.0))
        assertTrue(simulator.showSimulatorGoal)
        assertNull(simulator.blocker)

        val disconnected = preparationStatus(
            exercise, DISCONNECTED, null, null,
            hasReceivedData = true, previousSimulatorGoal = simulator.showSimulatorGoal,
        )
        val awaitingSample = preparationStatus(
            exercise, CONNECTED, null, null,
            hasReceivedData = true, previousSimulatorGoal = disconnected.showSimulatorGoal,
        )
        for (status in listOf(disconnected, awaitingSample)) {
            assertTrue(status.showSimulatorGoal)
            assertNotNull(status.blocker)
            assertEquals(R.string.prep_pedal_wait, status.pedal)
            assertNull(status.pedalPercent)
        }

        val recovered = preparationStatus(
            exercise, CONNECTED, null, snapshot(accel = 4.0),
            hasReceivedData = true, previousSimulatorGoal = awaitingSample.showSimulatorGoal,
        )
        assertTrue(recovered.showSimulatorGoal)
        assertNull(recovered.blocker)
        assertEquals(4.0, recovered.pedalPercent!!, 0.001)

        val adapter = preparationStatus(
            exercise, CONNECTED, null, snapshot(source = "elm"),
            hasReceivedData = true, previousSimulatorGoal = awaitingSample.showSimulatorGoal,
        )
        assertFalse(adapter.showSimulatorGoal)
        assertEquals(R.string.prep_profile_unconfirmed, adapter.blocker)
    }
}
