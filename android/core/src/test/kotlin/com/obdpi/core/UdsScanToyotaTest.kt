package com.obdpi.core

import com.obdpi.core.config.ConfigLoader
import com.obdpi.core.elm.Elm327
import com.obdpi.core.elm.LinkFactory
import com.obdpi.core.transport.ElmTransport
import com.obdpi.core.uds.BmwScheme
import com.obdpi.core.uds.ToyotaScheme
import com.obdpi.core.uds.Uds
import com.obdpi.core.uds.UdsAnalysis
import com.obdpi.core.uds.UdsScanner
import com.obdpi.core.uds.UdsScheme
import com.obdpi.core.uds.UdsSession
import java.io.File
import java.util.Collections
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertSame
import kotlin.test.assertTrue

/** Port của tests/test_uds_scan_toyota.py — dò dữ liệu chẩn đoán Toyota: ECU 7xx + thân xe 750+xx, LID 0x21. */
class UdsScanToyotaTest {
    private val gearCode = mapOf("P" to 1, "R" to 2, "N" to 3, "D" to 4)
    private val body40 = ToyotaScheme.body(0x40)
    private val baseState: Map<String, Any> =
        mapOf("gear" to "P", "brake" to false, "park" to true, "door" to false, "belt" to true)

    private fun v(block: (Map<String, Any>) -> ByteArray) = block

    /** Giống toyota_car() bản Python: 7E1 2181 (số + bộ đếm), 7B0 2103 (phanh bit 3), 7C0 2120 (phanh tay bit 0), 750+40 21A7. */
    private fun toyotaCar(): ToyotaFakeElm {
        var counter = 0
        return ToyotaFakeElm(
            std = mapOf(
                "7E1" to mapOf(
                    "2101" to v { byteArrayOf(0x00, 0x11) },
                    "2181" to v { s -> byteArrayOf(gearCode.getValue(s["gear"] as String).toByte(), 0x20, (counter++).toByte()) },
                ),
                "7B0" to mapOf(
                    "2101" to v { byteArrayOf(0x00) },
                    "2103" to v { s -> byteArrayOf((0x80 or (if (s["brake"] == true) 0x08 else 0)).toByte(), 0x00) },
                ),
                "7C0" to mapOf(
                    "2101" to v { byteArrayOf(0x01) },
                    "2120" to v { s -> byteArrayOf((0x10 or (if (s["park"] == true) 0x01 else 0)).toByte()) },
                ),
            ),
            body = mapOf(
                0x40 to mapOf(
                    "2101" to v { byteArrayOf(0x02) },
                    "21A7" to v { s ->
                        byteArrayOf(
                            (if (s["door"] == true) 0x04 else 0).toByte(), 1, 2, 3, 4,
                            (if (s["belt"] == true) 0x80 else 0).toByte(), 6, 7,
                        )
                    },
                ),
            ),
            state = baseState,
        )
    }

    private class T(val elm: Elm327, val fake: ToyotaFakeElm, val session: UdsSession, val scanner: UdsScanner)

    private fun scanned(): T {
        val fake = toyotaCar()
        fake.open()
        val elm = Elm327(fake)
        val session = UdsSession(scheme = "toyota")
        Uds.prepare(elm, session)
        val scanner = UdsScanner(elm, multiFrame = session.multiFrame, scheme = ToyotaScheme)
        session.ecus.putAll(scanner.findEcus())
        for (ecu in Uds.scanTargets(session)) {
            scanner.scanDids(ecu, ToyotaScheme.presets.getValue("chuan"), session.dids.getOrPut(ecu) { sortedMapOf() })
        }
        return T(elm, fake, session, scanner)
    }

    private fun takeAll(t: T) {
        val plan = listOf(
            "gear_P" to mapOf("gear" to "P"), "gear_R" to mapOf("gear" to "R"), "gear_N" to mapOf("gear" to "N"),
            "gear_D" to mapOf("gear" to "D"), "gear_N" to mapOf("gear" to "N"), "gear_P" to mapOf("gear" to "P"),
            "gear_D" to mapOf("gear" to "D"), "gear_R" to mapOf("gear" to "R"),
            "brake_on" to mapOf("brake" to true), "brake_off" to mapOf("brake" to false),
            "brake_on" to mapOf("brake" to true), "brake_off" to mapOf("brake" to false),
            "park_on" to mapOf("park" to true), "park_off" to mapOf("park" to false),
            "park_on" to mapOf("park" to true), "park_off" to mapOf("park" to false),
            "door_open" to mapOf("door" to true), "door_closed" to mapOf("door" to false),
            "door_open" to mapOf("door" to true), "door_closed" to mapOf("door" to false),
            "belt_on" to mapOf("belt" to true), "belt_off" to mapOf("belt" to false),
            "belt_on" to mapOf("belt" to true), "belt_off" to mapOf("belt" to false),
        )
        for ((label, change) in plan) {
            t.fake.state = baseState + change
            t.session.snapshots += t.scanner.snapshot(t.session.targets(), label)
        }
        t.fake.state = baseState
    }

    @Test
    fun schemeLabelsAddressesAndRanges() {
        val s = ToyotaScheme
        assertEquals("7E1", s.ecuLabel(0x7E1))
        assertEquals("750+40", s.ecuLabel(body40))
        assertEquals(body40, s.parseEcu("750+40"))
        assertEquals(0x7E1, s.parseEcu("7e1"))
        val a = s.address(body40)
        assertEquals(listOf<Any?>("750", "758", 0x40, 0x40), listOf(a.header, a.rx, a.extAddr, a.extRx))
        val b = s.address(0x7E1)
        assertEquals(listOf<Any?>("7E1", "7E9", null, null), listOf(b.header, b.rx, b.extAddr, b.extRx))
        assertEquals("2181", s.request(0x2181))
        assertEquals("22F186", s.request(0x22F186))
        assertEquals("6181", s.prefix(0x2181).toHex())
        assertEquals("62F186", s.prefix(0x22F186).toHex())
        assertEquals(listOf(0x2101..0x21FF, 0x220100..0x2201FF), s.parseRanges("2101-21ff, 220100-2201FF"))
        for (bad in listOf("2E0101-2E01FF", "2101-2201", "21FF-2101", "7DF", "", "2201-22FF")) {
            assertFailsWith<IllegalArgumentException>(bad) { s.parseRanges(bad) }
        }
        for (bad in listOf("7DF", "6F1", "800", "751+40", "750+100")) {
            assertFailsWith<IllegalArgumentException>(bad) { s.parseEcu(bad) }
        }
        // chỉ CAN ID chẩn đoán đã biết + thân xe sau 750: không gửi frame trùng ID message thật trên bus
        assertTrue(s.defaultEcus.all { it > 0xFFF || it in ToyotaScheme.STD_ECUS })
        assertSame(ToyotaScheme, UdsScheme.of("Toyota"))
        assertSame(BmwScheme, UdsScheme.of(null))
    }

    @Test
    fun scanOnlySendsReadServices() {
        val t = scanned()
        val sids = t.fake.requests.toList().map { it.third.take(2) }.toSet()
        assertTrue(sids.all { it in setOf("01", "09", "21", "22") }, sids.toString())
    }

    @Test
    fun findEcusAndScanLids() {
        val t = scanned()
        assertEquals(setOf(0x7E1, 0x7B0, 0x7C0, body40), t.session.ecus.keys)
        assertEquals(listOf(0x7E1, 0x7C0, 0x7B0, body40), Uds.scanTargets(t.session)) // thứ tự ưu tiên Toyota
        assertEquals(setOf(0x2101, 0x2181), t.session.dids[0x7E1]!!.keys)
        assertEquals("0001020304800607", t.session.dids[body40]!![0x21A7]) // nhiều frame qua 750/758 ghép đúng
        assertTrue(Triple("750", 0x40, "21A7") in t.fake.requests)
    }

    @Test
    fun snapshotsFindEachSignalAndIgnoreCounter() {
        val t = scanned()
        takeAll(t)
        val res = UdsAnalysis.analyze(t.session.snapshots, scheme = ToyotaScheme)
        val gear = res["gear"]!!.first()
        val brake = res["brake"]!!.first()
        val park = res["park"]!!.first()
        val door = res["door"]!!.first()
        val belt = res["belt"]!!.first()
        assertEquals(listOf<Any?>("7E1:2181", "byte", 0), listOf(gear.key, gear.kind, gear.pos))
        assertEquals(listOf<Any?>("7B0:2103", "bit", 0, 3), listOf(brake.key, brake.kind, brake.pos, brake.bit))
        assertEquals(listOf<Any?>("7C0:2120", "bit", 0), listOf(park.key, park.kind, park.bit))
        assertEquals(listOf<Any?>("750+40:21A7", "bit", 0, 2), listOf(door.key, door.kind, door.pos, door.bit))
        assertEquals(listOf<Any?>("750+40:21A7", "bit", 5, 7), listOf(belt.key, belt.kind, belt.pos, belt.bit))
        for (cands in res.values) assertTrue(cands.none { it.key == "7E1:2181" && it.pos == 2 }) // bộ đếm
        assertEquals(
            "{ name: gear, header: \"7E1\", rx: \"7E9\", request: \"2181\", byte: 0, length: 1, " +
                "map: { 1: \"P\", 2: \"R\", 3: \"N\", 4: \"D\" } }",
            gear.pollYaml(),
        )
        assertEquals(
            "{ name: door_open, header: \"750\", ext_addr: \"40\", ext_rx: \"40\", rx: \"758\", " +
                "request: \"21A7\", byte: 0, length: 1, bit: 2 }",
            door.pollYaml(),
        )
        val report = UdsAnalysis.renderReport(t.session, res)
        assertTrue(report.startsWith(ToyotaScheme.reportTitle) && "ECU 7E1 hộp số" in report, report)
    }

    @Test
    fun suggestedProfileMergesAndDrivesTheRealTransport() {
        val t = scanned()
        takeAll(t)
        t.session.vin = FakeElm.TEST_VIN
        val res = UdsAnalysis.analyze(t.session.snapshots, scheme = ToyotaScheme)
        val dir = java.nio.file.Files.createTempDirectory("obdpi-veh").toFile().apply { deleteOnExit() }
        val f = File(dir, "vios_do_thu.yaml")
        val text = UdsAnalysis.vehicleProfileYaml(t.session, res, "Vios dò thử")
        f.writeText(text)
        val cfg = ConfigLoader.load(Repo.file("config/vgate_icar_pro_2s.yaml"), f)
        val names = cfg.transport.elm.poll.mapNotNull { it.name }.toSet()
        assertTrue(names.containsAll(listOf("gear", "brake_on", "parking_brake", "door_open", "seatbelt_on")), names.toString())
        assertTrue("Toyota" in text)
        assertEquals("poll", cfg.transport.elm.mode)

        val elmCfg = cfg.transport.elm
        elmCfg.readVehicleInfo = false
        elmCfg.poll = elmCfg.poll.filter { it.name != null || it.pid == "0C" }
        val car = toyotaCar()
        car.state = mapOf("gear" to "N", "brake" to true, "park" to true, "door" to true, "belt" to false)
        val tr = ElmTransport(elmCfg, linkFactory = LinkFactory { car })
        val events = Collections.synchronizedList(mutableListOf<GatewayEvent>())
        tr.start { events += it }
        Thread.sleep(800)
        tr.stop()
        val got = events.toList().filterIsInstance<SignalUpdate>().associate { it.name to it.value }
        assertEquals("N", got["gear"])
        assertEquals(true, got["brake_on"])
        assertEquals(true, got["parking_brake"])
        assertEquals(true, got["door_open"])
        assertEquals(false, got["seatbelt_on"])

        // vân tay: hồ sơ tự nhận lại đúng xe kể cả khi xe không trả lời VIN (chỉ hỏi ECU chuẩn 7E1, không hỏi 750)
        assertTrue("{ header: \"7E1\", rx: \"7E9\", request: \"2181\", length: 3 }" in text, text)
        val lib = com.obdpi.core.vehicle.VehicleLibrary(dir)
        val again = toyotaCar()
        again.open()
        val e2 = Elm327(again)
        e2.initialize(protocol = "6")
        e2.ensureProtocol()
        val probes = com.obdpi.core.vehicle.Vehicles.runProbes(e2, com.obdpi.core.vehicle.Vehicles.probesToSend(lib.fingerprinted(), null))
        assertEquals("vios_do_thu", lib.match(null, probes)?.id)
        assertTrue(again.requests.toList().none { it.first == "750" })
    }

    @Test
    fun sessionRoundtripKeepsSchemeAndV1FilesStillLoad() {
        val t = scanned()
        t.session.snapshots += t.scanner.snapshot(t.session.targets(), "gear_P")
        val file = File.createTempFile("uds_t", ".json")
        try {
            t.session.save(file)
            val raw = JsonUtil.fromJson(kotlinx.serialization.json.Json.parseToJsonElement(file.readText())) as Map<*, *>
            assertEquals("toyota", raw["scheme"])
            assertEquals(2, (raw["version"] as Number).toInt())
            assertTrue("750+40" in (raw["dids"] as Map<*, *>))
            val loaded = UdsSession.load(file)
            assertEquals(JsonUtil.toJson(t.session.toMap()), JsonUtil.toJson(loaded.toMap()))
            assertSame(ToyotaScheme, loaded.sch)
        } finally {
            file.delete()
        }
        // file BMW v1 (chưa có "scheme") vẫn đọc được như cũ
        val v1 = """{"format": "obdpi-uds-scan", "version": 1, "ecus": {"18": "ok"}, "dids": {"18": {"D107": "AA0100"}},
            "snapshots": [{"label": "gear_P", "ts": 1, "values": {"18:D107": "AA0100"}}]}"""
        val old = UdsSession.fromJson(v1)
        assertSame(BmwScheme, old.sch)
        assertEquals(mapOf(0xD107 to "AA0100"), old.dids[0x18]!!.toMap())
    }

    @Test
    fun pythonToyotaSessionLoads() {
        // file phiên Toyota do bản Python ghi (khoá "750+40", request 4/6 chữ số hex) đọc được ở bản Kotlin
        val py = """{"format": "obdpi-uds-scan", "version": 2, "scheme": "toyota", "created": "2026-12-25T10:00:00",
            "header": "6F1", "vin": null, "adapter": {}, "ecus": {"7E1": "ok", "750+40": "NRC 31"},
            "scanned": {"7E1": ["2101-21FF"]}, "dids": {"7E1": {"2181": "0320"}, "750+40": {"21A7": "04", "22F186": "01"}},
            "multi_frame": ["750+40:21A7"],
            "snapshots": [{"label": "gear_N", "ts": 1.0, "values": {"7E1:2181": "0320", "750+40:22F186": null}}]}"""
        val s = UdsSession.fromJson(py)
        assertEquals(listOf(0x7E1 to 0x2181, body40 to 0x21A7, body40 to 0x22F186), s.targets())
        assertEquals("NRC 31", s.ecus[body40])
        val again = JsonUtil.toJson(s.toMap()).toString()
        assertTrue("\"750+40\"" in again && "\"22F186\"" in again, again)
    }
}
