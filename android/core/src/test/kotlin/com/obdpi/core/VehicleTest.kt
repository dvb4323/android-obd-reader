package com.obdpi.core

import com.obdpi.core.config.ConfigError
import com.obdpi.core.config.ConfigLoader
import com.obdpi.core.config.VehicleConfig
import com.obdpi.core.transport.SimulatorTransport
import com.obdpi.core.vehicle.VehicleLibrary
import com.obdpi.core.vehicle.VehicleProfile
import com.obdpi.core.vehicle.Vehicles
import java.io.File
import java.nio.file.Files
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** Port của tests/test_vehicles.py — hồ sơ xe ghép lên hồ sơ adapter, giới hạn phạm vi an toàn, tự nhận theo VIN. */
class VehicleTest {
    private val base = Repo.file("config/vgate_icar_pro_2s.yaml")
    private val bmw = Repo.file("vehicles/bmw_fg.yaml")
    private val vinX3 = "WBAWY3105L0123456" // WBA..., ký tự 10 "L" = năm model 2020

    private fun tempDir(): File = Files.createTempDirectory("obdpi-veh").toFile().apply { deleteOnExit() }

    private fun write(dir: File, name: String, text: String): File = File(dir, name).apply {
        parentFile.mkdirs()
        writeText(text, Charsets.UTF_8)
    }

    @Test
    fun shippedVehiclesLoadOnEveryElmProfile() {
        val lib = VehicleLibrary(Repo.file("vehicles"))
        val profiles = lib.profiles()
        assertTrue(profiles.isNotEmpty() && profiles.all { it.vehicle != null }, profiles.map { it.error }.toString())
        for (b in listOf("vgate_icar_pro_2s.yaml", "re_capture.yaml")) {
            val res = lib.check(Repo.file("config/$b"))
            assertTrue(res.values.all { it == null }, res.toString())
        }
    }

    @Test
    fun overlayReplacesVehiclePartsAndKeepsAdapterParts() {
        val cfg = ConfigLoader.load(base, bmw)
        val plain = ConfigLoader.load(base)
        assertEquals("bmw_fg", cfg.vehicleId)
        assertEquals("BMW", cfg.vehicle.make)
        assertEquals("6", cfg.transport.elm.protocol)
        assertEquals("poll", cfg.transport.elm.mode)
        assertEquals(listOf("0C", "0D"), cfg.transport.elm.poll.take(2).map { it.pid })
        // phần của adapter giữ nguyên: Bluetooth, WebSocket, interlock, log
        assertEquals(plain.transport.elm.link, cfg.transport.elm.link)
        assertEquals(plain.interlock, cfg.interlock)
        assertEquals(plain.publisher, cfg.publisher)
        assertEquals(plain.logging, cfg.logging)
        assertTrue(cfg.transport.elm.readVehicleInfo)
        assertEquals("", plain.vehicleId)
    }

    @Test
    fun vehicleCannotTouchSafetyOrAdapter() {
        val d = tempDir()
        for ((body, msg) in listOf(
            "interlock:\n  allowed_gears: [N, D]\n" to "không được có [interlock]",
            "state:\n  stale_s: 60\n" to "không được có [state]",
            "publisher:\n  port: 1\n" to "không được có",
            "transport:\n  elm:\n    link: { type: tcp }\n" to "link thuộc về adapter",
            "transport:\n  type: simulator\n" to "chỉ được có 'elm'",
        )) {
            val f = write(d, "x.yaml", "vehicle: { name: X }\n$body")
            val e = assertFailsWith<ConfigError>(body) { ConfigLoader.load(base, f) }
            assertTrue(msg in e.message!!, e.message)
        }
        val noName = write(d, "y.yaml", "transport:\n  elm: { protocol: '6' }\n")
        assertTrue("vehicle.name" in assertFailsWith<ConfigError> { ConfigLoader.load(base, noName) }.message!!)
        val typo = write(d, "z.yaml", "vehicle: { name: X }\ntransport:\n  elm: { protcol: '6' }\n")
        assertTrue("key không hợp lệ" in assertFailsWith<ConfigError> { ConfigLoader.load(base, typo) }.message!!)
        val sim = assertFailsWith<ConfigError> { ConfigLoader.load(Repo.file("config/mock.yaml"), bmw) }
        assertTrue("xe giả lập" in sim.message!!)
    }

    @Test
    fun decoderIsReplacedWholeAndDbcResolvesFromVehicleDir() {
        val d = tempDir()
        write(File(d, "dbc"), "car.dbc", Repo.file("dbc/sim_vehicle.dbc").readText())
        val f = write(
            File(d, "vehicles"), "car.yaml",
            "vehicle: { name: Car }\n" +
                "decoder:\n  dbc: ../dbc/car.dbc\n  signals:\n    gear: { message: TRANSMISSION, signal: GEAR_LEVER }\n",
        )
        val cfg = ConfigLoader.load(Repo.file("config/re_capture.yaml"), f)
        assertEquals(File(d, "dbc/car.dbc").canonicalFile, cfg.resolvePath(cfg.decoder.dbc))
        assertEquals(listOf("gear"), cfg.decoder.signals.keys.toList())
        cfg.logging.candump = false
        // decoder đọc được DBC theo đường dẫn tương đối của file xe
        Gateway(cfg, transport = SimulatorTransport(cfg.transport.simulator, Repo.file("dbc/sim_vehicle.dbc")))
    }

    @Test
    fun vehicleRulesValidated() {
        val d = tempDir()
        for ((body, msg) in listOf(
            "wmi: [WBAX]" to "wmi", "wmi: [WIO]" to "wmi", "years: [2020, 2010]" to "years", "vin_pattern: '^WB[A'" to "vin_pattern",
        )) {
            val f = write(d, "v.yaml", "vehicle: { name: X, $body }\n")
            assertTrue(msg in assertFailsWith<ConfigError>(body) { ConfigLoader.load(base, f) }.message!!)
        }
    }

    @Test
    fun matchScoreRules() {
        assertEquals(2, Vehicles.matchScore(VehicleConfig(name = "a", wmi = listOf("WBA")), vinX3))
        assertEquals(3, Vehicles.matchScore(VehicleConfig(name = "a", wmi = listOf("WBA"), years = listOf(2018, 2025)), vinX3))
        assertEquals(0, Vehicles.matchScore(VehicleConfig(name = "a", wmi = listOf("WBA"), years = listOf(2008, 2015)), vinX3))
        assertEquals(4, Vehicles.matchScore(VehicleConfig(name = "a", vinPattern = "^WBAWY31"), vinX3))
        // có vin_pattern thì không rơi về wmi: hồ sơ dò riêng một chiếc không nhận nhầm BMW khác
        assertEquals(0, Vehicles.matchScore(VehicleConfig(name = "a", wmi = listOf("WBA"), vinPattern = "^WBAXX"), vinX3))
        assertEquals(0, Vehicles.matchScore(VehicleConfig(name = "a"), vinX3))
        assertEquals(0, Vehicles.matchScore(VehicleConfig(name = "a", wmi = listOf("WBA")), null))
        assertEquals(0, Vehicles.matchScore(VehicleConfig(name = "a", wmi = listOf("WBA")), "WBA123"))
    }

    @Test
    fun libraryMatchPrefersSpecificProfile() {
        val vdir = File(tempDir(), "vehicles")
        write(vdir, "bmw_fg.yaml", bmw.readText())
        val lib = VehicleLibrary(vdir)
        assertEquals("bmw_fg", lib.match(vinX3)?.id)
        assertNull(lib.match("KNADE1234P1234567"))
        write(vdir, "x3_cua_toi.yaml", "vehicle: { name: X3 của tôi, vin_pattern: '^WBAWY310' }\n")
        write(vdir, "hong.yaml", "vehicle: [1, 2]\n") // file lỗi: liệt kê được, không bao giờ được chọn
        assertEquals("x3_cua_toi", lib.match(vinX3)?.id)
        assertEquals("bmw_fg", lib.match("WBA5R1105M0999999")?.id) // BMW khác vẫn về hồ sơ chung
        assertEquals("bmw_fg", lib.match(vinX3, skip = setOf("x3_cua_toi"))?.id) // hồ sơ lỗi lúc chạy bị bỏ qua
        val bad = assertNotNull(lib.get("hong"))
        assertNull(bad.vehicle)
        assertTrue("vehicle.name" in bad.error!!)
        assertNull(lib.resolve("generic"))
        assertNull(lib.resolve(null))
        assertEquals(File(vdir, "x3_cua_toi.yaml"), lib.resolve("x3_cua_toi"))
        assertTrue("Không có hồ sơ xe 'khong_co'" in assertFailsWith<ConfigError> { lib.resolve("khong_co") }.message!!)
    }

    @Test
    fun profileInfoAndStateExposesProfile() {
        val cfg = ConfigLoader.load(base, bmw)
        assertEquals(mapOf("id" to "bmw_fg", "name" to "BMW (D-CAN, đời ~2008+)"), Vehicles.profileInfo(cfg))
        assertEquals("generic", Vehicles.profileInfo(ConfigLoader.load(base))["id"])
        val mock = ConfigLoader.load(Repo.file("config/mock.yaml")).apply { logging.candump = false }
        val gw = Gateway(mock, transport = SimulatorTransport(mock.transport.simulator, Repo.file("dbc/sim_vehicle.dbc")))
        assertEquals("simulator", (gw.state.vehicleInfo["profile"] as Map<*, *>)["id"])
        assertEquals("simulator", (gw.status()["vehicle_profile"] as Map<*, *>)["id"])
        gw.state.setVehicleInfo(VehicleInfo(vin = vinX3)) // VIN đọc được vẫn giữ hồ sơ trong vehicle_info
        assertEquals(vinX3, gw.state.vehicleInfo["vin"])
        assertEquals("simulator", (gw.state.vehicleInfo["profile"] as Map<*, *>)["id"])
    }

    @Test
    fun slugAndUniqueFile() {
        assertEquals("bmw_x3_cua_toi_do", Vehicles.slugify("BMW X3 của tôi (Đỏ)"))
        assertEquals("xe", Vehicles.slugify("***"))
        val d = tempDir()
        assertEquals("a.yaml", Vehicles.uniqueFile(d, "a").name)
        File(d, "a.yaml").writeText("x")
        assertEquals("a_2.yaml", Vehicles.uniqueFile(d, "a").name)
    }

    /** Toyota Vios: cùng vector với test_toyota_vios_profile_decodes_reference_frames (Python, cantools). */
    @Test
    fun toyotaViosProfileDecodesReferenceFrames() {
        val cfg = ConfigLoader.load(base, Repo.file("vehicles/toyota_vios.yaml"))
        assertEquals("hybrid", cfg.transport.elm.mode)
        assertEquals(ConfigLoader.load(base).interlock, cfg.interlock)
        val dec = CanDecoder(cfg.resolvePath(cfg.decoder.dbc)!!, cfg.decoder.signals)
        assertEquals(listOf(0x025, 0x0B4, 0x1C4, 0x224, 0x2C1, 0x3BC, 0x614, 0x620), dec.wantedIds)
        val frames: List<Triple<Int, String, Map<String, Any?>>> = listOf(
            Triple(0x3BC, "0020000000000000", mapOf("gear" to "P")),
            Triple(0x3BC, "0010000000000000", mapOf("gear" to "R")),
            Triple(0x3BC, "0008000000000000", mapOf("gear" to "N")),
            Triple(0x3BC, "0000000000000000", mapOf("gear" to "D")),
            Triple(0x3BC, "0002000000000000", mapOf("gear" to "UNKNOWN")),
            Triple(0x620, "0000000000200050", mapOf("door_open" to true, "seatbelt_on" to false, "parking_brake" to true)),
            Triple(0x620, "0000000000000000", mapOf("door_open" to false, "seatbelt_on" to true, "parking_brake" to false)),
            Triple(0x025, "001E000000000000", mapOf("steer_deg" to 45.0)),
            Triple(0x025, "0FE2000000000000", mapOf("steer_deg" to -45.0)),
            Triple(0x224, "2000000000000000", mapOf("brake_on" to true)),
            Triple(0x224, "0000000000000000", mapOf("brake_on" to false)),
            Triple(0x2C1, "000000000000C800", mapOf("accel_pct" to 100.0)),
            Triple(0x614, "0000001000000000", mapOf("turn_signal" to "LEFT")),
            Triple(0x614, "0000002000000000", mapOf("turn_signal" to "RIGHT")),
            Triple(0x614, "0000003000000000", mapOf("turn_signal" to "OFF")),
            Triple(0x0B4, "00000000000BB800", mapOf("speed_can_kph" to 30.0)),
            Triple(0x1C4, "0400000000000000", mapOf("rpm_can" to 800.0)),
        )
        for ((arb, hex, want) in frames) {
            val got = dec.decode(CanFrame(1.0, arb, parseHex(hex)!!)).associate { it.name to it.value }
            assertEquals(want, want.keys.associateWith { got[it] }, "%03X $hex -> $got".format(arb))
        }
        assertEquals("accel_pid_pct", cfg.transport.elm.poll.first { it.pid == "5A" }.signal)
        assertTrue(VehicleProfile.read(Repo.file("vehicles/toyota_vios.yaml")).describe().endsWith("[chỉ chọn tay]"))
    }

    @Test
    fun bmwProfileCoversBmwWmisAndVinsWithoutYear() {
        // Port của test_bmw_profile_covers_bmw_wmis_and_vins_without_year
        val wmi = Regex("\"([0-9A-Z]{3})\": \"BMW").findAll(Repo.file("src/obdpi/data/wmi.json").readText()).map { it.groupValues[1] }
        val v = ConfigLoader.readVehicle(bmw)
        assertEquals(wmi.sorted().toList(), v.wmi.sorted())
        val lib = VehicleLibrary(Repo.file("vehicles"))
        val euVin = "WBA8E11050K123456"
        for (vin in listOf(euVin, "MMF8E11050K123456", "PM18E11050K123456", "3MW5R1C05L8B12345")) {
            assertEquals("bmw_fg", lib.match(vin)?.id, vin)
        }
        assertEquals(2, Vehicles.matchScore(v, euVin)) // không ghi năm: không +1, không loại
        assertEquals(3, Vehicles.matchScore(v, vinX3))
        assertEquals(0, Vehicles.matchScore(v, "WBAWY31051L123456")) // "1" = 2001, ngoài khoảng
    }

    @Test
    fun samePythonAndKotlinRulesOnSharedFiles() {
        // bmw_fg.yaml được đọc bởi CẢ hai bản: cùng wmi/years -> cùng kết quả tự nhận
        val v = ConfigLoader.readVehicle(bmw)
        assertTrue("WBA" in v.wmi && v.years.size == 2)
        assertEquals(3, Vehicles.matchScore(v, vinX3))
    }
}
