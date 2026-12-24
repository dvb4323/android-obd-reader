package com.obdpi.core

import com.obdpi.core.config.ConfigError
import com.obdpi.core.config.ConfigLoader
import com.obdpi.core.config.InterlockConfig
import com.obdpi.core.config.StateConfig
import com.obdpi.core.dbc.DbcDatabase
import com.obdpi.core.dbc.DbcError
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue

/** DBC: kết quả phải TRÙNG cantools (bản Python). Vector sinh bằng cantools 39.x, xem CHANGELOG 0.3.0. */
class DbcTest {
    private val testDbc = """
        VERSION ""
        NS_ :
        BS_:
        BU_: T
        BO_ 2147484416 EXTMSG: 8 T
         SG_ BE16 : 7|16@0- (0.1,-5) [0|0] "" T
         SG_ BE12 : 27|12@0+ (1,0) [0|0] "" T
         SG_ LE10 : 40|10@1- (0.5,0) [0|0] "" T
         SG_ MUXSEL M : 63|2@0+ (1,0) [0|0] "" T
         SG_ M0SIG m0 : 52|4@1+ (1,0) [0|0] "" T
         SG_ M1SIG m1 : 52|4@1+ (2,1) [0|0] "" T
        CM_ SG_ 2147484416 BE16 "chu thich
        nhieu dong, co ca SG_ ben trong";
        VAL_ 2147484416 MUXSEL 0 "A" 1 "B" ;
    """.trimIndent()

    private fun decode(hexData: String) = DbcDatabase.parse(testDbc).message("EXTMSG")!!.decode(parseHex(hexData)!!)!!

    @Test
    fun extendedIdAndMotorolaIntelSignedMatchCantools() {
        val db = DbcDatabase.parse(testDbc)
        val m = db.message("EXTMSG")!!
        assertEquals(0x300, m.frameId)
        assertTrue(m.extended)
        assertEquals(mapOf(0L to "A", 1L to "B"), m.choices["MUXSEL"])
        // cantools: {'BE16': -3281.8, 'BE12': 837, 'LE10': 179.5, 'MUXSEL': 0, 'M0SIG': 10}
        decode("8000F1234567A53F").let {
            assertEquals(-3281.8, it["BE16"]!!, 1e-9)
            assertEquals(837.0, it["BE12"])
            assertEquals(179.5, it["LE10"])
            assertEquals(0.0, it["MUXSEL"])
            assertEquals(10.0, it["M0SIG"])
            assertTrue("M1SIG" !in it)
        }
        // {'BE16': 20.8, 'BE12': 1029, 'LE10': -125.0, 'MUXSEL': 1, 'M1SIG': 1}
        decode("0102030405060748").let {
            assertEquals(20.8, it["BE16"]!!, 1e-9)
            assertEquals(1029.0, it["BE12"])
            assertEquals(-125.0, it["LE10"])
            assertEquals(1.0, it["M1SIG"])
        }
        // {'BE16': -5.1, 'BE12': 4095, 'LE10': -0.5, 'MUXSEL': 1, 'M1SIG': 31}
        decode("FFFFFFFFFFFFFF7F").let {
            assertEquals(-5.1, it["BE16"]!!, 1e-9)
            assertEquals(4095.0, it["BE12"])
            assertEquals(-0.5, it["LE10"])
            assertEquals(31.0, it["M1SIG"])
        }
        // {'BE16': 3271.6, 'BE12': 383, 'LE10': 0.0, 'MUXSEL': 0, 'M0SIG': 15}
        decode("7FFE80017F00F005").let {
            assertEquals(3271.6, it["BE16"]!!, 1e-9)
            assertEquals(383.0, it["BE12"])
            assertEquals(15.0, it["M0SIG"])
        }
    }

    @Test
    fun encodeMatchesCantools() {
        val m = DbcDatabase.parse(testDbc).message("EXTMSG")!!
        val data = m.encode(mapOf("BE16" to -12.3, "BE12" to 2049.0, "LE10" to -100.5, "MUXSEL" to 1.0, "M1SIG" to 21.0))
        assertEquals("FFB700080137A340", data.toHex()) // cantools encode(strict=False)
    }

    @Test
    fun simVehicleDbcSharedWithPython() {
        val db = DbcDatabase.load(Repo.file("dbc/sim_vehicle.dbc"))
        assertEquals(listOf("STEERING", "PEDALS", "TRANSMISSION", "ENGINE", "BODY"), db.messages.map { it.name })
        assertTrue(db.message("PEDALS")!!.signal("CLUTCH_PRESSED") == null) // xe số tự động: không có côn
        assertEquals("7CFC0A0000000003", db.message("STEERING")!!.encode(mapOf("STEER_ANGLE" to -90.0, "STEER_RATE" to 10.0, "STEER_COUNTER" to 3.0)).toHex())
        assertEquals("F80CD20480000000", db.message("ENGINE")!!.encode(mapOf("ENGINE_RPM" to 830.0, "VEHICLE_SPEED" to 12.34, "COOLANT_TEMP" to 88.0)).toHex())
        val v = db.message("ENGINE")!!.decode(parseHex("F80CD20480000000")!!)!!
        assertEquals(830.0, v["ENGINE_RPM"])
        assertEquals(12.34, v["VEHICLE_SPEED"]!!, 1e-9)
        assertEquals(88.0, v["COOLANT_TEMP"])
        assertEquals(null, db.message("ENGINE")!!.decode(ByteArray(4))) // ngắn hơn DLC -> loại
    }

    @Test
    fun emptyVehicleTemplateParsesAndBadSyntaxIsReported() {
        assertEquals(0, DbcDatabase.load(Repo.file("dbc/vehicle.dbc")).messages.size)
        assertFailsWith<DbcError> { DbcDatabase.parse("BO_ 100 X: 8 T\n SG_ broken line\n") }
        assertFailsWith<DbcError> { DbcDatabase.parse("BO_ 100 X: 8 T\n SG_ S : 60|8@1+ (1,0) [0|0] \"\" T\n") }
    }
}

class ConfigTest {
    @Test
    fun loadsEverySharedConfigFile() {
        val mock = ConfigLoader.load(Repo.file("config/mock.yaml"))
        assertEquals("simulator", mock.transport.type)
        assertEquals(mapOf(0 to "P", 1 to "R", 2 to "N", 3 to "D"), mock.decoder.signals["gear"]!!.map)
        assertEquals(0.8, mock.decoder.signals["turn_left"]!!.holdTrueS)
        assertEquals(listOf("N"), mock.interlock.allowedGears)
        assertTrue(mock.interlock.requireParkingBrake)
        assertTrue(mock.resolvePath(mock.decoder.dbc)!!.isFile)

        val vgate = ConfigLoader.load(Repo.file("config/vgate_icar_pro_2s.yaml"))
        assertEquals("hybrid", vgate.transport.elm.mode)
        assertEquals("rfcomm", vgate.transport.elm.link.type)
        assertEquals("1", vgate.transport.elm.link.channel)
        assertEquals(listOf("0C", "0D", "5A", "11", "05", "42"), vgate.transport.elm.poll.map { it.pid })
        assertEquals(20, vgate.transport.elm.poll.last().every)
        assertEquals(listOf("N"), vgate.interlock.allowedGears)
        assertTrue(vgate.interlock.requireParkingBrake)
        assertEquals(listOf("toyota_vios_obd"), vgate.interlock.manualConfirmVehicles)
        assertEquals(600.0, vgate.interlock.manualConfirmS)
        assertEquals(emptyList(), mock.interlock.manualConfirmVehicles)
        assertEquals(2000.0, vgate.logging.keepMb)

        ConfigLoader.load(Repo.file("config/re_capture.yaml"))
        assertEquals("socketcan", ConfigLoader.load(Repo.file("config/socketcan.yaml")).transport.type)
    }

    private fun bad(yaml: String, contains: String) {
        val e = assertFailsWith<ConfigError> { ConfigLoader.parse(yaml, ".") }
        assertTrue(contains in e.message!!, "'${e.message}' không chứa '$contains'")
    }

    @Test
    fun rejectsBadValuesWithClearMessage() {
        bad("transport:\n  elm:\n    monitor_ids: ['ZZ']\n", "không phải số hex")
        bad("transport:\n  elm:\n    poll:\n      - { pid: '99' }\n", "chưa có trong bảng PID")
        bad("transport:\n  elm:\n    poll:\n      - { pid: '49', calib: [15.0] }\n", "calib")
        bad("transport:\n  elm:\n    poll:\n      - { name: x, request: '22F01' }\n", "chẵn")
        bad("transport:\n  elm:\n    poll:\n      - { name: x, request: '22F010', header: '7E' }\n", "header")
        bad("interlock:\n  gear_fallback: operator\n", "key không hợp lệ")
        bad("interlock:\n  allowed_gears: ['X']\n", "allowed_gears")
        bad("publisher: [1, 2\n", "YAML sai cú pháp")
        bad("transport:\n  tipe: elm\n", "key không hợp lệ [tipe]")
        bad("interlock:\n  require_gear: 1\n", "true/false")
        bad("interlock:\n  manual_confirm_s: 0\n", "manual_confirm_s")
        bad("state:\n  stale_s: 0\n", "state.stale_s")
    }
}

/** Hợp đồng v1: bản Kotlin phải khớp docs/contract_v1.json — CÙNG file mà test Python kiểm tra. */
class ContractSyncTest {
    private val shared: JsonObject = JsonUtil.json.parseToJsonElement(Repo.file("docs/contract_v1.json").readText()).jsonObject

    private fun strings(key: String) = shared[key]!!.jsonArray.map { it.jsonPrimitive.content }

    private fun specs(key: String) = (shared[key] as JsonArray).map {
        val o = it.jsonObject
        Triple(o["name"]!!.jsonPrimitive.content, o["type"]!!.jsonPrimitive.content, o["unit"]!!.jsonPrimitive.content)
    }

    @Test
    fun kotlinContractMatchesSharedJson() {
        assertEquals(CONTRACT_VERSION, shared["version"]!!.jsonPrimitive.content.toInt())
        assertEquals(specs("core_signals"), Contract.CORE_SIGNALS.map { Triple(it.name, it.type.wire, it.unit) })
        assertEquals(specs("extra_signals"), Contract.EXTRA_SIGNALS.map { Triple(it.name, it.type.wire, it.unit) })
        assertEquals(strings("gear_values"), Contract.GEAR_VALUES)
        assertEquals(strings("turn_values"), Contract.TURN_VALUES)
        assertEquals(strings("events"), Contract.EVENT_NAMES)
        assertEquals(strings("interlock_reasons"), Contract.INTERLOCK_REASONS)
        assertEquals(strings("interlock_warnings"), Contract.INTERLOCK_WARNINGS)
        assertEquals(strings("commands"), Contract.COMMANDS)
    }

    @Test
    fun stateMessageHasExactlyTheContractKeys() {
        val store = VehicleStateStore(StateConfig(), SafetyInterlock(InterlockConfig()), "test")
        store.setLink(LinkStatus(LinkState.UP))
        store.apply(SignalUpdate("coolant_c", 88.0, Clock.epoch(), "can:3C0"))
        val snap = store.snapshot()
        assertEquals(strings("state_keys"), snap.keys.toList())
        assertEquals(Contract.CORE_NAMES.toSet() + "engine_running", (snap["valid"] as Map<*, *>).keys)
        val interlock = snap["interlock"] as Map<*, *>
        assertEquals(setOf("ok", "reasons", "warnings", "manual"), interlock.keys)
        assertEquals(setOf("can_confirm", "confirmed", "expires_in_s"), (interlock["manual"] as Map<*, *>).keys)
        assertEquals(mapOf("coolant_c" to 88.0), snap["extra"])
    }

    @Test
    fun coerceFollowsPythonRules() {
        assertEquals(true, Contract.coerce("brake_on", 1))
        assertEquals(false, Contract.coerce("brake_on", 0.4))
        assertEquals(true, Contract.coerce("brake_on", "ON"))
        assertEquals("UNKNOWN", Contract.coerce("gear", "x"))
        assertEquals("N", Contract.coerce("gear", "n"))
        assertEquals(1.235, Contract.coerce("steer_deg", 1.23456))
        assertEquals(null, Contract.coerce("steer_deg", Double.NaN))
        assertContentEquals(listOf("P", "R", "N", "D", "S", "L", "M", "UNKNOWN"), Contract.GEAR_VALUES)
    }
}
