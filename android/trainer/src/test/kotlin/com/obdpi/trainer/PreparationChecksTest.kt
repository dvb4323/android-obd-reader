package com.obdpi.trainer

import com.obdpi.client.ConnectionState.CONNECTED
import com.obdpi.client.ConnectionState.DISCONNECTED
import com.obdpi.client.VehicleSnapshot
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class PreparationChecksTest {
    private fun checks(
        exercise: Exercise = Exercise.BRAKE_HOLD,
        reasons: String = "",
        brake: Boolean = false,
        accel: Double = 0.0,
        parking: String = "true",
        link: String = "up",
    ): Map<Int, CheckState> {
        val sample = VehicleSnapshot(Json.parseToJsonElement("""
            {"v":1, "link":{"type":"simulator","state":"$link"},
             "brake_on":$brake, "accel_pct":$accel, "rpm":850, "parking_brake":$parking,
             "valid":{"brake_on":true,"accel_pct":true,"rpm":true},
             "interlock":{"ok":${reasons.isEmpty()},"reasons":[$reasons]}}
        """).jsonObject, 0L)
        return preparationChecks(exercise, preparationStatus(exercise, CONNECTED, null, sample), sample)
            .associate { it.label to it.state }
    }

    @Test fun everyFailingConditionIsShownAtOnce() {
        val shown = checks(reasons = """"gear_not_allowed:D","vehicle_moving","parking_brake_off"""", brake = true)
        assertEquals(CheckState.NOT_MET, shown[R.string.check_gear])
        assertEquals(CheckState.NOT_MET, shown[R.string.check_still])
        assertEquals(CheckState.NOT_MET, shown[R.string.check_park])
        assertEquals(CheckState.NOT_MET, shown[R.string.check_brake])
        assertEquals(CheckState.MET, shown[R.string.check_engine])
    }

    @Test fun missingSignalsAreUnknownNotFailed() {
        val shown = checks(reasons = """"gear_unknown","rpm_unknown"""")
        assertEquals(CheckState.UNKNOWN, shown[R.string.check_gear])
        assertEquals(CheckState.UNKNOWN, shown[R.string.check_engine])
    }

    @Test fun parkingBrakeIsLeftOutWhenTheProfileDoesNotRequireOrReportIt() {
        assertFalse(R.string.check_park in checks(parking = "null"))
        assertFalse(R.string.check_park in checks(parking = "false"))
        assertEquals(CheckState.MET, checks()[R.string.check_park])
    }

    @Test fun nothingIsMetWithoutLiveData() {
        val offline = preparationChecks(
            Exercise.ACCEL_HOLD, preparationStatus(Exercise.ACCEL_HOLD, DISCONNECTED, null, null), null,
        )
        assertTrue(offline.none { it.state == CheckState.MET })
        assertTrue(checks(link = "down").values.none { it == CheckState.MET })
    }

    @Test fun acceleratorMustStartBelowTheTargetBand() {
        assertEquals(CheckState.MET, checks(Exercise.ACCEL_HOLD, accel = 14.9)[R.string.check_accel])
        assertEquals(CheckState.NOT_MET, checks(Exercise.ACCEL_HOLD, accel = 15.0)[R.string.check_accel])
    }
}
