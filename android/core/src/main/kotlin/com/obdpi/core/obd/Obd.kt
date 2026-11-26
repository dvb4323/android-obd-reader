package com.obdpi.core.obd

import com.obdpi.core.JsonUtil
import com.obdpi.core.toHex
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonObject
import java.util.Calendar

/** Định nghĩa 1 PID Mode 01 (bản Kotlin của src/obdpi/obd/pids.py). */
class PidDef(val pid: Int, val signal: String, val unit: String, val nbytes: Int, val desc: String, val decode: (ByteArray) -> Double)

object Pids {
    private fun pct(d: ByteArray) = Math.round((d[0].toInt() and 0xFF) * 100.0 / 255.0 * 100.0) / 100.0
    private fun u(d: ByteArray, i: Int) = d[i].toInt() and 0xFF

    val ALL: Map<Int, PidDef> = listOf(
        PidDef(0x04, "engine_load_pct", "%", 1, "Calculated engine load") { pct(it) },
        PidDef(0x05, "coolant_c", "°C", 1, "Engine coolant temperature") { u(it, 0) - 40.0 },
        PidDef(0x0C, "rpm", "rpm", 2, "Engine RPM") { ((u(it, 0) shl 8) or u(it, 1)) / 4.0 },
        PidDef(0x0D, "speed_kph", "km/h", 1, "Vehicle speed") { u(it, 0).toDouble() },
        PidDef(0x0F, "intake_c", "°C", 1, "Intake air temperature") { u(it, 0) - 40.0 },
        PidDef(0x11, "throttle_pct", "%", 1, "Absolute throttle position") { pct(it) },
        PidDef(0x42, "battery_v", "V", 2, "Control module voltage") { ((u(it, 0) shl 8) or u(it, 1)) / 1000.0 },
        PidDef(0x49, "accel_pedal_d_pct", "%", 1, "Accelerator pedal position D (raw, ~15% khi nhả)") { pct(it) },
        PidDef(0x4A, "accel_pedal_e_pct", "%", 1, "Accelerator pedal position E (raw)") { pct(it) },
        PidDef(0x5A, "accel_rel_pct", "%", 1, "Relative accelerator pedal position") { pct(it) },
    ).associateBy { it.pid }

    /** payload = toàn bộ dữ liệu ECU trả về, bắt đầu bằng 0x41 <pid> ... */
    fun decodeResponse(pid: Int, payload: ByteArray): Double {
        if (payload.size < 2 || (payload[0].toInt() and 0xFF) != 0x41 || (payload[1].toInt() and 0xFF) != pid) {
            throw IllegalArgumentException("Phản hồi không khớp PID %02X: %s".format(pid, payload.toHex()))
        }
        val d = ALL[pid] ?: throw IllegalArgumentException("PID %02X chưa có trong bảng".format(pid))
        val data = payload.copyOfRange(2, payload.size)
        if (data.size < d.nbytes) throw IllegalArgumentException("PID %02X cần %d byte, nhận %d".format(pid, d.nbytes, data.size))
        return d.decode(data)
    }

    /** Bitmap PID hỗ trợ (0100, 0120...): 41 <base> A B C D. Bit 7 của A = PID base+1 ... bit 0 của D = base+0x20. */
    fun decodeSupported(base: Int, payload: ByteArray): Set<Int> {
        if (payload.size < 6 || (payload[0].toInt() and 0xFF) != 0x41 || (payload[1].toInt() and 0xFF) != base) {
            throw IllegalArgumentException("Bitmap PID %02X không hợp lệ: %s".format(base, payload.toHex()))
        }
        var bits = 0L
        for (i in 2 until 6) bits = (bits shl 8) or (payload[i].toLong() and 0xFF)
        return (0 until 32).filter { bits and (1L shl (31 - it)) != 0L }.map { base + it + 1 }.toSet()
    }

    /** Quy giá trị raw về 0..100 theo [raw_khi_nhả, raw_khi_đạp_hết] (PID 0x49: nhả ~15%, đạp hết ~80%). */
    fun rescale(value: Double, calib: List<Double>?): Double {
        if (calib == null || calib.size != 2) return value
        val (lo, hi) = calib
        if (hi == lo) return value
        val v = ((value - lo) * 100.0 / (hi - lo)).coerceIn(0.0, 100.0)
        return Math.round(v * 100.0) / 100.0
    }
}

// --------------------------------------------------------------------------- DTC (Mode 03)

data class DtcInfo(val code: String, val title: String, val severity: String, val description: String) {
    fun toMap(): Map<String, String> = linkedMapOf("code" to code, "title" to title, "severity" to severity, "description" to description)
}

object Dtc {
    private const val LETTERS = "PCBU"

    fun decodePair(b0: Int, b1: Int): String =
        "${LETTERS[b0 shr 6]}${(b0 shr 4) and 0x3}${Integer.toHexString(b0 and 0xF).uppercase()}${"%02X".format(b1)}"

    /** payload: 43 [count nếu CAN] D1a D1b ...; bỏ cặp 0000 (đệm). */
    fun decode(payload: ByteArray, can: Boolean = true): List<String> {
        if (payload.isEmpty() || (payload[0].toInt() and 0xFF) != 0x43) {
            throw IllegalArgumentException("Không phải phản hồi Mode 03: ${payload.toHex()}")
        }
        val body = if (can && payload.size >= 2) payload.copyOfRange(2, payload.size) else payload.copyOfRange(1, payload.size)
        val codes = mutableListOf<String>()
        var i = 0
        while (i + 1 < body.size) {
            val b0 = body[i].toInt() and 0xFF
            val b1 = body[i + 1].toInt() and 0xFF
            i += 2
            if (b0 == 0 && b1 == 0) continue
            val code = decodePair(b0, b1)
            if (code !in codes) codes += code
        }
        return codes
    }
}

class DtcDatabase(private val entries: Map<String, Map<String, String>> = loadDefault()) {
    val size: Int get() = entries.size

    fun describe(code: String): DtcInfo {
        val e = entries[code] ?: return DtcInfo(code, "Unknown code", "UNKNOWN", "No description available.")
        return DtcInfo(code, e["title"] ?: "", e["severity"] ?: "UNKNOWN", e["description"] ?: "")
    }

    companion object {
        fun loadDefault(): Map<String, Map<String, String>> {
            val obj = Resources.json("dtc_p0xx_fr.json") ?: return emptyMap()
            return obj.mapValues { (_, v) ->
                (JsonUtil.fromJson(v) as? Map<*, *>)?.entries?.associate { it.key.toString() to it.value.toString() } ?: emptyMap()
            }
        }
    }
}

// --------------------------------------------------------------------------- VIN (Mode 09 PID 02)

object Vin {
    private const val YEAR_CODES = "ABCDEFGHJKLMNPRSTVWXY123456789" // 1980..2009, lặp lại mỗi 30 năm

    /** payload: 49 02 01 <17 byte ASCII>. Chấp nhận byte đệm. */
    fun extract(payload: ByteArray): String? {
        if (payload.size < 3 || (payload[0].toInt() and 0xFF) != 0x49 || (payload[1].toInt() and 0xFF) != 0x02) return null
        val chars = buildString {
            for (i in 3 until payload.size) {
                val b = payload[i].toInt() and 0xFF
                if (b in 0x30..0x5A && b.toChar().isLetterOrDigit()) append(b.toChar())
            }
        }
        return if (chars.length >= 17) chars.takeLast(17) else null
    }

    fun resolveModelYear(vin: String, currentYear: Int? = null): Int? {
        if (vin.length != 17) return null
        val idx = YEAR_CODES.indexOf(vin[9].uppercaseChar())
        if (idx < 0) return null
        var year = 1980 + idx
        val current = currentYear ?: Calendar.getInstance().get(Calendar.YEAR)
        while (year + 30 <= current + 1) year += 30
        return year
    }

    fun decode(vin: String): Map<String, Any?>? {
        if (vin.length != 17) return null
        val wmi = Resources.json("wmi.json")?.mapValues { JsonUtil.fromJson(it.value)?.toString() ?: "" } ?: emptyMap()
        val plants = Resources.json("plant_codes.json")?.mapValues { JsonUtil.fromJson(it.value)?.toString() ?: "" } ?: emptyMap()
        val year = resolveModelYear(vin)
        val result = linkedMapOf<String, Any?>(
            "vin" to vin,
            "wmi" to vin.substring(0, 3),
            "make" to (wmi[vin.substring(0, 4)] ?: wmi[vin.substring(0, 3)] ?: "Unknown"),
            "model_year" to year,
            "plant" to (plants[vin[10].toString()] ?: "Unknown"),
            "serial" to vin.substring(11),
            "model" to null,
            "engine" to null,
            "body_type" to null,
            "confidence" to 50,
        )
        val vds = vin.substring(3, 8)
        val patterns = Resources.jsonArray("kia_vds.json") ?: emptyList()
        for (p in patterns) {
            val m = p as? Map<*, *> ?: continue
            if (m["pattern"] != vds) continue
            val range = (m["yearRange"] as? String ?: "0-9999").split("-").mapNotNull { it.trim().toIntOrNull() }
            if (range.size != 2) continue
            if (year != null && year in range[0]..range[1]) {
                result["model"] = m["model"]
                result["engine"] = m["engine"]
                result["body_type"] = m["bodyType"]
                result["confidence"] = 90
                break
            }
        }
        return result
    }
}

/** Đọc file dữ liệu JSON đóng gói cùng thư viện (thư mục src/obdpi/data, dùng chung với bản Python). */
internal object Resources {
    fun text(name: String): String? =
        Resources::class.java.classLoader?.getResourceAsStream(name)?.use { it.readBytes().toString(Charsets.UTF_8) }

    fun json(name: String): JsonObject? = text(name)?.let {
        try {
            JsonUtil.json.parseToJsonElement(it).jsonObject
        } catch (_: Exception) {
            null
        }
    }

    fun jsonArray(name: String): List<Any?>? = text(name)?.let {
        try {
            JsonUtil.fromJson(JsonUtil.json.parseToJsonElement(it)) as? List<Any?>
        } catch (_: Exception) {
            null
        }
    }
}
