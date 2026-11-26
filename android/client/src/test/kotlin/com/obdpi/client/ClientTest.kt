package com.obdpi.client

import com.obdpi.client.sample.BrakeReaction
import com.obdpi.client.sample.Outcome
import com.obdpi.client.sample.SteerAndHold
import com.obdpi.client.sample.TurnSignalOn
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

class ClientTest {
    /** Bản tin `state` đúng hợp đồng v1 (rút gọn). */
    private fun snap(
        steer: Double? = 0.0,
        brake: Boolean? = false,
        turn: String? = "OFF",
        ok: Boolean = true,
        reasons: List<String> = emptyList(),
        validSteer: Boolean = true,
    ): VehicleSnapshot {
        val text = """
            {"v":1,"type":"state","seq":7,"ts":1.5,"steer_deg":${steer ?: "null"},"brake_on":${brake ?: "null"},
             "turn_signal":${turn?.let { "\"$it\"" } ?: "null"},"gear":"N","rpm":800.0,"speed_kph":0.0,"engine_running":true,
             "valid":{"steer_deg":$validSteer,"brake_on":true,"turn_signal":true,"gear":true},
             "extra":{"coolant_c":88.0},"extra_valid":{"coolant_c":true},
             "link":{"type":"elm","state":"up","detail":"x"},
             "interlock":{"ok":$ok,"reasons":${reasons.joinToString(",", "[", "]") { "\"$it\"" }},"warnings":[]},
             "future_key":123}
        """.trimIndent()
        return VehicleSnapshot(Json.parseToJsonElement(text) as JsonObject, 0)
    }

    @Test
    fun snapshotParsesContractAndIgnoresUnknownKeys() {
        val s = snap(steer = -35.5, brake = true, turn = "LEFT")
        assertEquals(7, s.seq)
        assertEquals(-35.5, s.steerDeg)
        assertEquals(true, s.brakeOn)
        assertEquals("LEFT", s.turnSignal)
        assertEquals("N", s.gear)
        assertTrue(s.isValid("steer_deg") && s.isValid("coolant_c") && !s.isValid("door_open"))
        assertEquals(88.0, s.extraDouble("coolant_c"))
        assertTrue(s.link.isUp && s.interlockOk)
        assertNull(s.parkingBrake)
        val blocked = snap(ok = false, reasons = listOf("gear_not_allowed:D"))
        assertFalse(blocked.interlockOk)
        assertEquals(listOf("gear_not_allowed:D"), blocked.interlock.reasons)
    }

    @Test
    fun steerChallengePausesOnInterlockAndPassesAfterHold() {
        val c = SteerAndHold(90.0, holdS = 1.0, timeLimitS = 5.0)
        assertEquals(Outcome.RUNNING, c.update(snap(steer = 10.0), 0.5))
        assertEquals(Outcome.PAUSED, c.update(snap(steer = 90.0, ok = false, reasons = listOf("gear_not_allowed:D")), 3.0))
        assertEquals("gear_not_allowed:D", c.pauseReason)
        assertEquals(0.5, c.elapsedS) // tạm dừng không tính giờ
        assertEquals(Outcome.PAUSED, c.update(null, 1.0)) // mất dữ liệu
        assertEquals(Outcome.PAUSED, c.update(snap(steer = 90.0, validSteer = false), 1.0)) // dữ liệu cũ
        assertEquals(Outcome.RUNNING, c.update(snap(steer = 85.0), 0.6))
        assertEquals(Outcome.PASSED, c.update(snap(steer = 95.0), 0.6))
        assertEquals(Outcome.PASSED, c.update(snap(steer = 0.0), 0.1)) // đã xong thì giữ kết quả
    }

    @Test
    fun brakeReactionFailsWhenTooSlowAndTurnSignalNeedsHold() {
        val slow = BrakeReaction(reactionLimitS = 1.0)
        assertEquals(Outcome.RUNNING, slow.update(snap(), 0.6))
        assertEquals(Outcome.FAILED, slow.update(snap(), 0.6))
        assertEquals(Outcome.PASSED, BrakeReaction().update(snap(brake = true), 0.1))

        val turn = TurnSignalOn("LEFT", holdS = 1.0)
        assertEquals(Outcome.RUNNING, turn.update(snap(turn = "LEFT"), 0.6))
        assertEquals(Outcome.RUNNING, turn.update(snap(turn = "OFF"), 0.1)) // tắt giữa chừng -> đếm lại
        assertEquals(Outcome.RUNNING, turn.update(snap(turn = "LEFT"), 0.6))
        assertEquals(Outcome.PASSED, turn.update(snap(turn = "LEFT"), 0.6))
    }

    @Test
    fun requestWithoutConnectionFailsFast() {
        val c = VehicleClient("ws://127.0.0.1:1") // không start -> chưa kết nối
        val r = c.requestBlocking("ping", timeoutMs = 200)
        assertFalse(r.ok)
        assertEquals("not_connected", r.error)
        assertNull(c.latest())
        c.close()
    }
}
