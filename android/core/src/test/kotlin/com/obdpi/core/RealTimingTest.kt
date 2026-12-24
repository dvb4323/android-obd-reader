package com.obdpi.core

import com.obdpi.core.config.ConfigLoader
import com.obdpi.core.config.ElmConfig
import com.obdpi.core.config.LinkConfig
import com.obdpi.core.config.PollRequestConfig
import com.obdpi.core.elm.Elm327
import com.obdpi.core.elm.ElmTimeout
import com.obdpi.core.elm.LinkFactory
import com.obdpi.core.transport.ElmTransport
import java.io.File
import java.nio.file.Files
import java.util.concurrent.CopyOnWriteArrayList
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue

/** Port của tests/test_real_timing.py: lỗi chỉ lộ ra khi adapter có độ trễ thật và khoá điện bật SAU khi gateway chạy. */
class RealTimingTest {
    private val frames = mapOf(0x0C0 to (0.02 to "7CFC0A0000000003"))
    private val pids = listOf("0C", "0D", "11", "05").map { PollRequestConfig(pid = it) }

    private fun waitUntil(timeoutS: Double, what: String, cond: () -> Boolean) {
        val end = Clock.monotonic() + timeoutS
        while (Clock.monotonic() < end) {
            if (cond()) return
            Thread.sleep(20)
        }
        throw AssertionError("Hết giờ chờ $what")
    }

    private fun List<GatewayEvent>.vins() = filterIsInstance<VehicleInfo>().mapNotNull { it.vin }
    private fun List<GatewayEvent>.hasRpm() = any { it is SignalUpdate && it.name == "rpm" && it.value == 1726.0 }

    // ------------------------------------------------------------------ khoá điện bật sau khi gateway chạy

    private fun ignitionAfterStart(mode: String, protocol: String, offS: Double = 0.5) {
        val car = Car(ignition = false, frames = frames)
        val cfg = ElmConfig(mode = mode, protocol = protocol, hybridMonitorMs = 200, noDataTimeoutS = 0.5,
            link = LinkConfig(type = "tcp"), poll = pids)
        val t = ElmTransport(cfg, if (mode == "poll") emptyList() else listOf(0x0C0), LinkFactory { LatencyElm(car) })
        val events = CopyOnWriteArrayList<GatewayEvent>()
        t.start { events += it }
        try {
            waitUntil(4.0, "NO_DATA") { events.any { it is LinkStatus && it.state == LinkState.NO_DATA } }
            Thread.sleep((offS * 1000).toLong())
            assertEquals(emptyList(), events.vins())
            var n = events.size
            car.ignition = true
            waitUntil(8.0, "VIN sau khi bật khoá điện") { events.drop(n).vins().isNotEmpty() }
            n = events.size
            if (mode != "monitor") waitUntil(5.0, "rpm") { events.drop(n).hasRpm() }
            if (mode != "poll") waitUntil(5.0, "frame CAN") { events.drop(n).any { it is CanFrame } }
            assertEquals(mode, t.statsSnapshot()["active_mode"])
            assertEquals(LinkState.UP, events.filterIsInstance<LinkStatus>().last().state)
            assertEquals(1, car.opens.get()) // không phải ngắt Bluetooth để phục hồi
        } finally {
            t.stop()
        }
    }

    @Test
    fun ignitionAfterStartPollAuto() = ignitionAfterStart("poll", "0")

    /** Đủ lâu để cách cũ kịp "tạm bỏ qua 30 s" mọi PID. */
    @Test
    fun ignitionAfterStartPollFixedProtocol() = ignitionAfterStart("poll", "6", offS = 4.0)

    @Test
    fun ignitionAfterStartHybridAuto() = ignitionAfterStart("hybrid", "0")

    @Test
    fun ignitionAfterStartHybridFixedProtocol() = ignitionAfterStart("hybrid", "6")

    @Test
    fun ignitionAfterStartMonitor() = ignitionAfterStart("monitor", "6")

    private fun ignitionCycled(searchS: Double) {
        val car = Car()
        val t = ElmTransport(ElmConfig(mode = "poll", link = LinkConfig(type = "tcp"), poll = pids),
            linkFactory = LinkFactory { LatencyElm(car, searchS = searchS) })
        val events = CopyOnWriteArrayList<GatewayEvent>()
        t.start { events += it }
        try {
            waitUntil(5.0, "rpm lần 1") { events.hasRpm() }
            car.ignition = false
            Thread.sleep(4000)
            val n = events.size
            car.ignition = true
            waitUntil(5.0, "rpm sau khi bật lại khoá điện") { events.drop(n).hasRpm() } // không bị "tạm bỏ qua 30 s"
            assertEquals(FakeElm.TEST_VIN, events.vins().last())
            assertEquals(1, car.opens.get())
        } finally {
            t.stop()
        }
    }

    @Test
    fun ignitionCycledWhileRunning() = ignitionCycled(0.4)

    /** 2.5 s: lâu hơn thời gian chờ 2 s của một request. */
    @Test
    fun ignitionCycledWithSlowSearch() = ignitionCycled(2.5)

    @Test
    fun searchLongerThanProtocolTimeoutKeepsRepliesInStep() {
        val car = Car(ignition = false)
        val elm = Elm327(LatencyElm(car, searchS = 1.0).apply { open() })
        elm.initialize()
        elm.ensureProtocol(0.3) // hết giờ khi ELM còn đang SEARCHING
        assertTrue(elm.protocolNum == null || elm.protocolNum == "0") // không lấy nhầm "STOPPED" làm protocol
        car.ignition = true
        elm.ensureProtocol()
        assertEquals("6", elm.protocolNum)
        assertEquals(0x0D, elm.query("010D")[0x7E8]!![1].toInt())
        assertEquals(0x0C, elm.query("010C")[0x7E8]!![1].toInt())
    }

    @Test
    fun lateReplyIsNotTakenForTheNextRequest() {
        val fake = LatencyElm(Car()).apply { open() }
        val elm = Elm327(fake)
        elm.initialize()
        elm.ensureProtocol()
        fake.obdS = 0.4
        assertFailsWith<ElmTimeout> { elm.query("010C", timeoutS = 0.1) }
        fake.obdS = 0.02
        for (pid in listOf(0x0D, 0x05, 0x0C)) assertEquals(pid, elm.query("01%02X".format(pid))[0x7E8]!![1].toInt())
    }

    // ------------------------------------------------------------------ VIN

    @Test
    fun vinKeptWhenTroubleCodesUnavailable() {
        for (reply in listOf("7E8037F0311", "?", "7E8024300")) {
            val car = Car(responses = mapOf("03" to listOf(reply)))
            val t = ElmTransport(ElmConfig(mode = "poll", link = LinkConfig(type = "tcp"), poll = pids),
                linkFactory = LinkFactory { LatencyElm(car) })
            val events = CopyOnWriteArrayList<GatewayEvent>()
            t.start { events += it }
            try {
                waitUntil(5.0, "thông tin xe") { events.any { it is VehicleInfo } }
                val info = events.filterIsInstance<VehicleInfo>().first()
                assertEquals(FakeElm.TEST_VIN, info.vin, reply)
                assertTrue("0C" in info.supportedPids && info.dtcs.isEmpty(), reply)
            } finally {
                t.stop()
            }
        }
    }

    // ------------------------------------------------------------------ CSV tín hiệu

    @Test
    fun csvMarksStaleValuesAndKeepsExtraSignals() {
        val dir = Files.createTempDirectory("obdpi-csv").toFile()
        val car = Car()
        val cfg = ConfigLoader.load(Repo.file("config/vgate_icar_pro_2s.yaml")).apply {
            publisher.host = "127.0.0.1"
            publisher.port = 0
            logging.dir = dir.absolutePath
            logging.minFreeMb = 0.0
            state.pollStaleS = 0.5
        }
        fun rows(): List<Map<String, String>> {
            val lines = dir.listFiles { f: File -> f.name.endsWith("_signals.csv") }!!.single().readLines()
            val head = lines[0].split(",")
            return lines.drop(1).map { head.zip(it.split(",")).toMap() }.filter { it.size == head.size } // bỏ dòng đang ghi dở
        }

        val gw = Gateway(cfg, transport = ElmTransport(cfg.transport.elm, linkFactory = LinkFactory { LatencyElm(car) }))
        gw.start()
        try {
            Thread.sleep(4000)
            val live = rows().last { !it["rpm"].isNullOrEmpty() } // đọc khi CHƯA đóng file: app chết lúc này vẫn còn dữ liệu
            assertTrue(Regex("""\d{10}\.\d{3}""").matches(live["ts"]!!), live["ts"])
            assertTrue(Clock.epoch() - live["ts"]!!.toDouble() < 2.0)
            assertEquals("1726.0", live["rpm"])
            assertEquals("", live["stale"])
            assertEquals(listOf("90.0", "12.4", "20.0"), listOf("coolant_c", "battery_v", "throttle_pct").map { live[it] })
            car.ignition = false
            Thread.sleep(3000)
        } finally {
            gw.stop()
        }
        val last = rows().last()
        val stale = last["stale"]!!.split("|")
        assertEquals("1726.0", last["rpm"])
        assertTrue(stale.containsAll(listOf("rpm", "speed_kph", "accel_pct")), stale.toString())
        assertTrue("gear" !in stale) // chưa từng có dữ liệu: ô trống, không phải "cũ"
    }
}
