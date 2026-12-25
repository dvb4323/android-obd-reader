package com.obdpi.core

import com.obdpi.core.config.ConfigError
import com.obdpi.core.config.ConfigLoader
import com.obdpi.core.config.ElmConfig
import com.obdpi.core.config.FingerprintProbeConfig
import com.obdpi.core.config.LinkConfig
import com.obdpi.core.config.PollRequestConfig
import com.obdpi.core.config.VehicleConfig
import com.obdpi.core.elm.Elm327
import com.obdpi.core.elm.LinkFactory
import com.obdpi.core.obd.Vin
import com.obdpi.core.transport.ElmTransport
import com.obdpi.core.uds.BmwScheme
import com.obdpi.core.uds.ToyotaScheme
import com.obdpi.core.uds.UdsScheme
import com.obdpi.core.vehicle.VehicleLibrary
import com.obdpi.core.vehicle.Vehicles
import java.io.File
import java.nio.file.Files
import java.util.Collections
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertSame
import kotlin.test.assertTrue

/** Port của tests/test_fingerprint.py — tự nhận xe = VIN + vân tay (vehicle.fingerprint). */
class FingerprintTest {
    private val toyotaVin = "RL4B29F30K5012345" // RL4 = Toyota Motor Vietnam, ký tự 10 'K' = 2019
    private val bmwVin = "WBAWY310500C12345"

    private fun p(header: String, request: String, rx: String? = null, extAddr: String? = null, extRx: String? = null, length: Int? = null) =
        FingerprintProbeConfig(header, request, rx, extAddr, extRx, length)

    private val gear = p("7E1", "2181", length = 3)
    private val body = p("750", "21A7", rx = "758", extAddr = "40", extRx = "40", length = 8)
    private val bmwEgs = p("6F1", "22D107", rx = "618", extAddr = "18", length = 3)

    private fun vios(wmi: List<String> = emptyList(), years: List<Int> = emptyList()) =
        VehicleConfig(name = "Vios", wmi = wmi, years = years, fingerprint = listOf(gear, body))

    private fun ok(vararg probes: FingerprintProbeConfig, length: Int? = null): Map<String, String> =
        probes.associate { Vehicles.probeKey(it) to "00".repeat(length ?: it.length ?: 1) }

    private fun tempDir(): File = Files.createTempDirectory("obdpi-fp").toFile().apply { deleteOnExit() }

    @Test
    fun wmiTableAndSchemeForVin() {
        assertEquals("Toyota (Việt Nam)", Vin.decode(toyotaVin)!!["make"])
        assertTrue(Vin.decode(bmwVin)!!["make"].toString().startsWith("BMW"))
        assertEquals("Kia Motors Korea", Vin.decode(FakeElm.TEST_VIN)!!["make"])
        assertSame(ToyotaScheme, UdsScheme.forVin(toyotaVin))
        assertSame(ToyotaScheme, UdsScheme.forVin("JTHBK1GG0D2012345")) // Lexus
        assertSame(BmwScheme, UdsScheme.forVin(bmwVin))
        assertSame(BmwScheme, UdsScheme.forVin("WMWXR310X0TL12345")) // MINI
        assertNull(UdsScheme.forVin(FakeElm.TEST_VIN))
        assertNull(UdsScheme.forVin(null))
        assertNull(UdsScheme.forVin("RL4"))
    }

    @Test
    fun fingerprintConfigValidated() {
        ConfigLoader.validateVehicle(vios())
        val bad = listOf(
            p("7E1", "2E0101"), p("7E1", "1101"), p("7E1", "218"),
            p("750", "21A7", extAddr = "40"), p("7E1", "2181", extRx = "40"), p("18DA10F1", "22F186"),
            p("7E1", "2181", length = -1),
        )
        for (x in bad) {
            val e = assertFailsWith<ConfigError>(x.toString()) { ConfigLoader.validateVehicle(VehicleConfig(name = "x", fingerprint = listOf(x))) }
            assertTrue("fingerprint" in e.message!!, e.message)
        }
        val e = assertFailsWith<ConfigError> { ConfigLoader.validateVehicle(VehicleConfig(name = "x", fingerprint = List(9) { gear })) }
        assertTrue("tối đa 8" in e.message!!)
        // đọc từ YAML (khoá snake_case như bản Python)
        val dir = tempDir()
        val f = File(dir, "v.yaml").apply {
            writeText(
                "vehicle:\n  name: \"Vios\"\n  fingerprint:\n    - { header: \"750\", ext_addr: \"40\", ext_rx: \"40\", rx: \"758\", request: \"21A7\", length: 8 }\n",
            )
        }
        assertEquals(listOf(body), ConfigLoader.readVehicle(f).fingerprint)
    }

    @Test
    fun onlyStandardProbesGoToAnUnknownCar() {
        assertTrue(Vehicles.isStandardProbe(gear) && Vehicles.isStandardProbe(p("7E0", "2101")))
        assertFalse(Vehicles.isStandardProbe(body) || Vehicles.isStandardProbe(bmwEgs))
        assertFalse(Vehicles.isStandardProbe(p("7B0", "2103")))
        assertFalse(Vehicles.isStandardProbe(p("7DF", "0100")))
        val noRules = vios()
        val bmw = VehicleConfig(name = "BMW", wmi = listOf("WBA"), fingerprint = listOf(bmwEgs))
        val toyotaVn = vios(wmi = listOf("RL4"), years = listOf(2014, 2023))
        assertEquals(listOf(gear), Vehicles.probesToSend(listOf(noRules, bmw, toyotaVn), null))
        assertEquals(listOf(gear, body), Vehicles.probesToSend(listOf(bmw, toyotaVn), toyotaVin))
        assertEquals(listOf(gear, bmwEgs), Vehicles.probesToSend(listOf(noRules, bmw, toyotaVn), bmwVin))
        assertEquals(emptyList(), Vehicles.probesToSend(listOf(vios(wmi = listOf("RL4"), years = listOf(2020, 2023))), toyotaVin))
        assertEquals(listOf(gear), Vehicles.probesToSend(listOf(noRules, noRules), null))
        val many = (0 until 40).map { VehicleConfig(name = "x$it", fingerprint = listOf(p("7E0", "21%02X".format(it)))) }
        assertEquals(32, Vehicles.probesToSend(many, null).size)
    }

    @Test
    fun matchScoreWithFingerprint() {
        val v = vios()
        assertEquals(0, Vehicles.matchScore(v, null))
        assertEquals(0, Vehicles.matchScore(v, null, emptyMap()))
        assertEquals(3, Vehicles.matchScore(v, null, ok(gear)))
        assertEquals(3, Vehicles.matchScore(v, toyotaVin, ok(gear, body)))
        assertEquals(0, Vehicles.matchScore(v, null, mapOf(Vehicles.probeKey(gear) to Vehicles.NEGATIVE)))
        assertEquals(0, Vehicles.matchScore(v, null, ok(gear, length = 5)))
        val t = vios(wmi = listOf("RL4"), years = listOf(2014, 2023))
        assertEquals(6, Vehicles.matchScore(t, toyotaVin, ok(gear, body)))
        assertEquals(3, Vehicles.matchScore(t, toyotaVin, ok(gear)))
        assertEquals(0, Vehicles.matchScore(t, toyotaVin, ok(gear) + (Vehicles.probeKey(body) to Vehicles.NEGATIVE)))
        assertEquals(0, Vehicles.matchScore(t, bmwVin, ok(gear, body)))
        assertEquals(3, Vehicles.matchScore(t, null, ok(gear)))
        assertNull(Vehicles.fingerprintVerdict(VehicleConfig(name = "x"), null, ok(gear)))
        assertEquals(2, Vehicles.matchScore(VehicleConfig(name = "a", wmi = listOf("RL4")), toyotaVin, ok(gear)))
    }

    private fun library(): VehicleLibrary {
        val d = tempDir()
        File(d, "a_toyota_hang.yaml").writeText("vehicle: { name: \"Toyota (cả hãng)\", wmi: [\"RL4\"] }\n")
        File(d, "b_vios.yaml").writeText(
            "vehicle:\n  name: \"Vios của tôi\"\n  fingerprint:\n    - { header: \"7E1\", request: \"2181\", length: 3 }\n",
        )
        return VehicleLibrary(d)
    }

    @Test
    fun libraryPrefersProfileWhoseFingerprintAnswers() {
        val lib = library()
        assertEquals(listOf("Vios của tôi"), lib.fingerprinted().map { it.name })
        assertEquals("a_toyota_hang", lib.match(toyotaVin)?.id)
        assertEquals("b_vios", lib.match(toyotaVin, ok(gear))?.id)
        assertEquals("b_vios", lib.match(null, ok(gear))?.id)
        assertNull(lib.match(null, mapOf(Vehicles.probeKey(gear) to Vehicles.NEGATIVE)))
        assertTrue("vân tay 1 câu hỏi" in lib.get("b_vios")!!.describe())
    }

    @Test
    fun autoChoiceSwitchesOnlyOnEvidence() {
        val lib = library()
        // không VIN, không vân tay -> giữ hồ sơ đang chạy (không khởi động lại vô ích)
        assertNull(Vehicles.autoChoice(lib, "", null, emptyMap()))
        assertEquals("b_vios", Vehicles.autoChoice(lib, "", null, ok(gear)))
        assertEquals("b_vios", Vehicles.autoChoice(lib, "a_toyota_hang", toyotaVin, ok(gear)))
        assertNull(Vehicles.autoChoice(lib, "b_vios", toyotaVin, ok(gear))) // đã đúng
        // lần này 7E1 chưa trả lời (chưa kết luận): giữ b_vios, không tụt về hồ sơ chung của hãng rồi lại đổi về
        assertNull(Vehicles.autoChoice(lib, "b_vios", toyotaVin, emptyMap()))
        // 7E1 trả lời "không có" = không phải xe này -> đổi
        assertEquals("a_toyota_hang", Vehicles.autoChoice(lib, "b_vios", toyotaVin, mapOf(Vehicles.probeKey(gear) to Vehicles.NEGATIVE)))
        assertEquals("", Vehicles.autoChoice(lib, "a_toyota_hang", bmwVin, emptyMap())) // VIN xe khác -> OBD chung
        assertEquals("a_toyota_hang", Vehicles.autoChoice(lib, "", toyotaVin, emptyMap(), skip = setOf("b_vios")))
    }

    private fun viosCar(vin: String?): ToyotaFakeElm = ToyotaFakeElm(
        std = mapOf("7E1" to mapOf("2181" to { _: Map<String, Any> -> byteArrayOf(0x03, 0x20, 0x00) }, "2101" to { _ -> byteArrayOf(0x00) })),
        body = mapOf(0x40 to mapOf("21A7" to { _: Map<String, Any> -> ByteArray(8) })),
        responses = mapOf("0902" to (vin?.let { FakeElm.vinFrames(it) } ?: listOf("NO DATA"))),
    )

    @Test
    fun runProbesAgainstTheCar() {
        val fake = viosCar(toyotaVin)
        fake.open()
        val elm = Elm327(fake)
        elm.initialize(protocol = "6")
        elm.ensureProtocol()
        val wrongLen = p("7E1", "2101", length = 4)
        val unsupported = p("7E1", "21FF")
        val absent = p("7E3", "2101")
        val res = Vehicles.runProbes(elm, listOf(gear, body, wrongLen, unsupported, absent))
        assertEquals("032000", res[Vehicles.probeKey(gear)])
        assertEquals("00".repeat(8), res[Vehicles.probeKey(body)])
        assertEquals(Vehicles.NEGATIVE, res[Vehicles.probeKey(unsupported)])
        assertFalse(Vehicles.probeKey(absent) in res)
        assertEquals(3, Vehicles.matchScore(vios(), toyotaVin, res))
        assertEquals(0, Vehicles.matchScore(VehicleConfig(name = "x", fingerprint = listOf(gear, wrongLen)), null, res))
        assertNull(fake.cea)
        assertTrue(elm.query("010C").isNotEmpty())
        assertTrue(fake.requests.toList().all { it.third.take(2) in setOf("01", "09", "21", "22") })
    }

    /** Android: transport hỏi vân tay lúc kết nối -> VehicleInfo.fingerprint -> GatewayService chọn hồ sơ. */
    @Test
    fun transportReportsFingerprintInVehicleInfo() {
        for (vin in listOf(toyotaVin, null)) {
            val d = tempDir()
            File(d, "vios_cua_toi.yaml").writeText(
                "vehicle:\n  name: \"Vios của tôi\"\n  vin_pattern: \"^RL4B29F3\"\n  fingerprint:\n" +
                    "    - { header: \"7E1\", rx: \"7E9\", request: \"2181\", length: 3 }\n" +
                    "    - { header: \"750\", ext_addr: \"40\", ext_rx: \"40\", rx: \"758\", request: \"21A7\", length: 8 }\n",
            )
            val lib = VehicleLibrary(d)
            val car = viosCar(vin)
            val cfg = ElmConfig(mode = "poll", link = LinkConfig(type = "tcp"), poll = listOf(PollRequestConfig(pid = "0C")))
            cfg.fingerprints = lib.fingerprinted()
            val t = ElmTransport(cfg, linkFactory = LinkFactory { car })
            val events = Collections.synchronizedList(mutableListOf<GatewayEvent>())
            t.start { events += it }
            Thread.sleep(600)
            t.stop()
            val info = events.toList().filterIsInstance<VehicleInfo>().first()
            assertEquals(vin, info.vin)
            assertEquals("vios_cua_toi", lib.match(info.vin, info.fingerprint)?.id, "vin=$vin")
            assertEquals(vin != null, car.requests.toList().any { it.first == "750" }, "vin=$vin") // không VIN: không hỏi 750
            assertFalse("fingerprint" in info.toMap()) // nội bộ: không gửi cho UI (hợp đồng v1 giữ nguyên)
            assertTrue(events.toList().filterIsInstance<SignalUpdate>().any { it.name == "rpm" }) // poll vẫn chạy sau đó
        }
    }
}
