package com.obdpi.core

import com.obdpi.core.config.ConfigError
import com.obdpi.core.config.ConfigLoader
import com.obdpi.core.elm.Elm327
import com.obdpi.core.elm.ElmProtocol
import com.obdpi.core.elm.ForbiddenService
import com.obdpi.core.elm.IncompleteResponse
import com.obdpi.core.elm.LinkFactory
import com.obdpi.core.elm.NegativeResponse
import com.obdpi.core.transport.ElmTransport
import com.obdpi.core.uds.Candidate
import com.obdpi.core.uds.ScanStopped
import com.obdpi.core.uds.Snapshot
import com.obdpi.core.uds.Uds
import com.obdpi.core.uds.UdsAnalysis
import com.obdpi.core.uds.UdsScanner
import com.obdpi.core.uds.UdsSession
import java.io.File
import java.util.Collections
import java.util.concurrent.atomic.AtomicInteger
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** Port của tests/test_uds_scan.py — dò DID BMW (CAN Extended Addressing): driver, scanner, phân tích, YAML gợi ý. */
class UdsScanTest {
    private val gearCode = mapOf("P" to 1, "R" to 2, "N" to 3, "D" to 4)

    /** Xe giả: EGS 18 (số + DID bộ đếm + DID dài), DSC 29 (phanh bit 1, phanh tay ĐẢO bit 0), EPS 30 (góc lái). */
    private fun did(block: (Map<String, Any>) -> ByteArray) = block

    private fun bmwCar(): Map<Int, Map<Int, (Map<String, Any>) -> ByteArray>> {
        val counter = AtomicInteger()
        return mapOf(
            0x18 to mapOf(
                0xF186 to did { byteArrayOf(0x01) },
                0xD107 to did { st -> byteArrayOf(0xAA.toByte(), gearCode.getValue(st["gear"] as String).toByte(), 0x00) },
                0xD108 to did { byteArrayOf(counter.getAndIncrement().toByte(), 0x10) }, // bộ đếm: đổi mỗi lần đọc
                0xD1F0 to did { ByteArray(12) { i -> i.toByte() } }, // 15 byte payload -> nhiều frame
            ),
            0x29 to mapOf(
                0xD200 to did { st -> byteArrayOf((0x40 or (if (st["brake"] == true) 0x02 else 0x00)).toByte(), 0x00) },
                0xD201 to did { st -> byteArrayOf((if (st["park"] == true) 0x00 else 0x01).toByte()) },
            ),
            0x30 to mapOf(
                0xD300 to did { st ->
                    val v = Math.round((st["steer"] as Double) * 10).toInt()
                    byteArrayOf((v shr 8).toByte(), v.toByte(), 0x55)
                },
            ),
        )
    }

    private val baseState: Map<String, Any> = mapOf("gear" to "P", "brake" to false, "park" to true, "steer" to 0.0)

    private class Bmw(val elm: Elm327, val fake: BmwFakeElm, val session: UdsSession)

    private fun makeBmw(pending: Set<Pair<Int, Int>> = emptySet(), vin: String? = null): Bmw {
        val fake = BmwFakeElm(bmwCar(), baseState, pending, vin?.let { mapOf("0902" to FakeElm.vinFrames(it)) } ?: emptyMap())
        fake.open()
        val elm = Elm327(fake)
        val session = UdsSession()
        Uds.prepare(elm, session)
        return Bmw(elm, fake, session)
    }

    private fun hexBytes(s: String) = parseHex(s)!!

    // ------------------------------------------------------------------ driver ELM

    @Test
    fun parseStripsTesterAddressAndSkipsResponsePending() {
        val want = hexBytes("62D10701")
        assertContentEquals(want, ElmProtocol.parseResponseLines(listOf("618F10462D10701"), 3, extAddr = true)[0x618])
        // adapter đã tự bỏ byte địa chỉ: F1 không phải PCI hợp lệ nên vẫn hiểu đúng
        assertContentEquals(want, ElmProtocol.parseResponseLines(listOf("6180462D10701"), 3, extAddr = true)[0x618])
        assertContentEquals(want, ElmProtocol.parseResponseLines(listOf("618F1037F2278", "618F10462D10701"), 3, extAddr = true)[0x618])
        val inc = mutableSetOf<Int>()
        val out = ElmProtocol.parseResponseLines(listOf("618F1100F62D1F00001"), 3, extAddr = true, incomplete = inc)
        assertEquals(setOf(0x618), inc)
        assertContentEquals(hexBytes("62D1F00001"), out[0x618])
    }

    @Test
    fun queryWithExtendedAddressSetsUpCeaAndFlowControl() {
        val b = makeBmw()
        assertEquals("0902", b.fake.sent.last()) // prepare đã đọc VIN theo OBD chuẩn
        var mark = b.fake.sent.size
        b.elm.setReceiveAddress("618")
        assertContentEquals(hexBytes("62D107AA0100"), b.elm.query("22D107", header = "6F1", extAddr = 0x18)[0x618])
        val setup = b.fake.sent.drop(mark)
        for (cmd in listOf("ATCRA618", "ATSH6F1", "ATFCSH6F1", "ATFCSD18300000", "ATFCSM1", "ATCEA18")) assertTrue(cmd in setup, cmd)
        assertTrue(setup.indexOf("ATFCSM1") < setup.indexOf("ATCEA18"))
        mark = b.fake.sent.size
        b.elm.setReceiveAddress("618")
        b.elm.query("22D107", header = "6F1", extAddr = 0x18)
        assertEquals(listOf("22D107"), b.fake.sent.drop(mark)) // cùng ECU: không gửi lại lệnh AT nào
    }

    @Test
    fun multiFrameFallsBackFromResponseCount() {
        val b = makeBmw()
        b.elm.setReceiveAddress("618")
        assertFailsWith<IncompleteResponse> { b.elm.query("22D1F0", header = "6F1", extAddr = 0x18, responseCount = 1) }
        val scanner = UdsScanner(b.elm)
        val want = ByteArray(12) { it.toByte() }
        assertContentEquals(want, scanner.readDid(0x18, 0xD1F0))
        assertTrue("18:D1F0" in scanner.multiFrame)
        val mark = b.fake.sent.size
        assertContentEquals(want, scanner.readDid(0x18, 0xD1F0))
        assertEquals(listOf("22D1F0"), b.fake.sent.drop(mark)) // lần sau đọc đầy đủ ngay, không qua "count = 1"
    }

    @Test
    fun responsePendingIsReread() {
        val b = makeBmw(pending = setOf(0x18 to 0xD107))
        assertContentEquals(hexBytes("AA0100"), UdsScanner(b.elm).readDid(0x18, 0xD107))
    }

    @Test
    fun switchingBackToObdTurnsExtendedAddressingOff() {
        val b = makeBmw()
        UdsScanner(b.elm).readDid(0x18, 0xD107)
        val mark = b.fake.sent.size
        b.elm.setReceiveAddress(null)
        assertContentEquals(hexBytes("410C1AF8"), b.elm.query("010C")[0x7E8])
        assertTrue(b.fake.sent.drop(mark).containsAll(listOf("ATCEA", "ATFCSM0", "ATCRA")))
        assertEquals(null, b.fake.cea)
        assertEquals(null, b.fake.cra)
    }

    @Test
    fun writeServicesRefusedWithExtendedAddressing() {
        val b = makeBmw()
        val mark = b.fake.sent.size
        for (req in listOf("2ED10701", "2F D1 07 03", "1003", "2701", "3101FF00")) {
            assertFailsWith<ForbiddenService> { b.elm.query(req, header = "6F1", extAddr = 0x18) }
        }
        assertEquals(emptyList<String>(), b.fake.sent.drop(mark)) // bị chặn trước khi gửi bất cứ thứ gì
    }

    // ------------------------------------------------------------------ scanner

    @Test
    fun prepareReadsVinAndFindEcus() {
        val b = makeBmw()
        assertEquals(FakeElm.TEST_VIN, b.session.vin)
        assertEquals("6", b.elm.protocolNum)
        val found = UdsScanner(b.elm).findEcus(listOf(0x10, 0x18, 0x29, 0x30, 0x40))
        assertEquals(mapOf(0x18 to "ok", 0x29 to "NRC 31", 0x30 to "NRC 31"), found)
        b.session.ecus.putAll(found)
        assertEquals(listOf(0x18, 0x29, 0x30), Uds.scanTargets(b.session))
        assertEquals(listOf(0x30), Uds.scanTargets(b.session, listOf(0x30)))
    }

    @Test
    fun scanDidsKeepsPositiveAndCountsNrc() {
        val b = makeBmw()
        val scanner = UdsScanner(b.elm)
        val seen = mutableListOf<Int>()
        val found = scanner.scanDids(0x18, Uds.parseRanges("D100-D10F,D1F0"), onFound = { d, _ -> seen += d })
        assertEquals(setOf(0xD107, 0xD108, 0xD1F0), found.keys)
        assertEquals(listOf(0xD107, 0xD108, 0xD1F0), seen)
        assertEquals("AA0100", found[0xD107])
        assertEquals(14, scanner.nrc[0x31])
        assertEquals(3, scanner.stats["positive"])
    }

    @Test
    fun scanStopKeepsPartialResults() {
        val b = makeBmw()
        val calls = AtomicInteger()
        val scanner = UdsScanner(b.elm, shouldStop = { calls.getAndIncrement() > 9 })
        val found = sortedMapOf<Int, String>()
        assertFailsWith<ScanStopped> { scanner.scanDids(0x18, listOf(0xD100..0xD1FF), found) }
        assertEquals(setOf(0xD107, 0xD108), found.keys)
    }

    @Test
    fun parseRangesRejectsBadInput() {
        assertEquals(listOf(0xD000..0xDFFF, 0x4000..0x4000), Uds.parseRanges("d000-dfff, 4000"))
        for (bad in listOf("", "E000-D000", "1-10000", "xyz")) assertFailsWith<IllegalArgumentException>(bad) { Uds.parseRanges(bad) }
    }

    // ------------------------------------------------------------------ chụp + phân tích

    private fun scannedSession(vin: String? = null): Pair<Bmw, UdsScanner> {
        val b = makeBmw(vin = vin)
        val scanner = UdsScanner(b.elm, multiFrame = b.session.multiFrame)
        b.session.ecus.putAll(scanner.findEcus(listOf(0x18, 0x29, 0x30)))
        for ((ecu, rng) in listOf(0x18 to "D100-D10F,D1F0", 0x29 to "D200-D20F", 0x30 to "D300-D30F")) {
            scanner.scanDids(ecu, Uds.parseRanges(rng), b.session.dids.getOrPut(ecu) { sortedMapOf() })
        }
        return b to scanner
    }

    private fun takeAll(b: Bmw, scanner: UdsScanner) {
        val targets = b.session.targets()
        val plan = listOf(
            "gear_P" to mapOf("gear" to "P"), "gear_R" to mapOf("gear" to "R"), "gear_N" to mapOf("gear" to "N"),
            "gear_D" to mapOf("gear" to "D"), "gear_N" to mapOf("gear" to "N"), "gear_P" to mapOf("gear" to "P"),
            "gear_D" to mapOf("gear" to "D"), "gear_R" to mapOf("gear" to "R"),
            "brake_on" to mapOf("brake" to true), "brake_off" to mapOf("brake" to false),
            "brake_on" to mapOf("brake" to true), "brake_off" to mapOf("brake" to false),
            "park_on" to mapOf("park" to true), "park_off" to mapOf("park" to false),
            "park_on" to mapOf("park" to true), "park_off" to mapOf("park" to false),
            "steer_left" to mapOf("steer" to 45.0), "steer_center" to mapOf("steer" to 0.0), "steer_right" to mapOf("steer" to -45.0),
            "steer_left" to mapOf("steer" to 44.0), "steer_center" to mapOf("steer" to 0.3), "steer_right" to mapOf("steer" to -46.0),
        )
        for ((label, change) in plan) {
            b.fake.state = baseState + change
            b.session.snapshots += scanner.snapshot(targets, label)
        }
        b.fake.state = baseState
    }

    @Test
    fun snapshotsAndAnalysisFindEachSignal() {
        val (b, scanner) = scannedSession()
        takeAll(b, scanner)
        val res = UdsAnalysis.analyze(b.session.snapshots)

        val gear = res["gear"]!!.first()
        assertEquals(Triple("18:D107", "byte", 1), Triple(gear.key, gear.kind, gear.pos))
        val brake = res["brake"]!!.first()
        assertEquals(listOf<Any?>("29:D200", "bit", 0, 1), listOf(brake.key, brake.kind, brake.pos, brake.bit))
        val park = res["park"]!!.first()
        assertEquals(listOf<Any?>("29:D201", "bit", 0), listOf(park.key, park.kind, park.bit))
        val steer = res["steer"]!!.first()
        assertEquals(listOf<Any?>("30:D300", "word", 0, true), listOf(steer.key, steer.kind, steer.pos, steer.signed))
        for (cands in res.values) assertTrue(cands.none { it.key == "18:D108" }) // bộ đếm không bao giờ là ứng viên

        assertEquals(
            "{ name: gear, header: \"6F1\", ext_addr: \"18\", rx: \"618\", request: \"22D107\", " +
                "byte: 1, length: 1, map: { 1: \"P\", 2: \"R\", 3: \"N\", 4: \"D\" } }",
            gear.pollYaml(),
        )
        assertTrue(brake.pollYaml()!!.endsWith("byte: 0, length: 1, bit: 1 }"))
        assertTrue(park.pollYaml()!!.endsWith("map: { 0: \"true\", 1: \"false\" } }")) // bit đảo: 0 = đang kéo phanh tay
        assertTrue("signed: true, scale: 1.0" in steer.pollYaml()!!) // dương = trái (hợp đồng v1)
        val report = UdsAnalysis.renderReport(b.session, res)
        assertTrue("[gear -> gear]" in report && "ext_addr: \"18\"" in report)
    }

    @Test
    fun scanSavedAsVehicleProfile() {
        val (b, scanner) = scannedSession()
        takeAll(b, scanner)
        val res = UdsAnalysis.analyze(b.session.snapshots)
        val dir = java.nio.file.Files.createTempDirectory("obdpi-veh").toFile().apply { deleteOnExit() }
        val f = com.obdpi.core.vehicle.Vehicles.uniqueFile(dir, com.obdpi.core.vehicle.Vehicles.slugify("Xe dò thử"))
        f.writeText(UdsAnalysis.vehicleProfileYaml(b.session, res, "Xe dò thử"))
        assertEquals("xe_do_thu.yaml", f.name)
        val cfg = ConfigLoader.load(Repo.file("config/vgate_icar_pro_2s.yaml"), f) // ghép được lên hồ sơ adapter thật
        val names = cfg.transport.elm.poll.map { it.name ?: it.pid }.toSet()
        assertTrue(names.containsAll(listOf("gear", "brake_on", "parking_brake", "steer_deg", "0C", "0D")), names.toString())
        assertEquals("6", cfg.transport.elm.protocol)
        assertEquals("Xe dò thử", cfg.vehicle.name)
        assertEquals("^" + FakeElm.TEST_VIN.take(8), cfg.vehicle.vinPattern)
        assertEquals("xe_do_thu", com.obdpi.core.vehicle.VehicleLibrary(dir).match(FakeElm.TEST_VIN)?.id)
    }

    private val euVin = "WBA8E11050K123456" // BMW sản xuất ở châu Âu ("0" ở ký tự 10: VIN không ghi năm)

    private fun bmwWithVin(vin: String, ecus: Map<Int, Map<Int, (Map<String, Any>) -> ByteArray>> = bmwCar()): Pair<BmwFakeElm, Elm327> {
        val car = BmwFakeElm(ecus, mapOf("gear" to "N", "brake" to true, "park" to true, "steer" to 0.0),
            responses = mapOf("0902" to FakeElm.vinFrames(vin)))
        car.open()
        val elm = Elm327(car)
        elm.initialize(protocol = "6")
        elm.ensureProtocol()
        return car to elm
    }

    @Test
    fun bmwProfileFoundByVinAndFingerprint() {
        // Port của test_bmw_profile_found_by_vin_and_fingerprint
        val (b, scanner) = scannedSession(euVin)
        assertEquals(euVin, b.session.vin)
        takeAll(b, scanner)
        val vdir = java.nio.file.Files.createTempDirectory("obdpi-bmw").toFile().apply { deleteOnExit() }
        File(vdir, "bmw_fg.yaml").writeText(Repo.file("vehicles/bmw_fg.yaml").readText())
        File(vdir, "x3_cua_toi.yaml").writeText(UdsAnalysis.vehicleProfileYaml(b.session, UdsAnalysis.analyze(b.session.snapshots), "X3 của tôi"))
        val lib = com.obdpi.core.vehicle.VehicleLibrary(vdir)
        val x3 = lib.get("x3_cua_toi")!!.vehicle!!
        val generic = lib.get("bmw_fg")!!.vehicle!!
        assertEquals("^WBA8E110", x3.vinPattern)
        assertEquals(
            listOf(
                listOf("6F1", "18", "618", "22D107", 3), listOf("6F1", "29", "629", "22D200", 2),
                listOf("6F1", "29", "629", "22D201", 1), listOf("6F1", "30", "630", "22D300", 3),
            ),
            x3.fingerprint.map { listOf(it.header, it.extAddr, it.rx, it.request, it.length) },
        )
        val v = com.obdpi.core.vehicle.Vehicles
        val (car, elm) = bmwWithVin(euVin)
        val sent = v.probesToSend(lib.fingerprinted(), euVin)
        assertEquals(setOf("6F1"), sent.map { it.header }.toSet()) // VIN khớp -> được hỏi kiểu riêng của BMW
        val probes = v.runProbes(elm, sent)
        assertEquals("x3_cua_toi", lib.match(euVin, probes)?.id)
        assertEquals(7, v.matchScore(x3, euVin, probes))
        assertEquals(2, v.matchScore(generic, euVin, probes))
        assertEquals(null, car.cea)
        val services = car.sent.map { it.replace(" ", "").uppercase() }.filterNot { it.startsWith("AT") || it.startsWith("ST") }.map { it.take(2) } // bỏ lệnh adapter (AT, STN)
        assertTrue(services.all { it in setOf("01", "09", "22") }, services.toString()) // chỉ đọc

        // cùng 8 ký tự đầu VIN nhưng hộp số không có DID D107 -> vân tay sai -> về hồ sơ BMW chung
        val other = "WBA8E11050K999999"
        val ecus = bmwCar().mapValues { (addr, dids) -> if (addr == 0x18) dids - 0xD107 else dids }
        val (_, elm2) = bmwWithVin(other, ecus)
        assertEquals("bmw_fg", lib.match(other, v.runProbes(elm2, v.probesToSend(lib.fingerprinted(), other)))?.id)
        assertTrue(v.probesToSend(lib.fingerprinted(), "WBA5R11050K777777").isEmpty()) // BMW dòng khác: không hỏi
        assertEquals("bmw_fg", lib.match("WBA5R11050K777777", emptyMap())?.id)
        assertTrue(v.probesToSend(lib.fingerprinted(), null).isEmpty()) // không VIN: không gửi câu 6F1 nào
        assertNull(lib.match(null, emptyMap()))
    }

    @Test
    fun suggestedYamlLoadsInConfigAndDrivesTheTransport() {
        val (b, scanner) = scannedSession()
        takeAll(b, scanner)
        val res = UdsAnalysis.analyze(b.session.snapshots)
        val lines = listOf("gear", "brake", "park", "steer").map { res[it]!!.first().pollYaml()!! }
        val yaml = "transport:\n  elm:\n    mode: poll\n    read_vehicle_info: false\n    poll:\n      - { pid: '0C' }\n" +
            lines.joinToString("") { "      - $it\n" }
        val cfg = ConfigLoader.parse(yaml, ".") // đi qua đúng bộ kiểm tra config (ext_addr cần header + rx)
        assertEquals("18", cfg.transport.elm.poll[1].extAddr)
        assertEquals(mapOf(1 to "P", 2 to "R", 3 to "N", 4 to "D"), cfg.transport.elm.poll[1].map)

        val car = BmwFakeElm(bmwCar(), mapOf("gear" to "N", "brake" to true, "park" to true, "steer" to 12.5))
        val t = ElmTransport(cfg.transport.elm, linkFactory = LinkFactory { car })
        val events = Collections.synchronizedList(mutableListOf<GatewayEvent>())
        t.start { events += it }
        Thread.sleep(800)
        t.stop()
        val updates = events.toList().filterIsInstance<SignalUpdate>().associate { it.name to it.value }
        assertEquals("N", updates["gear"])
        assertEquals(true, updates["brake_on"])
        assertEquals("true", updates["parking_brake"]) // map -> chuỗi; Contract.coerce đổi thành bool
        assertEquals(125.0, updates["steer_deg"] as Double, 1e-9) // raw 125 * scale 1.0: hệ số thật phải đo trên xe
        assertEquals(1726.0, updates["rpm"]) // PID OBD vẫn chạy xen kẽ (CEA đã tắt, CRA đã bỏ)
    }

    @Test
    fun analysisNeedsTwoStatesAndIgnoresBadLabels() {
        val snaps = mutableListOf(Snapshot("brake_on", 0.0, mapOf("29:D200" to "42")), Snapshot("nhan-la", 0.0, mapOf("29:D200" to "40")))
        assertEquals(emptyMap<String, List<Candidate>>(), UdsAnalysis.analyze(snaps))
        snaps += Snapshot("brake_off", 0.0, mapOf("29:D200" to null)) // đọc lỗi -> bỏ DID đó
        assertEquals(mapOf<String, List<Candidate>>("brake" to emptyList()), UdsAnalysis.analyze(snaps))
    }

    @Test
    fun sessionRoundtripAndSharedFormatWithPython() {
        val (b, scanner) = scannedSession()
        b.session.snapshots += scanner.snapshot(b.session.targets(), "gear_P")
        val file = File.createTempFile("uds_", ".json")
        try {
            b.session.save(file)
            b.session.save(file) // ghi đè file đã có
            val loaded = UdsSession.load(file)
            assertEquals(JsonUtil.toJson(b.session.toMap()), JsonUtil.toJson(loaded.toMap()))
            assertEquals("AA0100", loaded.dids[0x18]!![0xD107])
            assertTrue("18:D1F0" in loaded.multiFrame)
        } finally {
            file.delete()
        }
        assertFailsWith<IllegalArgumentException> { UdsSession.fromJson("{\"format\": \"khac\"}") }
        // file do bản Python ghi (khoá hex, indent, null) đọc được ở bản Kotlin
        val py = """{"format": "obdpi-uds-scan", "version": 1, "created": "2026-12-10T10:00:00", "header": "6F1",
            "vin": null, "adapter": {"elm": "ELM327 v2.3"}, "ecus": {"18": "ok"}, "scanned": {"18": ["D000-DFFF"]},
            "dids": {"18": {"D107": "AA0100"}}, "multi_frame": [],
            "snapshots": [{"label": "gear_P", "ts": 1.5, "values": {"18:D107": "AA0100", "18:D108": null}}]}"""
        val s = UdsSession.fromJson(py)
        assertEquals(listOf(0x18 to 0xD107), s.targets())
        assertEquals(null, s.snapshots[0].values["18:D108"])
        assertNotNull(s.adapter["elm"])
    }

    // ------------------------------------------------------------------ config

    @Test
    fun configExtAddrValidation() {
        fun load(line: String) = ConfigLoader.parse("transport:\n  elm:\n    poll:\n      - $line\n", ".")
        val cfg = load("{ name: gear, header: \"6F1\", ext_addr: \"18\", rx: \"618\", request: \"22D107\", map: { 1: \"P\" } }")
        assertEquals("18", cfg.transport.elm.poll[0].extAddr)
        for (bad in listOf(
            "{ name: gear, header: \"6F1\", ext_addr: \"18\", request: \"22D107\" }", // thiếu rx
            "{ pid: \"0C\", ext_addr: \"18\" }",
            "{ name: gear, header: \"6F1\", ext_addr: \"1G\", rx: \"618\", request: \"22D107\" }",
        )) {
            val e = assertFailsWith<ConfigError> { load(bad) }
            assertTrue("ext_addr" in e.message!!, e.message)
        }
    }

    @Test
    fun negativeResponseStillRaisedForScannerUsers() {
        val b = makeBmw()
        val e = assertFailsWith<NegativeResponse> { UdsScanner(b.elm).readDid(0x29, 0xF186) }
        assertEquals(0x31, e.nrc)
    }
}
