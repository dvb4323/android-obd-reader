package com.obdpi.core

import com.obdpi.core.config.InterlockConfig

data class InterlockResult(val ok: Boolean, val reasons: List<String>, val warnings: List<String>) {
    fun toMap(): Map<String, Any?> = linkedMapOf("ok" to ok, "reasons" to reasons, "warnings" to warnings)
}

/**
 * Khóa an toàn (bản Kotlin của src/obdpi/interlock.py): chỉ cho chạy thử thách khi xe NỔ MÁY, ĐỨNG YÊN,
 * cần số ở N (xe số tự động — đề tài yêu cầu "về số N").
 *
 * Nguyên tắc:
 *  - Thiếu dữ liệu = KHÔNG an toàn (fail-safe). UI phải dừng thử thách ngay khi interlock.ok = false.
 *  - Fail nhanh, phục hồi chậm: một điều kiện hỏng -> ok=false NGAY; chỉ ok=true trở lại khi mọi điều kiện đạt
 *    liên tục `recover_s` giây (lý do "settling") -> không nhấp nháy dừng/chạy khi Bluetooth chập chờn.
 *  - Xe số tự động ở N KHÔNG có chốt cơ khí như P -> xe có thể trôi trên dốc. Config xe thật nên bật
 *    `require_parking_brake` (khi đã đọc được phanh tay trên CAN).
 */
class SafetyInterlock(val cfg: InterlockConfig, private val clock: () -> Double = Clock::monotonic) {
    val allowed: Set<String> = cfg.allowedGears.map { it.uppercase() }.toSet()
    private var okSince: Double? = null

    fun evaluate(snap: Map<String, Any?>): InterlockResult {
        val c = cfg
        val valid = snap["valid"] as? Map<*, *> ?: emptyMap<Any, Any>()
        fun isValid(name: String) = valid[name] == true
        val reasons = mutableListOf<String>()
        val warnings = mutableListOf<String>()

        val linkState = (snap["link"] as? Map<*, *>)?.get("state")
        if (c.requireLink && linkState != LinkState.UP.wire) reasons += "link_down"

        if (c.requireGear) {
            val gear = snap["gear"] as? String
            if (isValid("gear") && gear != null && gear != "UNKNOWN") {
                if (gear !in allowed) reasons += "gear_not_allowed:$gear"
            } else {
                reasons += "gear_unknown"
            }
        }

        if (c.requireSpeed) {
            val speed = (snap["speed_kph"] as? Number)?.toDouble()
            if (!isValid("speed_kph") || speed == null) {
                reasons += "speed_unknown"
            } else if (speed > c.maxSpeedKph) {
                reasons += "vehicle_moving"
            }
        }

        if (c.requireEngineRunning) {
            when (snap["engine_running"]) {
                null -> reasons += "rpm_unknown"
                false -> reasons += "engine_off"
            }
        }

        if (c.requireParkingBrake) {
            val pb = snap["parking_brake"] as? Boolean
            if (!isValid("parking_brake") || pb == null) {
                reasons += "parking_brake_unknown"
            } else if (!pb) {
                reasons += "parking_brake_off"
            }
        }

        val rpm = (snap["rpm"] as? Number)?.toDouble()
        if (isValid("rpm") && rpm != null && rpm > c.warnRpm) warnings += "rpm_high"

        val now = clock()
        if (reasons.isNotEmpty()) {
            okSince = null
            return InterlockResult(false, reasons, warnings)
        }
        val since = okSince ?: now.also { okSince = it }
        if (now - since < c.recoverS) return InterlockResult(false, listOf("settling"), warnings)
        return InterlockResult(true, emptyList(), warnings)
    }

    fun status(): Map<String, Any?> = linkedMapOf(
        "allowed_gears" to allowed.sorted(),
        "require_parking_brake" to cfg.requireParkingBrake,
        "max_speed_kph" to cfg.maxSpeedKph,
        "recover_s" to cfg.recoverS,
    )
}
