package com.obdpi.core

import com.obdpi.core.config.ConfigError
import com.obdpi.core.config.ConfigLoader
import com.obdpi.core.config.ElmConfig
import com.obdpi.core.config.LinkConfig
import com.obdpi.core.config.PollRequestConfig
import com.obdpi.core.elm.Elm327
import com.obdpi.core.elm.ElmProtocol
import com.obdpi.core.elm.ForbiddenService
import com.obdpi.core.elm.LinkFactory
import com.obdpi.core.transport.ElmTransport
import java.util.Collections
import kotlin.math.abs
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** Port của tests/test_toyota_poll.py: service 0x21, ECU thân xe 750/758, gộp request, PID dự phòng. */
class ToyotaPollTest {
    // Dữ liệu GIẢ (không phải bản đồ thật của Vios): 7E1 "21 81" byte 0 = cần số, byte 1 bit 0 = công tắc phanh;
    // thân xe 40 "21 A7" (nhiều frame) byte 0 bit 2 = cửa lái mở, byte 5 bit 7 = dây an toàn đã cài.
    private val gearCode = mapOf("P" to 1, "R" to 2, "N" to 3, "D" to 4)

    private fun toyotaFake(
        state: Map<String, Any> = mapOf("gear" to "N", "brake" to true, "door" to false, "belt" to true),
    ) = ToyotaFakeElm(
        std = mapOf(
            "7E1" to mapOf(
                "2181" to { s: Map<String, Any> ->
                    byteArrayOf(gearCode[s["gear"]]!!.toByte(), (if (s["brake"] == true) 1 else 0).toByte(), 0x55)
                },
            ),
        ),
        body = mapOf(
            0x40 to mapOf(
                "21A7" to { s: Map<String, Any> ->
                    byteArrayOf((if (s["door"] == true) 4 else 0).toByte(), 1, 2, 3, 4, (if (s["belt"] == true) 0x80 else 0).toByte(), 6, 7)
                },
            ),
        ),
        state = state,
    )

    private fun makeElm(fake: FakeElm): Elm327 {
        fake.open()
        val elm = Elm327(fake)
        elm.initialize()
        elm.ensureProtocol()
        return elm
    }

    /** Lệnh fast_response có thêm số "response count" ở cuối (015A1) -> so theo tiền tố. */
    private fun asked(fake: FakeElm, req: String) = fake.sent.any { it.replace(" ", "").startsWith(req) }

    private fun runTransport(t: ElmTransport, seconds: Double): List<GatewayEvent> {
        val events = Collections.synchronizedList(mutableListOf<GatewayEvent>())
        t.start { events += it }
        Thread.sleep((seconds * 1000).toLong())
        t.stop()
        return events.toList()
    }

    private val toyotaPoll = listOf(
        PollRequestConfig(pid = "0C"),
        PollRequestConfig(name = "gear", header = "7E1", rx = "7E9", request = "2181", byte = 0, map = mapOf(1 to "P", 2 to "R", 3 to "N", 4 to "D")),
        PollRequestConfig(name = "brake_on", header = "7E1", rx = "7E9", request = "2181", byte = 1, bit = 0),
        PollRequestConfig(name = "door_open", header = "750", rx = "758", extAddr = "40", extRx = "40", request = "21A7", byte = 0, bit = 2),
        PollRequestConfig(name = "seatbelt_on", header = "750", rx = "758", extAddr = "40", extRx = "40", request = "21A7", byte = 5, bit = 7),
    )

    private fun pollCfg(poll: List<PollRequestConfig>, readInfo: Boolean = false) =
        ElmConfig(mode = "poll", link = LinkConfig(type = "tcp"), readVehicleInfo = readInfo, poll = poll)

    // ------------------------------------------------------------------ an toàn: chỉ đọc

    @Test
    fun service21IsReadOnlyAndWritesStayBlocked() {
        assertTrue(0x21 in ElmProtocol.READ_ONLY_SERVICES)
        for (sid in listOf(0x04, 0x10, 0x11, 0x14, 0x27, 0x28, 0x2E, 0x2F, 0x31, 0x34, 0x3B, 0x3D, 0x3E, 0x85)) {
            assertFalse(sid in ElmProtocol.READ_ONLY_SERVICES, "0x%02X".format(sid))
        }
        val elm = makeElm(toyotaFake())
        for (req in listOf("04", "1003", "1101", "14FFFFFF", "2701", "2E0101", "3B0101", "3101FF00", "3E00")) {
            assertFailsWith<ForbiddenService> { elm.query(req, header = "7E1") }
        }
        elm.setReceiveAddress("7E9")
        assertContentEquals(parseHex("6181030155"), elm.query("2181", header = "7E1")[0x7E9])
    }

    @Test
    fun configRejectsWriteRequestEvenWithToyotaAddressing() {
        assertFailsWith<ConfigError> {
            ElmTransport(pollCfg(listOf(PollRequestConfig(name = "x", header = "750", rx = "758", extAddr = "40", extRx = "40", request = "3B0101"))))
        }
    }

    // ------------------------------------------------------------------ extended addressing kiểu Toyota

    @Test
    fun parseStripsToyotaEcuAddressByte() {
        val out = ElmProtocol.parseResponseLines(listOf("7584004" + "61A70102"), 3, extAddr = true, extRx = 0x40)
        assertContentEquals(parseHex("61A70102"), out[0x758])
        assertContentEquals(parseHex("62D10701"), ElmProtocol.parseResponseLines(listOf("618F10462D10701"), 3, extAddr = true)[0x618])
    }

    @Test
    fun bodyEcuMultiFrameNeedsFlowControlAndExtAddress() {
        val fake = toyotaFake()
        val elm = makeElm(fake)
        elm.setReceiveAddress("758")
        val resp = elm.query("21A7", header = "750", extAddr = 0x40, extRx = 0x40)
        assertContentEquals(parseHex("61A70001020304800607"), resp[0x758])
        assertTrue(fake.sent.any { it.startsWith("ATFCSH750") } && "ATCEA40" in fake.sent)
        elm.setReceiveAddress(null)
        val std = elm.query("010C")[0x7E8]!!
        assertEquals(0x41, std[0].toInt() and 0xFF)
        assertNull(fake.cea)
    }

    @Test
    fun configExtRxNeedsExtAddr() {
        val bad = "transport:\n  elm:\n    poll:\n      - { name: x, header: '750', rx: '758', ext_rx: '40', request: '21A7' }\n"
        val e = assertFailsWith<ConfigError> { ConfigLoader.parse(bad, ".") }
        assertTrue("ext_rx" in (e.message ?: ""))
        val ok = "transport:\n  elm:\n    poll:\n      - { name: x, header: '750', rx: '758', ext_addr: '40', ext_rx: '40', request: '21A7' }\n"
        assertEquals("40", ConfigLoader.parse(ok, ".").transport.elm.poll[0].extRx)
    }

    // ------------------------------------------------------------------ transport: gộp request + giải mã

    @Test
    fun transportReadsToyotaSignalsAndAsksEachRequestOncePerRound() {
        val fake = toyotaFake()
        val events = runTransport(ElmTransport(pollCfg(toyotaPoll), linkFactory = LinkFactory { fake }), 0.6)
        val got = events.filterIsInstance<SignalUpdate>().associate { it.name to it.value }
        assertEquals("N", got["gear"])
        assertEquals(true, got["brake_on"])
        assertEquals(false, got["door_open"])
        assertEquals(true, got["seatbelt_on"])
        val asked = synchronized(fake.requests) { fake.requests.map { it.third } }
        val rounds = asked.count { it == "010C" }
        assertTrue(rounds >= 2, "rounds=$rounds")
        assertTrue(abs(asked.count { it == "2181" } - rounds) <= 1, "2181 hỏi ${asked.count { it == "2181" }} lần / $rounds vòng")
        assertTrue(abs(asked.count { it == "21A7" } - rounds) <= 1, "21A7 hỏi ${asked.count { it == "21A7" }} lần / $rounds vòng")
    }

    @Test
    fun transportFollowsStateChanges() {
        val fake = toyotaFake()
        val t = ElmTransport(pollCfg(toyotaPoll), linkFactory = LinkFactory { fake })
        val events = Collections.synchronizedList(mutableListOf<GatewayEvent>())
        t.start { events += it }
        Thread.sleep(300)
        fake.state = mapOf("gear" to "D", "brake" to false, "door" to true, "belt" to false)
        Thread.sleep(300)
        t.stop()
        val last = LinkedHashMap<String, Any?>()
        for (e in events.toList()) if (e is SignalUpdate) last[e.name] = e.value
        assertEquals<Map<String, Any?>>(mapOf("rpm" to 1726.0, "gear" to "D", "brake_on" to false, "door_open" to true, "seatbelt_on" to false), last)
    }

    @Test
    fun failedSharedRequestCountsOnceAndOtherRequestsStillRun() {
        val fake = toyotaFake()
        fake.std["7E1"]!!.remove("2181") // ECU trả 7F 21 31 cho 2181
        val events = runTransport(ElmTransport(pollCfg(toyotaPoll), linkFactory = LinkFactory { fake }), 0.4)
        val names = events.filterIsInstance<SignalUpdate>().map { it.name }.toSet()
        assertTrue("door_open" in names && "gear" !in names && "brake_on" !in names, names.toString())
        val asked = synchronized(fake.requests) { fake.requests.map { it.third } }
        assertTrue(asked.count { it == "2181" } <= asked.count { it == "010C" } + 1)
    }

    // ------------------------------------------------------------------ PID dự phòng (ga)

    private val accelFallback = listOf(
        PollRequestConfig(pid = "0C"),
        PollRequestConfig(pid = "5A", signal = "accel_pct"),
        PollRequestConfig(pid = "49", signal = "accel_pct", calib = listOf(15.0, 80.0)),
    )

    @Test
    fun accelUses5aWhenSupportedAndSkipsFallback() {
        val fake = FakeElm(
            responses = mapOf(
                "0140" to listOf(FakeElm.bitmap(0x40, listOf(0x42, 0x49, 0x5A))), // xe có cả 5A và 49
                "0149" to listOf(FakeElm.single("7E8", 0x41, 0x49, 0x80)),
            ),
        )
        val t = ElmTransport(pollCfg(accelFallback, readInfo = true), linkFactory = LinkFactory { fake })
        val vals = runTransport(t, 0.5).filterIsInstance<SignalUpdate>().filter { it.name == "accel_pct" }.map { it.value }
        assertTrue(vals.isNotEmpty() && vals.all { it == 25.1 }, vals.toString())
        assertFalse(asked(fake, "0149"))
        assertEquals(listOf(false, false, true), t.requests.map { it.shadowed })
    }

    @Test
    fun accelFallsBackTo49WhenCarHasNo5a() {
        val fake = FakeElm(
            responses = mapOf(
                "0140" to listOf(FakeElm.bitmap(0x40, listOf(0x42, 0x49))), // kiểu Toyota: có 49, không có 5A
                "0149" to listOf(FakeElm.single("7E8", 0x41, 0x49, 0x60)), // 0x60 = 37.6 % thô
            ),
        )
        val t = ElmTransport(pollCfg(accelFallback, readInfo = true), linkFactory = LinkFactory { fake })
        val vals = runTransport(t, 0.5).filterIsInstance<SignalUpdate>().filter { it.name == "accel_pct" }.map { it.value as Double }
        assertTrue(vals.isNotEmpty())
        assertEquals((37.647 - 15.0) / 65.0 * 100, vals.last(), 0.1)
        assertFalse(asked(fake, "015A"))
        assertEquals(listOf(false to false, true to false, false to false), t.requests.map { it.unsupported to it.shadowed })
    }

    @Test
    fun accelRunsOnlyFirstEntryWhenBitmapUnknown() {
        val fake = FakeElm(responses = mapOf("0149" to listOf(FakeElm.single("7E8", 0x41, 0x49, 0x60))))
        runTransport(ElmTransport(pollCfg(accelFallback), linkFactory = LinkFactory { fake }), 0.4)
        assertTrue(asked(fake, "015A"))
        assertFalse(asked(fake, "0149"))
    }
}
