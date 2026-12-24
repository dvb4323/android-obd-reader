package com.obdpi.core

/**
 * Hợp đồng dữ liệu v1 giữa vehicle-gateway (lớp dưới) và driving-trainer UI (teammate).
 *
 * Bản Kotlin của src/obdpi/contract.py — HAI BẢN PHẢI GIỐNG NHAU. File docs/contract_v1.json là bản máy đọc
 * được; test của cả Python (tests/test_contract_sync.py) lẫn Kotlin (ContractSyncTest) đối chiếu với nó.
 * Đổi gì ở đây phải cập nhật docs/CONTRACT.md, và tăng CONTRACT_VERSION nếu phá vỡ tương thích.
 */
const val CONTRACT_VERSION = 1
const val GATEWAY_VERSION = "0.4.0"

enum class SignalType(val wire: String) { FLOAT("float"), BOOL("bool"), STR("str") }

data class SignalSpec(val name: String, val type: SignalType, val unit: String, val desc: String)

object Contract {
    val CORE_SIGNALS: List<SignalSpec> = listOf(
        SignalSpec("steer_deg", SignalType.FLOAT, "deg", "Góc vô-lăng. DƯƠNG = đánh lái sang TRÁI (ngược chiều kim đồng hồ, ISO 8855). 0 = thẳng."),
        SignalSpec("steer_rate_dps", SignalType.FLOAT, "deg/s", "Tốc độ đánh lái (từ CAN nếu có, nếu không thì tự tính từ steer_deg)."),
        SignalSpec("accel_pct", SignalType.FLOAT, "%", "Bàn đạp ga 0..100 (0 = nhả hoàn toàn)."),
        SignalSpec("brake_on", SignalType.BOOL, "", "Công tắc phanh (đạp phanh = true)."),
        SignalSpec("brake_pct", SignalType.FLOAT, "%", "Mức đạp phanh 0..100 hoặc áp suất quy đổi; null nếu xe không cung cấp."),
        SignalSpec("gear", SignalType.STR, "", "Vị trí cần số (xe số tự động): P | R | N | D | S | L | M | UNKNOWN."),
        SignalSpec("rpm", SignalType.FLOAT, "rpm", "Vòng tua động cơ."),
        SignalSpec("speed_kph", SignalType.FLOAT, "km/h", "Tốc độ xe."),
        SignalSpec("parking_brake", SignalType.BOOL, "", "Phanh tay (true = đang kéo)."),
        SignalSpec("turn_signal", SignalType.STR, "", "Xi-nhan: OFF | LEFT | RIGHT | HAZARD | UNKNOWN (đã lọc nhấp nháy)."),
        SignalSpec("seatbelt_on", SignalType.BOOL, "", "Dây an toàn ghế lái đã cài (true = đã cài)."),
        SignalSpec("door_open", SignalType.BOOL, "", "Có cửa đang mở."),
    )

    val EXTRA_SIGNALS: List<SignalSpec> = listOf(
        SignalSpec("turn_left", SignalType.BOOL, "", "Đèn/công tắc xi-nhan trái (đầu vào để suy ra turn_signal)."),
        SignalSpec("turn_right", SignalType.BOOL, "", "Đèn/công tắc xi-nhan phải (đầu vào để suy ra turn_signal)."),
        SignalSpec("coolant_c", SignalType.FLOAT, "°C", "Nhiệt độ nước làm mát."),
        SignalSpec("intake_c", SignalType.FLOAT, "°C", "Nhiệt độ khí nạp."),
        SignalSpec("throttle_pct", SignalType.FLOAT, "%", "Vị trí bướm ga."),
        SignalSpec("battery_v", SignalType.FLOAT, "V", "Điện áp module điều khiển."),
        SignalSpec("engine_load_pct", SignalType.FLOAT, "%", "Tải động cơ."),
        SignalSpec("accel_pedal_d_pct", SignalType.FLOAT, "%", "PID 0x49 raw."),
        SignalSpec("accel_pedal_e_pct", SignalType.FLOAT, "%", "PID 0x4A raw."),
        SignalSpec("accel_rel_pct", SignalType.FLOAT, "%", "PID 0x5A."),
    )

    val SPECS: Map<String, SignalSpec> = (CORE_SIGNALS + EXTRA_SIGNALS).associateBy { it.name }
    val CORE_NAMES: List<String> = CORE_SIGNALS.map { it.name }

    val GEAR_VALUES = listOf("P", "R", "N", "D", "S", "L", "M", "UNKNOWN")
    val TURN_VALUES = listOf("OFF", "LEFT", "RIGHT", "HAZARD", "UNKNOWN")
    val ENUM_VALUES: Map<String, List<String>> = mapOf("gear" to GEAR_VALUES, "turn_signal" to TURN_VALUES)

    val EVENT_NAMES = listOf(
        "gear_changed",          // {"from": "N", "to": "D"}
        "brake_pressed",
        "brake_released",
        "interlock_changed",     // {"ok": bool, "reasons": [...]}
        "link_changed",          // {"state": "up|no_data|connecting|down", "detail": "..."}
        "vehicle_info",          // {"vehicle": {...}}
        "turn_signal_changed",   // {"from": "OFF", "to": "LEFT"}
        "parking_brake_changed", // {"to": true}
        "seatbelt_changed",      // {"to": true}
        "door_changed",          // {"to": false}
    )

    val INTERLOCK_REASONS = listOf(
        "link_down",
        "gear_unknown",
        "gear_not_allowed:<G>",
        "speed_unknown",
        "vehicle_moving",
        "rpm_unknown",
        "engine_off",
        "parking_brake_unknown",
        "parking_brake_off",
        "settling",
    )

    val INTERLOCK_WARNINGS = listOf("rpm_high")

    val COMMANDS = listOf("ping", "get_status", "get_vehicle_info", "mark", "confirm_manual", "sim_set", "sim_reset")

    private val TRUE_STRINGS = setOf("1", "true", "on", "yes")

    /** Ép kiểu theo hợp đồng. Tín hiệu lạ (ví dụ UDS tuỳ biến) giữ nguyên giá trị (số thực làm tròn 3 chữ số). */
    fun coerce(name: String, value: Any?): Any? {
        if (value == null) return null
        val spec = SPECS[name] ?: return when (value) {
            is Double -> round3(value)
            is Float -> round3(value.toDouble())
            else -> value
        }
        return when (spec.type) {
            SignalType.BOOL -> when (value) {
                is Boolean -> value
                is String -> value.trim().lowercase() in TRUE_STRINGS
                is Number -> value.toDouble().let { if (it.isFinite()) Math.rint(it) != 0.0 else null }
                else -> null
            }
            SignalType.STR -> {
                val s = value.toString().uppercase()
                val allowed = ENUM_VALUES[name]
                if (allowed != null && s !in allowed) "UNKNOWN" else s
            }
            SignalType.FLOAT -> when (value) {
                is Number -> round3(value.toDouble())
                is Boolean -> if (value) 1.0 else 0.0
                is String -> value.trim().toDoubleOrNull()?.let { round3(it) }
                else -> null
            }
        }
    }

    /** Làm tròn 3 chữ số thập phân; NaN/Infinity -> null (JSON không biểu diễn được). */
    fun round3(v: Double): Double? {
        if (!v.isFinite()) return null
        if (kotlin.math.abs(v) > 1e12) return v
        return Math.round(v * 1000.0) / 1000.0
    }
}
