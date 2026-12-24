package com.obdpi.trainer

import com.obdpi.client.ConnectionState.CONNECTED
import com.obdpi.client.ConnectionState.DISCONNECTED
import com.obdpi.client.Hello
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

    /** The Vios: no gear and no parking brake in the data, so the gateway may offer them for confirmation. */
    private fun vios(
        exercise: Exercise = Exercise.BRAKE_HOLD, reasons: String = "", canConfirm: String = "", confirmed: String = "",
        profile: String = "toyota_vios_obd",
    ): Pair<PreparationStatus, Map<Int, PreparationCheck>> {
        val sample = VehicleSnapshot(Json.parseToJsonElement("""
            {"v":1, "link":{"type":"elm","state":"up"}, "brake_on":false, "gear":null, "parking_brake":null,
             "valid":{"brake_on":true},
             "interlock":{"ok":${reasons.isEmpty()},"reasons":[$reasons],"warnings":[],
              "manual":{"can_confirm":[$canConfirm],"confirmed":[$confirmed],"expires_in_s":600}}}
        """).jsonObject, 0L)
        val hello = Hello(Json.parseToJsonElement("""{"v":1,"vehicle":{"profile":{"id":"$profile"}}}""").jsonObject)
        val status = preparationStatus(exercise, CONNECTED, hello, sample)
        return status to preparationChecks(exercise, status, sample).associateBy { it.label }
    }

    @Test fun instructorConfirmsWhatTheCarDoesNotReport() {
        val both = """"gear","parking_brake""""
        val (before, asked) = vios(reasons = """"gear_unknown","parking_brake_unknown"""", canConfirm = both)
        assertEquals(R.string.prep_confirm, before.blocker)
        for ((label, item) in listOf(R.string.check_gear to "gear", R.string.check_park to "parking_brake")) {
            assertEquals(CheckState.TO_CONFIRM, asked[label]!!.state)
            assertEquals(item, asked[label]!!.manual)
        }
        assertEquals(null, asked[R.string.check_engine]!!.manual)

        val (half, first) = vios(reasons = """"parking_brake_unknown"""", canConfirm = both, confirmed = """"gear"""")
        assertEquals(R.string.prep_confirm, half.blocker)
        assertEquals(CheckState.CONFIRMED, first[R.string.check_gear]!!.state)
        assertEquals(CheckState.TO_CONFIRM, first[R.string.check_park]!!.state)

        val (ready, done) = vios(canConfirm = both, confirmed = both)
        assertEquals(null, ready.blocker)
        assertEquals(CheckState.CONFIRMED, done[R.string.check_gear]!!.state)
        assertEquals(CheckState.CONFIRMED, done[R.string.check_park]!!.state)
    }

    @Test fun nothingToTapUntilTheGatewayAllowsIt() {
        // The engine comes first, although the gateway lists the gear before it.
        val (status, shown) = vios(reasons = """"gear_unknown","engine_off","parking_brake_unknown"""")
        assertEquals(R.string.prep_engine_off, status.blocker)
        assertTrue(shown.values.all { it.manual == null })
        assertEquals(CheckState.UNKNOWN, shown[R.string.check_gear]!!.state)
        assertEquals(R.string.prep_gear_neutral, vios(reasons = """"gear_not_allowed:D/R","parking_brake_unknown"""").first.blocker)
    }

    @Test fun noConfirmationForAnExerciseThisCarCannotRun() {
        val reasons = """"gear_unknown","parking_brake_unknown""""
        for ((status, shown) in listOf(
            vios(Exercise.ACCEL_HOLD, reasons, """"gear","parking_brake""""),
            vios(reasons = reasons, canConfirm = """"gear","parking_brake"""", profile = "another_car"),
        )) {
            assertEquals(R.string.prep_profile_unconfirmed, status.blocker)
            assertTrue(shown.values.all { it.manual == null })
        }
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
