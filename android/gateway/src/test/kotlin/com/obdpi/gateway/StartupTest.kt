package com.obdpi.gateway

import com.obdpi.gateway.Startup.Action
import com.obdpi.gateway.Startup.Bluetooth
import com.obdpi.gateway.Startup.Device
import com.obdpi.gateway.Startup.Input
import com.obdpi.gateway.Startup.StepState
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** Màn hình khởi động của APK tất cả trong một: quyền -> Bluetooth -> Vgate -> kết nối -> xe -> vào luyện tập. */
class StartupTest {
    private val vgate = Device("Android-Vlink", "AA:BB:CC:DD:EE:FF")

    /** Xe thật, mọi điều kiện đã đủ, gateway đang chạy đúng hồ sơ và WebSocket đã nối. */
    private fun running(link: String?, detail: String? = null) = Input(
        adapter = vgate, bondedCount = 1, serviceRunning = true, serviceProfile = Startup.REAL_PROFILE,
        wsConnected = true, linkState = link, linkDetail = detail,
    )

    private fun states(i: Input) = Startup.evaluate(i).steps.map { it.state }

    @Test
    fun readyOnlyWhenTheCarAnswers() {
        val v = Startup.evaluate(running("up").copy(vehicle = "BMW (D-CAN, đời ~2008+)", vin = "WBA8E11050K123456"))
        assertTrue(v.ready)
        assertFalse(v.failed)
        assertEquals("Kết nối xe OK", v.headline)
        assertEquals("Xe: BMW (D-CAN, đời ~2008+) · VIN WBA8E11050K123456", v.steps.last().let { "${it.title}: ${it.detail}" })
        assertEquals(listOf("Quyền", "Bluetooth", "Vgate", "Kết nối Vgate", "Xe"), v.steps.map { it.title })

        assertEquals(StepState.BUSY, states(running("connecting"))[3])
        assertEquals(StepState.BUSY, states(running("down", ""))[3]) // vừa khởi động, chưa có lý do: đang kết nối
        assertFalse(Startup.evaluate(running("connecting")).ready)
    }

    @Test
    fun stepsStopAtTheFirstProblemAndSayWhatToDo() {
        val noPerm = Startup.evaluate(Input(missingBluetoothPermission = true, bluetooth = Bluetooth.OFF))
        assertEquals(Action.GRANT, noPerm.action)
        assertEquals("Cần cấp quyền", noPerm.headline)
        assertEquals(listOf(StepState.FAIL, StepState.PENDING, StepState.PENDING, StepState.PENDING, StepState.PENDING), noPerm.steps.map { it.state })
        assertEquals(Action.APP_SETTINGS, Startup.evaluate(Input(missingBluetoothPermission = true, permissionDenied = true)).action)

        val btOff = Startup.evaluate(Input(bluetooth = Bluetooth.OFF))
        assertEquals(Action.ENABLE_BLUETOOTH, btOff.action)
        assertEquals(StepState.FAIL, btOff.steps[1].state)

        val unpaired = Startup.evaluate(Input(bondedCount = 0))
        assertEquals(Action.PAIR_ADAPTER, unpaired.action)
        assertEquals("Cần ghép đôi Vgate", unpaired.headline)
        assertTrue("PIN 1234" in unpaired.hint!!)
        assertEquals(Action.PICK_ADAPTER, Startup.evaluate(Input(bondedCount = 3)).action)
        assertEquals(StepState.FAIL, Startup.evaluate(Input(bluetooth = Bluetooth.NONE)).steps[1].state)
    }

    @Test
    fun connectionFailuresExplainTheCause() {
        val notFound = Startup.evaluate(
            running("down", "Không kết nối được Vgate AA:BB (SPP secure, SPP insecure, kênh 1): read failed, socket might closed"),
        )
        assertTrue(notFound.failed)
        assertEquals("Chưa kết nối được xe", notFound.headline)
        assertEquals(StepState.FAIL, notFound.steps[3].state)
        assertTrue("Car Scanner" in notFound.hint!! && "tự thử lại" in notFound.hint!!)

        val ignitionOff = Startup.evaluate(running("no_data", "ECU không trả lời (xe tắt máy?)"))
        assertEquals(listOf(StepState.OK, StepState.OK, StepState.OK, StepState.OK, StepState.FAIL), ignitionOff.steps.map { it.state })
        assertTrue("khoá điện" in ignitionOff.hint!!)
        assertTrue("khoá điện" in Startup.hintFor("ELM: UNABLE TO CONNECT")!!)

        val config = Startup.evaluate(running(null).copy(serviceRunning = false, serviceError = "Lỗi config: thiếu decoder.dbc"))
        assertEquals(StepState.FAIL, config.steps[3].state)
        assertTrue("Chẩn đoán" in config.hint!!)
        assertNull(Startup.hintFor(""))
    }

    @Test
    fun waitsForTheRightProfileAndWarnsWhenSlow() {
        // gateway còn chạy hồ sơ cũ (giả lập) trong lúc chuyển sang xe thật -> chưa sẵn sàng dù link "up"
        val switching = Startup.evaluate(running("up").copy(serviceProfile = Startup.SIM_PROFILE))
        assertFalse(switching.ready)
        assertEquals(StepState.BUSY, switching.steps[3].state)
        assertNull(Startup.evaluate(running("connecting").copy(elapsedMs = 5_000)).hint)
        val slow = Startup.evaluate(running("connecting").copy(elapsedMs = Startup.SLOW_MS))
        assertEquals("Vẫn đang kết nối…", slow.headline)
        assertTrue("khoá điện ON" in slow.hint!!)
    }

    @Test
    fun simulatorNeedsNoBluetooth() {
        val sim = Input(
            simulator = true, missingBluetoothPermission = true, bluetooth = Bluetooth.OFF, serviceRunning = true,
            serviceProfile = Startup.SIM_PROFILE, wantedProfile = Startup.SIM_PROFILE, wsConnected = true, linkState = "up",
        )
        val v = Startup.evaluate(sim)
        assertTrue(v.ready)
        assertEquals("Sẵn sàng (giả lập)", v.headline)
        assertEquals(listOf(StepState.OK, StepState.SKIP, StepState.SKIP, StepState.OK, StepState.OK), v.steps.map { it.state })
    }

    @Test
    fun picksTheOnlyPairedAdapter() {
        val phone = Device("Galaxy Buds", "11:22:33:44:55:66")
        val other = Device("OBDII", "99:88:77:66:55:44")
        assertEquals(vgate, Startup.pickAdapter(listOf(phone, vgate), null)) // một adapter duy nhất -> tự chọn
        assertEquals(other, Startup.pickAdapter(listOf(vgate, other), other.mac.lowercase())) // MAC đã lưu thắng
        assertNull(Startup.pickAdapter(listOf(vgate, other), null)) // hai adapter -> người dùng chọn
        assertNull(Startup.pickAdapter(listOf(phone), null)) // không có gì giống adapter OBD
        assertNull(Startup.pickAdapter(emptyList(), vgate.mac)) // đã bỏ ghép đôi -> không dùng MAC cũ
    }
}
