package com.obdpi.core

import com.obdpi.core.config.ConfigError
import com.obdpi.core.config.ElmConfig
import com.obdpi.core.config.LinkConfig
import com.obdpi.core.config.PollRequestConfig
import com.obdpi.core.elm.Elm327
import com.obdpi.core.elm.ElmProtocol
import com.obdpi.core.elm.ForbiddenService
import com.obdpi.core.elm.LineReader
import com.obdpi.core.elm.LinkFactory
import com.obdpi.core.elm.NegativeResponse
import com.obdpi.core.transport.ElmTransport
import com.obdpi.core.transport.PollRequest
import java.util.Collections
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** Port của tests/test_elm.py — cùng ca kiểm thử cho driver ELM327 bản Kotlin. */
class ElmTest {
    private fun makeElm(st: Boolean = false): Pair<Elm327, FakeElm> {
        val fake = FakeElm(st = st)
        fake.open()
        val elm = Elm327(fake)
        elm.initialize()
        elm.ensureProtocol()
        return elm to fake
    }

    private fun hexBytes(s: String) = parseHex(s)!!

    // ------------------------------------------------------------------ parsing

    @Test
    fun lineReaderHandlesPartialAndPrompt() {
        val r = LineReader()
        assertEquals(emptyList<String>() to false, r.feed("7E804410C".toByteArray()))
        assertEquals(listOf("7E804410C1AF8") to false, r.feed("1AF8\r".toByteArray()))
        assertEquals(emptyList<String>() to true, r.feed("\r>".toByteArray()))
        assertEquals(listOf("OK") to true, r.feed("OK\r\r>STOP".toByteArray()))
        assertEquals(listOf("STOP") to false, r.feed("\r".toByteArray()))
    }

    @Test
    fun parseMonitorLine() {
        val f = ElmProtocol.parseMonitorLine("0C07CFC0A0000000003", 1.0)!!
        assertEquals(0x0C0, f.arbId)
        assertContentEquals(hexBytes("7CFC0A0000000003"), f.data)
        assertFalse(f.extended)
        val e = ElmProtocol.parseMonitorLine("18DAF110 03 41 0D 00", 1.0)!!
        assertTrue(e.extended)
        assertEquals(0x18DAF110, e.arbId)
        assertContentEquals(hexBytes("03410D00"), e.data)
        assertEquals(0, ElmProtocol.parseMonitorLine("1A0", 1.0)!!.data.size)
        for (bad in listOf("BUFFER FULL", "<RX ERROR", "", "0C0112233445566778899")) {
            assertNull(ElmProtocol.parseMonitorLine(bad, 1.0), bad)
        }
    }

    @Test
    fun parseMonitorLineWithSpacesAndCorruption() {
        val f = ElmProtocol.parseMonitorLine("0AA 1A 6F 1A 6F 1A 6F 1A 6F", 1.0)!!
        assertEquals(0x0AA, f.arbId)
        assertContentEquals(hexBytes("1A6F1A6F1A6F1A6F"), f.data)
        val e = ElmProtocol.parseMonitorLine("18 DA F1 10 03 41 0D 00", 1.0)!!
        assertTrue(e.extended && e.arbId == 0x18DAF110)
        // dòng hỏng thật bắt được từ ELM327-emulator — không được thành frame giả
        for (bad in listOf("02266 10 342F 283 23", "1394 0020 00", "260 0262 01 00", "247 06 00200283 00 3127 00",
            "0B4 002344 000AA 1A 6F 1A 6212127 00", "0250344 00 260 08 FF F1STOPPED", "C4", "TMA")) {
            assertNull(ElmProtocol.parseMonitorLine(bad, 1.0), bad)
        }
    }

    @Test
    fun knownIdWidthRejectsDroppedCharacter() {
        // dòng 11-bit rơi 1 ký tự qua Bluetooth: độ dài lẻ -> chẵn; biết protocol 11-bit thì phải loại
        val dropped = "0C07CFC0A000000003"
        assertNotNull(ElmProtocol.parseMonitorLine(dropped, 1.0)) // không biết id_len: bị hiểu nhầm thành 29-bit
        assertNull(ElmProtocol.parseMonitorLine(dropped, 1.0, idLen = 3))
        assertNull(ElmProtocol.parseMonitorLine("18DAF110 03 41", 1.0, idLen = 3))
    }

    @Test
    fun parseResponseIsotpMultiframe() {
        val lines = FakeElm.vinFrames(FakeElm.TEST_VIN)
        assertTrue(lines[0].startsWith("7E81014"))
        val resp = ElmProtocol.parseResponseLines(lines)
        assertContentEquals(byteArrayOf(0x49, 0x02, 0x01) + FakeElm.TEST_VIN.toByteArray(), resp[0x7E8])
    }

    @Test
    fun parseResponseMultipleEcus() {
        val resp = ElmProtocol.parseResponseLines(listOf("7E804410C1AF8", "7E904410C1AF0", "SEARCHING..."))
        assertEquals(setOf(0x7E8, 0x7E9), resp.keys)
    }

    @Test
    fun computeMaskFilter() {
        assertEquals(0x0C0 to 0x7FF, ElmProtocol.computeMaskFilter(listOf(0x0C0)))
        val (filt, mask) = ElmProtocol.computeMaskFilter(listOf(0x1A0, 0x1A8))
        assertEquals(0x7F7, mask)
        assertEquals(0x1A0, filt)
        for (i in listOf(0x1A0, 0x1A8)) assertEquals(filt, i and mask)
    }

    // ------------------------------------------------------------------ driver

    @Test
    fun initializeSendsInitSequenceWithHeadersOn() {
        val (elm, fake) = makeElm()
        for (cmd in listOf("ATZ", "ATE0", "ATL0", "ATS0", "ATH1", "ATSP0")) assertTrue(cmd in fake.sent, cmd)
        assertFalse("ATH0" in fake.sent)
        assertEquals("ELM327 v2.3", elm.info["elm"])
        assertEquals("6", elm.protocolNum)
        assertTrue(elm.isCan && !elm.extendedIds)
        assertEquals(3, elm.idLen)
        assertFalse(elm.stSupported)
    }

    @Test
    fun j1939ProtocolNumberIsNotStripped() {
        val fake = FakeElm(dpn = "AA")
        fake.open()
        val elm = Elm327(fake)
        elm.initialize()
        elm.ensureProtocol()
        assertEquals("A", elm.protocolNum)
        assertTrue(elm.extendedIds)
    }

    @Test
    fun queryPidAndVehicleInfo() {
        val (elm, _) = makeElm()
        assertContentEquals(byteArrayOf(0x41, 0x0C, 0x1A, 0xF8.toByte()), elm.query("010C")[0x7E8])
        assertEquals(FakeElm.TEST_VIN, elm.readVin())
        assertEquals(listOf("P0133", "P0100"), elm.readDtcs())
        assertTrue(elm.readSupportedPids().containsAll(listOf(0x0C, 0x0D, 0x42, 0x5A)))
        assertTrue(elm.pidSupportKnown(0x5A))
    }

    @Test
    fun queryRefusesWriteServices() {
        val (elm, fake) = makeElm()
        for (req in listOf("04", "2E0101", "2F0101", "3101FF00", "1003", "2701")) {
            assertFailsWith<ForbiddenService> { elm.query(req) }
        }
        assertFalse("04" in fake.sent)
    }

    /** Chỉ 2 request tới 7B0 được phép; mọi request 0x21 khác bị chặn TRƯỚC khi gửi bất cứ gì tới xe. */
    @Test
    fun service21OnlyExactBrakeModuleReads() {
        val replies = mapOf("211F" to "7B805611FC02000", "2106" to "7B8056106808834")
        val fake = FakeElm(responses = replies.mapValues { listOf(it.value) })
        fake.open()
        val elm = Elm327(fake)
        elm.initialize()
        elm.ensureProtocol()
        val before = fake.sent.toList()
        val blocked = listOf(
            "211F" to null, "211F" to "7DF", "211F" to "7E0", "211F" to "780", "2106" to "7A0", "2101" to "7B0",
            "211E" to "7B0", "215A" to "7B0", "2105" to "7B0", "211F00" to "7B0", "21" to "7B0", "2E1F" to "7B0", "301F" to "7B0",
        )
        for ((req, header) in blocked) {
            assertFailsWith<ForbiddenService>("$req $header") { elm.query(req, header = header) }
            assertFailsWith<ConfigError>("$req $header") { PollRequest(PollRequestConfig(request = req, header = header, name = "x")) }
        }
        assertFailsWith<ForbiddenService> { elm.query("211F", header = "7B0", extAddr = 0x40) }
        assertEquals(before, fake.sent.toList())
        for ((req, line) in replies) {
            assertContentEquals(parseHex(line.substring(5)), elm.query(req, header = "7B0")[0x7B8])
        }
    }

    @Test
    fun negativeResponse() {
        val (elm, _) = makeElm()
        val e = assertFailsWith<NegativeResponse> { elm.query("22F011") }
        assertEquals(0x31, e.nrc)
    }

    @Test
    fun monitorWithSingleIdFilterAndStop() {
        val (elm, fake) = makeElm()
        elm.startMonitor(listOf(0x0C0))
        assertTrue("ATCAF0" in fake.sent && "ATCRA0C0" in fake.sent)
        assertEquals("ATMA", fake.sent.last())
        val frames = mutableListOf<CanFrame>()
        repeat(5) {
            val (lines, _) = elm.readMonitor(0.01)
            frames += lines.mapNotNull { ElmProtocol.parseMonitorLine(it, 0.0) }
        }
        assertTrue(frames.isNotEmpty())
        elm.stopMonitor()
        assertFalse(elm.monitoring)
        elm.enterQueryMode()
        assertTrue("ATCRA" in fake.sent && "ATAR" in fake.sent && "ATCAF1" in fake.sent)
        assertEquals(0, elm.query("010D")[0x7E8]!![2].toInt())
    }

    @Test
    fun monitorUsesStFiltersWhenSupported() {
        val (elm, fake) = makeElm(st = true)
        assertTrue(elm.stSupported)
        elm.startMonitor(listOf(0x0C0, 0x1A0))
        assertTrue("STFAP 0C0,7FF" in fake.sent && "STFAP 1A0,7FF" in fake.sent)
        assertEquals("STMA", elm.monitorCmd)
        elm.stopMonitor()
    }

    @Test
    fun monitorMaskFilterForMultipleIdsOnPlainElm() {
        val (elm, fake) = makeElm()
        elm.startMonitor(listOf(0x0C0, 0x1A0, 0x2B0, 0x3C0))
        assertTrue(fake.sent.any { it.startsWith("ATCF") } && fake.sent.any { it.startsWith("ATCM") })
        elm.stopMonitor()
    }

    // ------------------------------------------------------------------ transport (thread)

    private fun runTransport(t: ElmTransport, seconds: Double): List<GatewayEvent> {
        val events = Collections.synchronizedList(mutableListOf<GatewayEvent>())
        t.start { events += it }
        Thread.sleep((seconds * 1000).toLong())
        t.stop()
        return events.toList()
    }

    private fun factory(make: () -> FakeElm) = LinkFactory { make() }

    @Test
    fun transportPollModeEndToEnd() {
        val cfg = ElmConfig(
            mode = "poll", link = LinkConfig(type = "tcp"),
            poll = listOf(
                PollRequestConfig(pid = "0C"),
                PollRequestConfig(pid = "5A", signal = "accel_pct"),
                PollRequestConfig(name = "steer_deg", request = "22F010", length = 2, signed = true, scale = 0.1),
            ),
        )
        val events = runTransport(ElmTransport(cfg, linkFactory = factory { FakeElm() }), 0.6)
        val updates = events.filterIsInstance<SignalUpdate>().associate { it.name to it.value }
        assertEquals(1726.0, updates["rpm"])
        assertEquals(25.1, updates["accel_pct"])
        assertEquals(-18.0, updates["steer_deg"] as Double, 1e-9)
        val info = events.filterIsInstance<VehicleInfo>().first()
        assertEquals(FakeElm.TEST_VIN, info.vin)
        assertEquals(listOf("P0133", "P0100"), info.dtcs.map { it["code"] })
        val states = events.filterIsInstance<LinkStatus>().map { it.state }
        assertEquals(LinkState.CONNECTING, states.first())
        assertTrue(LinkState.UP in states)
        assertEquals(LinkState.DOWN, states.last())
    }

    @Test
    fun transportMonitorRestartsAfterBufferFull() {
        val cfg = ElmConfig(mode = "monitor", link = LinkConfig(type = "tcp"), readVehicleInfo = false)
        val t = ElmTransport(cfg, monitorIds = listOf(0x0C0, 0x1A0), linkFactory = factory { FakeElm(bufferFullEvery = 7) })
        val events = runTransport(t, 0.5)
        assertTrue(events.filterIsInstance<CanFrame>().size > 20)
        val stats = t.statsSnapshot()
        assertTrue((stats["buffer_full"] as Long) > 0 && (stats["monitor_restarts"] as Long) > 0, stats.toString())
    }

    @Test
    fun transportHybridModeGetsFramesAndPids() {
        val cfg = ElmConfig(
            mode = "hybrid", hybridMonitorMs = 100, link = LinkConfig(type = "tcp"), readVehicleInfo = false,
            poll = listOf(PollRequestConfig(pid = "0C")),
        )
        val events = runTransport(ElmTransport(cfg, monitorIds = listOf(0x0C0), linkFactory = factory { FakeElm() }), 1.0)
        assertTrue(events.any { it is CanFrame })
        assertTrue(events.any { it is SignalUpdate && it.name == "rpm" })
    }

    @Test
    fun hybridWithoutIdsPollsOnly() {
        val cfg = ElmConfig(mode = "hybrid", link = LinkConfig(type = "tcp"), readVehicleInfo = false, poll = listOf(PollRequestConfig(pid = "0C")))
        val fakes = mutableListOf<FakeElm>()
        val t = ElmTransport(cfg, linkFactory = factory { FakeElm().also { fakes += it } })
        val events = runTransport(t, 0.5)
        assertEquals("poll", t.statsSnapshot()["active_mode"])
        assertTrue(events.none { it is CanFrame })
        assertFalse(fakes.first().sent.contains("ATMA")) // không nghe cả bus mỗi chu kỳ
    }

    @Test
    fun transportReconnectsWhenAdapterMissing() {
        val cfg = ElmConfig(mode = "poll", link = LinkConfig(type = "tcp"), reconnectMinS = 0.05, reconnectMaxS = 0.1)
        val t = ElmTransport(cfg, linkFactory = factory { FakeElm(failOpen = true) })
        val events = runTransport(t, 0.6)
        assertTrue(events.count { it is LinkStatus && it.state == LinkState.DOWN } >= 3)
        assertTrue((t.statsSnapshot()["disconnects"] as Long) >= 2)
        assertNull(t.fatalError)
    }
}
