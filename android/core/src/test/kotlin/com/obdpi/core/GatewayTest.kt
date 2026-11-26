package com.obdpi.core

import com.obdpi.client.VehicleClient
import com.obdpi.client.VehicleEvent
import com.obdpi.core.config.AppConfig
import com.obdpi.core.config.ConfigLoader
import com.obdpi.core.config.SimulatorConfig
import com.obdpi.core.log.CandumpLogger
import com.obdpi.core.log.Retention
import com.obdpi.core.transport.SimulatorTransport
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import java.io.File
import java.nio.file.Files
import java.util.Collections
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

private fun <T : Any> waitFor(timeoutMs: Long = 6000, what: String = "điều kiện", f: () -> T?): T {
    val end = System.currentTimeMillis() + timeoutMs
    while (System.currentTimeMillis() < end) {
        f()?.let { return it }
        Thread.sleep(20)
    }
    throw AssertionError("Hết giờ chờ $what")
}

private fun tempDir(): File = Files.createTempDirectory("obdpi-test").toFile().apply { deleteOnExit() }

private fun mockConfig(scenario: String = "idle"): AppConfig = ConfigLoader.load(Repo.file("config/mock.yaml")).apply {
    publisher.host = "127.0.0.1"
    publisher.port = 0
    transport.simulator.scenario = scenario
    logging.candump = false
}

/** Đầu-cuối: Gateway (xe giả lập + WebSocket) <-> SDK client — đúng đường dữ liệu UI teammate sẽ dùng trên Android. */
class GatewayTest {
    @Test
    fun websocketContractWithClientSdk() = runBlocking {
        val gw = Gateway(mockConfig(), platform = "test")
        gw.start()
        val client = VehicleClient("ws://127.0.0.1:${gw.port}").start()
        val events = Collections.synchronizedList(mutableListOf<VehicleEvent>())
        val scope = CoroutineScope(Dispatchers.IO)
        scope.launch { client.events.collect { events += it } }
        try {
            val hello = waitFor(what = "hello") { client.hello.value }
            assertEquals("obdpi", hello.server)
            assertEquals("test", hello.platform)
            assertEquals(Contract.CORE_NAMES, hello.signals)
            assertEquals(Contract.EVENT_NAMES, hello.events)

            // idle: đứng yên ở N, kéo phanh tay, nổ máy -> sau recover_s = 1 s thì interlock OK
            val ok = waitFor(what = "interlock ok") { client.latest()?.takeIf { it.interlockOk } }
            assertEquals("N", ok.gear)
            assertEquals(true, ok.engineRunning)
            assertEquals(true, ok.parkingBrake)
            assertTrue(ok.link.isUp && ok.isValid("steer_deg") && ok.isValid("gear"))
            assertEquals(88.0, ok.extraDouble("coolant_c"))

            // tần số state ~30 Hz
            val seq0 = ok.seq
            Thread.sleep(1000)
            val rate = client.latest()!!.seq - seq0
            assertTrue(rate in 25..35, "rate=$rate")

            val reply = client.request("sim_set", mapOf("gear" to "D", "steer_deg" to -120))
            assertTrue(reply.ok, reply.toString())
            val d = waitFor(what = "gear D") { client.latest()?.takeIf { it.gear == "D" } }
            assertEquals(listOf("gear_not_allowed:D"), d.interlock.reasons)
            assertEquals(-120.0, d.steerDeg!!, 0.2)
            waitFor(what = "event gear_changed") { events.firstOrNull { it.name == "gear_changed" && it.to == "D" } }
            waitFor(what = "event interlock_changed") { events.firstOrNull { it.name == "interlock_changed" && it.bool("ok") == false } }

            assertTrue(client.request("sim_set", mapOf("parking_brake" to false)).ok)
            waitFor(what = "parking_brake_off") { client.latest()?.takeIf { "parking_brake_off" in it.interlock.reasons } }

            val status = client.request("get_status")
            assertTrue(status.ok)
            val st = status.obj("status")!!
            assertTrue(st["frames"].toString().toLong() > 0)
            assertEquals("\"test\"", st["platform"].toString())
            assertEquals("unknown_command", client.request("nope").error)
            val bad = client.request("sim_set", mapOf("gear" to "X", "steer_deg" to 10))
            assertTrue(!bad.ok && bad.error!!.contains("gear"))
            assertEquals("D", client.latest()!!.gear) // lỗi ở 1 trường -> không đổi trường nào
            assertTrue(client.request("mark", mapOf("label" to "x")).error!!.contains("Không có CAN log"))
            assertTrue(client.request("sim_reset").ok)
            assertTrue(client.request("ping").ok)
        } finally {
            scope.cancel()
            client.close()
            gw.stop()
        }
    }

    @Test
    fun invalidJsonKeepsConnectionAndRepliesError() {
        val gw = Gateway(mockConfig(), platform = "test")
        val r = gw.reply("not json")
        assertEquals(false, r["ok"])
        assertTrue((r["error"] as String).startsWith("invalid_json"))
        assertEquals("unknown_command", gw.reply("{\"cmd\":\"confirm_gear\"}")["error"]) // xe số tự động: đã bỏ
        assertEquals(true, gw.reply("{\"cmd\":\"ping\",\"id\":7}")["ok"])
    }

    @Test
    fun portInUseIsReportedOnStart() {
        val a = Gateway(mockConfig()).apply { start() }
        try {
            val cfg = mockConfig().apply { publisher.port = a.port }
            val b = Gateway(cfg)
            val err = runCatching { b.start() }.exceptionOrNull()
            assertNotNull(err)
            assertTrue(err is java.io.IOException, err.toString())
        } finally {
            a.stop()
        }
    }
}

class CandumpReplayTest {
    @Test
    fun candumpFormatIsCompatibleWithPython() {
        val f = CanFrame(1700000000.123456, 0x0C0, parseHex("7CFC0A0000000003")!!)
        assertEquals("(1700000000.123456) can0 0C0#7CFC0A0000000003", f.toCandump())
        val back = CanFrame.fromCandump(f.toCandump())!!
        assertEquals(0x0C0, back.arbId)
        assertContentEquals(f.data, back.data)
        assertEquals(1700000000.123456, back.ts, 1e-6)
        val ext = CanFrame.fromCandump("(1.5) can0 18DAF110#03410D00")!!
        assertTrue(ext.extended && ext.arbId == 0x18DAF110)
        val ta = CanFrame.fromCandump("(1700000000.100000)  can0  123   [2]  11 22")!!
        assertEquals(0x123, ta.arbId)
        assertContentEquals(byteArrayOf(0x11, 0x22), ta.data)
        for (bad in listOf("can0 123#11", "(1.0) can0 123##0112", "(1.0) can0 123#112233445566778899", "", "# comment")) {
            assertNull(CanFrame.fromCandump(bad), bad)
        }
        assertEquals("(2.000000) can0 7E8#", CanFrame(1.9999999, 0x7E8, ByteArray(0)).toCandump())
    }

    @Test
    fun simulatorLogReplayRoundtripThroughGateway() {
        val dir = tempDir()
        val cfg0 = mockConfig()
        val sim = SimulatorTransport(SimulatorConfig("demo", 8), cfg0.resolvePath(cfg0.decoder.dbc)!!)
        val logger = CandumpLogger(dir, "sim")
        val lock = Any()
        sim.start { ev -> if (ev is CanFrame) synchronized(lock) { logger.write(ev) } }
        Thread.sleep(700)
        sim.stop()
        synchronized(lock) { logger.close() }
        assertTrue(logger.frames > 50)
        val log = logger.currentFile!!

        val cfg = mockConfig().apply {
            transport.type = "replay"
            transport.replay.path = log.absolutePath
            transport.replay.speed = 0.0
            transport.replay.loop = false
        }
        val gw = Gateway(cfg)
        gw.start()
        try {
            val view = waitFor(what = "replay decode") { gw.onEngine { gw.state.coreView() }.takeIf { it["gear"] != null } }
            assertEquals("P", view["gear"]) // số tự động: 2,5 s đầu kịch bản ở P
            assertEquals(true, view["parking_brake"])
            assertEquals(true, view["door_open"])
            val status = gw.onEngine { gw.status() }
            assertEquals("replay", (status["transport"] as Map<*, *>)["kind"])
        } finally {
            gw.stop()
        }
    }

    @Test
    fun markWritesMarkersCsvReadableByAnalyze() {
        val dir = tempDir()
        val cfg = mockConfig().apply {
            logging.candump = true
            logging.dir = dir.absolutePath
            logging.label = "test"
        }
        val gw = Gateway(cfg)
        val r = gw.onEngineNow { gw.reply("{\"cmd\":\"mark\",\"label\":\"gear_N\"}") }
        assertEquals(true, r["ok"], r.toString())
        val markers = File(r["file"] as String)
        val lines = markers.readLines()
        assertEquals("ts,label", lines[0])
        assertTrue(lines[1].endsWith(",gear_N"))
    }

    @Test
    fun retentionDeletesOldestOwnedFilesOnly() {
        val dir = tempDir()
        val names = listOf("20260101_000000_a.log", "20260102_000000_b.log", "20260103_000000_c.log", "khong_xoa.log")
        names.forEachIndexed { i, n ->
            File(dir, n).apply {
                writeBytes(ByteArray(600))
                setLastModified(1_700_000_000_000L + i * 1000)
            }
        }
        val deleted = Retention.enforce(dir, keepMb = 1300.0 / (1024 * 1024), minFreeMb = 0.0)
        assertEquals(listOf("20260101_000000_a.log"), deleted.map { it.name })
        assertTrue(File(dir, "khong_xoa.log").exists())
    }
}

/** Dùng trong test khi gateway CHƯA start (engine vẫn chạy được tác vụ). */
private fun <T> Gateway.onEngineNow(block: () -> T): T = onEngine(3000, block)
