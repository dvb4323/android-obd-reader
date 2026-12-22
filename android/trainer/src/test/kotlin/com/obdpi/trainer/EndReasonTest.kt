package com.obdpi.trainer

import com.obdpi.client.ConnectionState.CONNECTED
import com.obdpi.client.VehicleSnapshot
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Test

class EndReasonTest {
    @Test fun rulesAreSavedWithTheirNumbers() {
        assertEquals(EndReason(R.string.result_too_few, listOf(4L, 5L)),
            parseReason(reasonCode(Exercise.BRAKE_REACTION, PracticeOutcome.TIMED_OUT, scored = true)!!))
        assertEquals(EndReason(R.string.result_band_not_reached, listOf(5_000L)),
            parseReason(reasonCode(Exercise.ACCEL_HOLD, PracticeOutcome.TIMED_OUT, scored = false)!!))
        assertEquals(EndReason(R.string.result_band_too_short, listOf(80L)),
            parseReason(reasonCode(Exercise.ACCEL_HOLD, PracticeOutcome.TIMED_OUT, scored = true)!!))
        assertNull(reasonCode(Exercise.BRAKE_HOLD, PracticeOutcome.PASSED, scored = true))
    }

    @Test fun sentencesFromOlderAttemptsAreNotCodes() {
        assertNull(parseReason("Đã hết thời gian của bài tập."))
        assertNull(parseReason("too_few: bốn"))
    }

    @Test fun everySafetyReasonHasACode() {
        for (reason in listOf("link_down", "gear_unknown", "gear_not_allowed:D", "speed_unknown", "vehicle_moving",
            "rpm_unknown", "engine_off", "parking_brake_unknown", "parking_brake_off", "settling", "something_new")) {
            val sample = VehicleSnapshot(Json.parseToJsonElement(
                """{"v":1,"link":{"type":"simulator","state":"up"},"interlock":{"ok":false,"reasons":["$reason"]}}""",
            ).jsonObject, 0L)
            val blocker = preparationStatus(Exercise.BRAKE_HOLD, CONNECTED, null, sample).blocker!!
            assertNotNull(reason, reasonCode(blocker))
        }
    }
}
