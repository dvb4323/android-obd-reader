package com.obdpi.core

import com.obdpi.core.config.ConfigError
import com.obdpi.core.config.SignalMapConfig
import com.obdpi.core.dbc.DbcDatabase
import com.obdpi.core.dbc.DbcError
import com.obdpi.core.dbc.DbcMessage
import java.io.File

/**
 * CAN frame -> tín hiệu chuẩn, dựa trên DBC + bảng ánh xạ trong config (bản Kotlin của src/obdpi/decoder.py).
 *
 * Tách "DBC" (bit/byte của xe, kết quả reverse-engineer) khỏi "mapping" (tên chuẩn của hợp đồng)
 * => đổi xe chỉ cần đổi DBC + mapping, UI của teammate không phải sửa gì.
 */
class CanDecoder(val dbcFile: File, mappings: Map<String, SignalMapConfig>) {
    val db: DbcDatabase = try {
        if (!dbcFile.isFile) throw ConfigError("Không tìm thấy DBC: $dbcFile")
        DbcDatabase.load(dbcFile)
    } catch (e: DbcError) {
        throw ConfigError("DBC ${dbcFile.name} lỗi cú pháp: ${e.message}")
    }

    private class Route(val message: DbcMessage, val maps: MutableList<Pair<String, SignalMapConfig>>)

    private val byId = LinkedHashMap<Int, Route>()
    private val lastTrue = HashMap<String, Double>() // canonical -> ts lần cuối true (hold_true_s)

    var decodeErrors = 0
        private set
    val dlcMismatch = LinkedHashMap<Int, Pair<Int, Int>>() // id -> (DLC nhận, DLC trong DBC)

    init {
        val names = db.messages.map { it.name }
        for ((canonical, m) in mappings) {
            val msg = db.message(m.message)
                ?: throw ConfigError("decoder.signals.$canonical: DBC ${dbcFile.name} không có message '${m.message}' (có: $names)")
            val sig = msg.signal(m.signal) ?: throw ConfigError(
                "decoder.signals.$canonical: message ${m.message} không có signal '${m.signal}' (có: ${msg.signals.map { it.name }})",
            )
            if (sig.valueType != 0) throw ConfigError("decoder.signals.$canonical: tín hiệu float (SIG_VALTYPE_) chưa được hỗ trợ")
            byId.getOrPut(msg.frameId) { Route(msg, mutableListOf()) }.maps += canonical to m
        }
        Log.i(TAG, "Decoder: ${mappings.size} tín hiệu từ ${byId.size} message (${dbcFile.name})")
    }

    /** Các CAN ID cần nghe — dùng để cấu hình filter trên adapter (giảm tải Bluetooth). */
    val wantedIds: List<Int> get() = byId.keys.sorted()

    fun decode(frame: CanFrame): List<SignalUpdate> {
        val route = byId[frame.arbId] ?: return emptyList()
        val msg = route.message
        if (frame.data.size < msg.length) {
            decodeErrors++
            if (frame.arbId !in dlcMismatch) {
                dlcMismatch[frame.arbId] = frame.data.size to msg.length
                Log.w(TAG, "ID ${frame.idHex()}: frame có ${frame.data.size} byte nhưng DBC (${msg.name}) khai báo ${msg.length} byte -> bỏ qua")
            }
            return emptyList()
        }
        // Frame thiếu byte so với DBC bị loại (không decode một phần) -> tránh giá trị "nhảy" giả trên UI.
        val values = msg.decode(frame.data) ?: run {
            decodeErrors++
            return emptyList()
        }
        val source = "can:${frame.idHex()}"
        val out = ArrayList<SignalUpdate>(route.maps.size)
        for ((canonical, m) in route.maps) {
            val raw = values[m.signal] ?: continue
            var value = transform(canonical, m, raw)
            val hold = m.holdTrueS
            if (hold != null && hold > 0 && value is Boolean) value = hold(canonical, value, frame.ts, hold)
            out += SignalUpdate(canonical, value, frame.ts, source)
        }
        return out
    }

    /** Đèn xi-nhan nhấp nháy ~1,5 Hz -> giữ true thêm holdS sau lần sáng cuối = "đang bật xi-nhan". */
    private fun hold(canonical: String, value: Boolean, ts: Double, holdS: Double): Boolean {
        if (value) {
            lastTrue[canonical] = ts
            return true
        }
        val last = lastTrue[canonical] ?: return false
        return ts - last in 0.0..<holdS
    }

    companion object {
        private const val TAG = "decoder"

        fun transform(canonical: String, m: SignalMapConfig, raw: Double): Any? {
            m.map?.let { return it[raw.toInt()] ?: "UNKNOWN" }
            var v = raw * m.scale + m.offset
            if (m.invert) v = -v
            m.threshold?.let { return v >= it }
            return Contract.coerce(canonical, v)
        }
    }
}
