package com.obdpi.core

import com.obdpi.core.config.InterlockConfig
import kotlin.math.ceil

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
 *  - Xác nhận tay (`manual_confirm_vehicles`): xe không báo N / phanh tay thì NGƯỜI HƯỚNG DẪN xác nhận từng mục. Chỉ
 *    nhận và chỉ giữ khi xe tự chứng minh được phần còn lại: có kết nối, nổ máy, đứng yên, không ở D/R (`in_drive`).
 *    Mất một điều kiện, hoặc quá `manual_confirm_s` -> hủy NGAY. Không bao giờ ghi đè dữ liệu xe có báo.
 */
class SafetyInterlock(
    val cfg: InterlockConfig,
    private val clock: () -> Double = Clock::monotonic,
    vehicleId: String = "",
) {
    val allowed: Set<String> = cfg.allowedGears.map { it.uppercase() }.toSet()
    private var okSince: Double? = null
    private val manualEnabled = vehicleId in cfg.manualConfirmVehicles
    private var confirmable: List<String> = emptyList()
    private val confirmed = LinkedHashMap<String, Double>()

    /** Không phụ thuộc các cờ require_*: xác nhận tay luôn cần đủ bằng chứng tự động. */
    private fun updateManual(snap: Map<String, Any?>, unknown: List<String>, inDrive: Boolean?, now: Double) {
        val speed = (snap["speed_kph"] as? Number)?.toDouble()
        val atRest = (snap["link"] as? Map<*, *>)?.get("state") == LinkState.UP.wire && snap["engine_running"] == true &&
            (snap["valid"] as? Map<*, *>)?.get("speed_kph") == true && speed != null && speed <= cfg.maxSpeedKph &&
            inDrive == false
        confirmable = if (manualEnabled && atRest) unknown else emptyList()
        val it = confirmed.entries.iterator()
        while (it.hasNext()) {
            val (item, at) = it.next()
            if (item in confirmable && now - at < cfg.manualConfirmS) continue
            it.remove()
            Log.i(TAG, "Hủy xác nhận tay $item: ${if (item in confirmable) "hết hạn" else "điều kiện xe đã thay đổi"}")
        }
    }

    /** Người hướng dẫn xác nhận (on=true) hoặc rút lại (on=false) một mục. Xét theo lần evaluate() gần nhất. */
    fun confirm(item: String?, on: Boolean?): Map<String, Any?> {
        require(item in MANUAL_ITEMS && on != null) { "confirm_manual cần item trong $MANUAL_ITEMS và on = true/false" }
        if (!on) {
            if (confirmed.remove(item) != null) Log.i(TAG, "Rút xác nhận tay $item")
        } else {
            require(item in confirmable) {
                "Chưa xác nhận tay được $item: xe phải thuộc danh sách cho phép, không tự báo mục này, " +
                    "đang nổ máy, đứng yên và không ở D/R"
            }
            confirmed[item!!] = clock()
            Log.i(TAG, "Người hướng dẫn xác nhận $item")
        }
        return manual()
    }

    /** `interlock.manual` trong bản tin state. */
    fun manual(): Map<String, Any?> {
        val now = clock()
        return linkedMapOf(
            "can_confirm" to confirmable,
            "confirmed" to MANUAL_ITEMS.filter { it in confirmed },
            "expires_in_s" to confirmed.values.minOrNull()
                ?.let { ceil(cfg.manualConfirmS - (now - it)).toLong().coerceAtLeast(0) },
        )
    }

    fun evaluate(snap: Map<String, Any?>): InterlockResult {
        val c = cfg
        val valid = snap["valid"] as? Map<*, *> ?: emptyMap<Any, Any>()
        fun isValid(name: String) = valid[name] == true
        val reasons = mutableListOf<String>()
        val warnings = mutableListOf<String>()
        val now = clock()

        val gear = snap["gear"] as? String
        val gearKnown = isValid("gear") && gear != null && gear != "UNKNOWN"
        val parking = (snap["parking_brake"] as? Boolean)?.takeIf { isValid("parking_brake") }
        val inDrive = ((snap["extra"] as? Map<*, *>)?.get("in_drive") as? Boolean)
            ?.takeIf { (snap["extra_valid"] as? Map<*, *>)?.get("in_drive") == true }
        val unknown = buildList {
            if (c.requireGear && !gearKnown) add("gear")
            if (c.requireParkingBrake && parking == null) add("parking_brake")
        }
        updateManual(snap, unknown, inDrive, now)

        val linkState = (snap["link"] as? Map<*, *>)?.get("state")
        if (c.requireLink && linkState != LinkState.UP.wire) reasons += "link_down"

        if (c.requireGear) {
            if (gearKnown) {
                if (gear !in allowed) reasons += "gear_not_allowed:$gear"
            } else if (inDrive == true) {
                reasons += "gear_not_allowed:D/R"
            } else if ("gear" !in confirmed) {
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
            if (parking == null) {
                if ("parking_brake" !in confirmed) reasons += "parking_brake_unknown"
            } else if (!parking) {
                reasons += "parking_brake_off"
            }
        }

        val rpm = (snap["rpm"] as? Number)?.toDouble()
        if (isValid("rpm") && rpm != null && rpm > c.warnRpm) warnings += "rpm_high"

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

    companion object {
        private const val TAG = "interlock"
        val MANUAL_ITEMS = listOf("gear", "parking_brake")
    }
}
