package com.obdpi.core

import com.obdpi.core.config.ConfigLoader
import com.obdpi.core.config.InterlockConfig
import com.obdpi.core.config.StateConfig
import com.obdpi.core.transport.SimulatorTransport
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** Port của tests/test_signals_interlock.py + test_decoder_state.py (xe số tự động). */
class StateInterlockTest {
    private class FakeClock(var t: Double = 0.0) : () -> Double {
        override fun invoke() = t
    }

    private fun goodSnap(valid: Map<String, Boolean> = emptyMap(), over: Map<String, Any?> = emptyMap()): Map<String, Any?> {
        val v = linkedMapOf("gear" to true, "speed_kph" to true, "rpm" to true, "engine_running" to true, "parking_brake" to true)
        v.putAll(valid)
        return linkedMapOf<String, Any?>(
            "gear" to "N", "speed_kph" to 0.0, "rpm" to 800.0, "engine_running" to true, "parking_brake" to true,
            "link" to mapOf("state" to "up"), "valid" to v,
        ).apply { putAll(over) }
    }

    private fun makeStore(il: InterlockConfig = InterlockConfig(recoverS = 0.0), clock: () -> Double = Clock::monotonic):
        Pair<VehicleStateStore, MutableList<Map<String, Any?>>> {
        val store = VehicleStateStore(StateConfig(), SafetyInterlock(il), "test", clock)
        val events = mutableListOf<Map<String, Any?>>()
        store.addListener { events += it }
        return store to events
    }

    private fun VehicleStateStore.feed(vararg values: Pair<String, Any?>, source: String = "can:420") {
        for ((k, v) in values) apply(SignalUpdate(k, v, Clock.epoch(), source))
    }

    // ------------------------------------------------------------------ decoder + state

    @Test
    fun blinkingLampIsHeldOnBetweenFlashes() {
        val cfg = ConfigLoader.load(Repo.file("config/mock.yaml"))
        val dec = CanDecoder(cfg.resolvePath(cfg.decoder.dbc)!!, cfg.decoder.signals)
        fun turnLeft(ts: Double, left: Int) =
            dec.decode(CanFrame(ts, 0x420, byteArrayOf(left.toByte(), 1, 0, 0, 0, 0, 0, 0))).first { it.name == "turn_left" }.value
        assertEquals(true, turnLeft(100.0, 1))
        assertEquals(true, turnLeft(100.4, 0)) // pha tắt của nhấp nháy: vẫn "đang bật"
        assertEquals(true, turnLeft(100.7, 1))
        assertEquals(false, turnLeft(101.6, 0)) // tắt hẳn > hold_true_s (0,8 s)
        assertEquals(listOf(0x0C0, 0x1A0, 0x2B0, 0x3C0, 0x420), dec.wantedIds)
    }

    @Test
    fun decoderMapsGearAndInvertsSign() {
        val cfg = ConfigLoader.load(Repo.file("config/mock.yaml"))
        val dec = CanDecoder(cfg.resolvePath(cfg.decoder.dbc)!!, cfg.decoder.signals)
        val ups = dec.decode(CanFrame(1.0, 0x2B0, byteArrayOf(3, 1, 0, 0, 0, 0, 0, 0))).associate { it.name to it.value }
        assertEquals("D", ups["gear"])
        assertEquals(true, ups["parking_brake"])
        val steer = dec.decode(CanFrame(1.0, 0x0C0, parseHex("7CFC0A0000000003")!!)).associate { it.name to it.value }
        assertEquals(-90.0, steer["steer_deg"])
        assertEquals(10.0, steer["steer_rate_dps"])
        assertTrue(dec.decode(CanFrame(1.0, 0x0C0, byteArrayOf(1, 2))).isEmpty()) // thiếu byte -> loại
        assertEquals(1, dec.decodeErrors)
    }

    @Test
    fun turnSignalIsDerivedFromLeftRightLamps() {
        val (store, events) = makeStore()
        store.feed("turn_left" to false, "turn_right" to false)
        assertEquals("OFF" to true, store.value("turn_signal"))
        store.feed("turn_left" to true)
        assertEquals("LEFT", store.value("turn_signal").first)
        store.feed("turn_right" to true)
        assertEquals("HAZARD", store.value("turn_signal").first)
        store.feed("turn_left" to false)
        assertEquals("RIGHT", store.value("turn_signal").first)
        val changes = events.filter { it["name"] == "turn_signal_changed" }.map { it["from"] to it["to"] }
        assertEquals(listOf("OFF" to "LEFT", "LEFT" to "HAZARD", "HAZARD" to "RIGHT"), changes)
    }

    @Test
    fun eventsForDiscreteSignals() {
        val (store, events) = makeStore()
        store.feed("seatbelt_on" to false, "door_open" to true, "parking_brake" to true, "gear" to "P", "brake_on" to false)
        store.feed("seatbelt_on" to true, "door_open" to false, "parking_brake" to false, "gear" to "N", "brake_on" to true)
        val got = events.map { it["name"] to it["to"] }
        assertEquals(
            listOf("seatbelt_changed" to true, "door_changed" to false, "parking_brake_changed" to false,
                "gear_changed" to "N", "brake_pressed" to null),
            got,
        )
    }

    @Test
    fun staleValuesBecomeInvalidAndPollUsesMaxAge() {
        val clock = FakeClock(10.0)
        val (store, _) = makeStore(clock = clock)
        store.feed("steer_deg" to 5.0)
        store.apply(SignalUpdate("coolant_c", 88.0, 0.0, "pid:05", maxAge = 6.0))
        clock.t = 10.4
        assertTrue(store.value("steer_deg").second)
        clock.t = 10.6
        assertFalse(store.value("steer_deg").second) // CAN quá 0,5 s
        clock.t = 15.0
        assertTrue(store.value("coolant_c").second) // PID every:20 -> max_age 6 s > poll_stale_s 2,5
        clock.t = 16.5
        assertFalse(store.value("coolant_c").second)
    }

    @Test
    fun steerRateIsDerivedWhenCanHasNone() {
        val (store, _) = makeStore()
        store.apply(SignalUpdate("steer_deg", 0.0, 100.0, "can:0C0"))
        store.apply(SignalUpdate("steer_deg", 10.0, 100.1, "can:0C0"))
        assertEquals(100.0, store.value("steer_rate_dps").first as Double, 0.01)
    }

    // ------------------------------------------------------------------ interlock (xe số tự động)

    @Test
    fun interlockFailsFastAndRecoversSlowly() {
        val clock = FakeClock()
        val il = SafetyInterlock(InterlockConfig(recoverS = 1.0), clock)
        assertEquals(InterlockResult(false, listOf("settling"), emptyList()), il.evaluate(goodSnap()))
        clock.t = 0.6
        assertEquals(listOf("settling"), il.evaluate(goodSnap()).reasons)
        clock.t = 1.0
        assertEquals(InterlockResult(true, emptyList(), emptyList()), il.evaluate(goodSnap()))
        clock.t = 1.05
        assertEquals(listOf("gear_not_allowed:D"), il.evaluate(goodSnap(over = mapOf("gear" to "D"))).reasons)
        clock.t = 1.1
        assertEquals(listOf("settling"), il.evaluate(goodSnap()).reasons)
        clock.t = 2.2
        assertTrue(il.evaluate(goodSnap()).ok)
    }

    @Test
    fun onlyNeutralIsAllowedByDefault() {
        val il = SafetyInterlock(InterlockConfig(recoverS = 0.0))
        assertTrue(il.evaluate(goodSnap()).ok)
        for (g in listOf("P", "R", "D", "S", "L", "M")) {
            assertEquals(listOf("gear_not_allowed:$g"), il.evaluate(goodSnap(over = mapOf("gear" to g))).reasons)
        }
        assertEquals(listOf("gear_unknown"), il.evaluate(goodSnap(over = mapOf("gear" to "UNKNOWN"))).reasons)
        assertEquals(listOf("gear_unknown"), il.evaluate(goodSnap(valid = mapOf("gear" to false))).reasons)
        assertTrue(SafetyInterlock(InterlockConfig(recoverS = 0.0, allowedGears = listOf("N", "p"))).evaluate(goodSnap(over = mapOf("gear" to "P"))).ok)
    }

    @Test
    fun parkingBrakeSpeedEngineAndLink() {
        val il = SafetyInterlock(InterlockConfig(recoverS = 0.0, requireParkingBrake = true))
        assertTrue(il.evaluate(goodSnap()).ok)
        assertEquals(listOf("parking_brake_off"), il.evaluate(goodSnap(over = mapOf("parking_brake" to false))).reasons)
        assertEquals(listOf("parking_brake_unknown"), il.evaluate(goodSnap(valid = mapOf("parking_brake" to false))).reasons)
        assertEquals(listOf("vehicle_moving"), il.evaluate(goodSnap(over = mapOf("speed_kph" to 4.0))).reasons)
        assertEquals(listOf("engine_off"), il.evaluate(goodSnap(over = mapOf("engine_running" to false))).reasons)
        assertEquals(listOf("rpm_unknown"), il.evaluate(goodSnap(over = mapOf("engine_running" to null))).reasons)
        assertEquals(listOf("link_down"), il.evaluate(goodSnap(over = mapOf("link" to mapOf("state" to "no_data")))).reasons)
        assertEquals(listOf("rpm_high"), il.evaluate(goodSnap(over = mapOf("rpm" to 3500.0))).warnings)
    }

    @Test
    fun snapshotEmitsInterlockChanged() {
        val (store, events) = makeStore()
        store.snapshot()
        store.setLink(LinkStatus(LinkState.UP))
        store.feed("gear" to "N", "speed_kph" to 0.0, "rpm" to 800.0)
        assertTrue(store.snapshot()["interlock"].let { (it as Map<*, *>)["ok"] == true })
        val changes = events.filter { it["name"] == "interlock_changed" }.map { it["ok"] }
        assertEquals(listOf(false, true), changes)
        assertNull(store.snapshot()["parking_brake"])
    }

    // ------------------------------------------------------------------ kịch bản giả lập (phải giống bản Python)

    @Test
    fun demoScenarioFollowsAutomaticTransmissionProcedure() {
        val d = SimulatorTransport.demoScenario(0.5)
        assertEquals("P", d["gear"])
        assertEquals(true, d["door_open"])
        assertEquals("P", SimulatorTransport.demoScenario(2.0)["gear"])
        assertEquals(true, SimulatorTransport.demoScenario(2.0)["brake_on"]) // phải đạp phanh mới ra khỏi P
        assertEquals("N", SimulatorTransport.demoScenario(2.6)["gear"])
        SimulatorTransport.demoScenario(4.0).let {
            assertEquals("N", it["gear"])
            assertEquals(false, it["brake_on"])
            assertEquals(true, it["seatbelt_on"])
        }
        SimulatorTransport.demoScenario(37.0).let {
            assertEquals("D", it["gear"])
            assertEquals(true, it["brake_on"])
        }
        assertEquals(false, SimulatorTransport.demoScenario(49.5)["parking_brake"])
        assertEquals(true, SimulatorTransport.demoScenario(51.0)["parking_brake"])
        assertTrue(Math.abs(SimulatorTransport.demoScenario(7.5)["steer_deg"] as Double) > 400)
        assertEquals("HAZARD", SimulatorTransport.demoScenario(48.0)["turn_signal"])
        assertTrue("clutch_on" !in SimulatorTransport.demoScenario(10.0))
    }

    // ------------------------------------------------------------------ xác nhận tay (xe không báo N / phanh tay)

    /** Như xe Vios thật: không báo cần số và phanh tay, chỉ báo đang ở D/R hay không. */
    private fun viosSnap(inDrive: Boolean? = false, inDriveValid: Boolean = true, link: String = "up",
        over: Map<String, Any?> = emptyMap(), valid: Map<String, Boolean> = emptyMap()): Map<String, Any?> =
        goodSnap(mapOf("gear" to false, "parking_brake" to false) + valid,
            mapOf<String, Any?>("gear" to null, "parking_brake" to null) + over) +
            mapOf("link" to mapOf("state" to link), "extra" to mapOf("in_drive" to inDrive),
                "extra_valid" to mapOf("in_drive" to inDriveValid))

    private val vios = "toyota_vios_obd"

    private fun viosLock(vehicle: String = vios, listed: List<String> = listOf(vios), clock: () -> Double = { 0.0 }) = SafetyInterlock(
        InterlockConfig(recoverS = 0.0, requireParkingBrake = true, manualConfirmVehicles = listed), clock, vehicle)

    private fun confirmedLock(clock: () -> Double = { 0.0 }) = viosLock(clock = clock).also {
        it.evaluate(viosSnap())
        it.confirm("gear", true)
        it.confirm("parking_brake", true)
        assertTrue(it.evaluate(viosSnap()).ok)
    }

    private fun assertRefused(block: () -> Unit) {
        val refused = try {
            block()
            false
        } catch (_: IllegalArgumentException) {
            true
        }
        assertTrue(refused)
    }

    @Test
    fun manualConfirmationNeedsBothItems() {
        val il = viosLock()
        assertEquals(listOf("gear_unknown", "parking_brake_unknown"), il.evaluate(viosSnap()).reasons)
        assertEquals(mapOf("can_confirm" to listOf("gear", "parking_brake"), "confirmed" to emptyList<String>(), "expires_in_s" to null), il.manual())
        il.confirm("gear", true)
        assertEquals(listOf("parking_brake_unknown"), il.evaluate(viosSnap()).reasons)
        assertEquals(mapOf("can_confirm" to listOf("gear", "parking_brake"), "confirmed" to listOf("gear", "parking_brake"),
            "expires_in_s" to 600L), il.confirm("parking_brake", true))
        assertTrue(il.evaluate(viosSnap()).ok)
        il.confirm("gear", false) // rút lại -> khóa ngay
        assertEquals(listOf("gear_unknown"), il.evaluate(viosSnap()).reasons)
    }

    @Test
    fun manualConfirmationIsCancelledWhenTheCarChanges() {
        val changes = listOf(
            viosSnap(inDrive = true), viosSnap(inDrive = null), viosSnap(inDriveValid = false), viosSnap(link = "down"),
            viosSnap(over = mapOf("speed_kph" to 2.0)), viosSnap(over = mapOf("speed_kph" to null)),
            viosSnap(valid = mapOf("speed_kph" to false)),
            viosSnap(over = mapOf("engine_running" to false)), viosSnap(over = mapOf("engine_running" to null)),
        )
        for (changed in changes) {
            val il = confirmedLock()
            assertFalse(il.evaluate(changed).ok)
            assertEquals(mapOf("can_confirm" to emptyList<String>(), "confirmed" to emptyList<String>(), "expires_in_s" to null), il.manual())
            assertRefused { il.confirm("gear", true) }
            assertRefused { il.confirm("parking_brake", true) }
            // Tốt lại vẫn phải xác nhận lại.
            assertEquals(listOf("gear_unknown", "parking_brake_unknown"), il.evaluate(viosSnap()).reasons)
        }
    }

    @Test
    fun manualConfirmationNeverReliesOnDisabledChecks() {
        val il = SafetyInterlock(InterlockConfig(recoverS = 0.0, requireSpeed = false, requireEngineRunning = false,
            requireLink = false, manualConfirmVehicles = listOf(vios)), { 0.0 }, vios)
        il.evaluate(viosSnap(over = mapOf("speed_kph" to null)))
        assertRefused { il.confirm("gear", true) }
    }

    @Test
    fun manualConfirmationExpires() {
        var now = 0.0
        val il = confirmedLock { now }
        now = 599.5
        assertTrue(il.evaluate(viosSnap()).ok)
        assertEquals(1L, il.manual()["expires_in_s"])
        now = 600.0
        assertEquals(listOf("gear_unknown", "parking_brake_unknown"), il.evaluate(viosSnap()).reasons)
    }

    @Test
    fun manualConfirmationOnlyForListedVehicles() {
        for (il in listOf(viosLock(vehicle = ""), viosLock(vehicle = "toyota_vios"), viosLock(listed = emptyList()))) {
            il.evaluate(viosSnap())
            assertEquals(emptyList<String>(), il.manual()["can_confirm"])
            assertRefused { il.confirm("gear", true) }
        }
    }

    @Test
    fun manualConfirmationNeverOverridesWhatTheCarReports() {
        val il = confirmedLock()
        val reported = viosSnap(over = mapOf("gear" to "P", "parking_brake" to false), valid = mapOf("gear" to true, "parking_brake" to true))
        assertEquals(listOf("gear_not_allowed:P", "parking_brake_off"), il.evaluate(reported).reasons)
        assertRefused { il.confirm("gear", true) }
        assertEquals(listOf("gear_not_allowed:D/R", "parking_brake_unknown"), viosLock().evaluate(viosSnap(inDrive = true)).reasons)
    }

    @Test
    fun manualConfirmationRejectsBadInput() {
        val il = viosLock()
        assertRefused { il.confirm("gear", true) } // chưa có dữ liệu nào từ xe
        il.evaluate(viosSnap())
        assertRefused { il.confirm("speed", true) }
        assertRefused { il.confirm(null, true) }
        assertRefused { il.confirm("gear", null) }
        assertEquals(emptyList<String>(), il.manual()["confirmed"])
    }
}
