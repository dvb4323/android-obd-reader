package com.obdpi.client

import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.doubleOrNull
import kotlinx.serialization.json.longOrNull

/**
 * Kiểu dữ liệu của hợp đồng v1 (docs/CONTRACT.md) phía UI. Mọi bản tin giữ nguyên [raw] để UI đọc được
 * key mới mà SDK chưa biết (server có thể thêm key — UI phải bỏ qua key lạ).
 */
enum class ConnectionState { DISCONNECTED, CONNECTING, CONNECTED }

data class LinkInfo(val type: String?, val state: String?, val detail: String?) {
    val isUp: Boolean get() = state == "up"
}

/**
 * Mục người hướng dẫn xác nhận tay khi xe không báo ("gear" = đang ở số N, "parking_brake" = đã kéo phanh tay).
 * Gửi bằng `request("confirm_manual", mapOf("item" to "gear", "on" to true))`; gateway tự hủy khi xe đổi trạng thái.
 */
data class ManualInfo(
    /** Các mục đang được phép xác nhận hoặc rút lại. Trống = xe này không dùng, hoặc điều kiện tự động chưa đạt. */
    val canConfirm: List<String> = emptyList(),
    val confirmed: List<String> = emptyList(),
    val expiresInS: Long? = null,
)

data class InterlockInfo(
    val ok: Boolean,
    val reasons: List<String>,
    val warnings: List<String>,
    val manual: ManualInfo = ManualInfo(),
)

/** Một bản tin `state` (30 Hz). Giá trị null = chưa từng nhận / xe chưa map tín hiệu đó. */
class VehicleSnapshot(val raw: JsonObject, val receivedAtMs: Long) {
    val seq: Long = raw.long("seq") ?: 0
    val ts: Double = raw.double("ts") ?: 0.0

    /** Góc vô-lăng (độ). DƯƠNG = đánh lái sang TRÁI. */
    val steerDeg: Double? = raw.double("steer_deg")
    val steerRateDps: Double? = raw.double("steer_rate_dps")
    val accelPct: Double? = raw.double("accel_pct")
    val brakeOn: Boolean? = raw.bool("brake_on")
    val brakePct: Double? = raw.double("brake_pct")

    /** P R N D S L M UNKNOWN */
    val gear: String? = raw.str("gear")
    val rpm: Double? = raw.double("rpm")
    val speedKph: Double? = raw.double("speed_kph")
    val parkingBrake: Boolean? = raw.bool("parking_brake")

    /** OFF LEFT RIGHT HAZARD UNKNOWN (đã lọc nhấp nháy) */
    val turnSignal: String? = raw.str("turn_signal")
    val seatbeltOn: Boolean? = raw.bool("seatbelt_on")
    val doorOpen: Boolean? = raw.bool("door_open")
    val engineRunning: Boolean? = raw.bool("engine_running")

    val valid: Map<String, Boolean> = raw.obj("valid")?.mapValues { (it.value as? JsonPrimitive)?.booleanOrNull == true } ?: emptyMap()
    val extra: Map<String, JsonElement> = raw.obj("extra") ?: emptyMap()
    val extraValid: Map<String, Boolean> =
        raw.obj("extra_valid")?.mapValues { (it.value as? JsonPrimitive)?.booleanOrNull == true } ?: emptyMap()
    val link: LinkInfo = raw.obj("link").let { LinkInfo(it?.str("type"), it?.str("state"), it?.str("detail")) }
    val interlock: InterlockInfo = raw.obj("interlock").let {
        InterlockInfo(it?.bool("ok") == true, it?.strList("reasons") ?: emptyList(), it?.strList("warnings") ?: emptyList(),
            it?.obj("manual").let { m ->
                ManualInfo(m?.strList("can_confirm") ?: emptyList(), m?.strList("confirmed") ?: emptyList(), m?.long("expires_in_s"))
            })
    }

    /** QUY TẮC 1 của hợp đồng: kiểm tra valid trước khi dùng giá trị. */
    fun isValid(name: String): Boolean = valid[name] == true || extraValid[name] == true

    /** QUY TẮC 2: interlock.ok == false -> dừng thử thách ngay. */
    val interlockOk: Boolean get() = interlock.ok

    fun extraDouble(name: String): Double? = (extra[name] as? JsonPrimitive)?.doubleOrNull

    override fun toString(): String =
        "VehicleSnapshot(seq=$seq steer=$steerDeg brake=$brakeOn gear=$gear rpm=$rpm speed=$speedKph interlock=${interlock.ok} ${interlock.reasons})"
}

/** Bản tin `event` (gear_changed, brake_pressed, interlock_changed, ...). */
class VehicleEvent(val name: String, val ts: Double, val raw: JsonObject) {
    fun str(key: String): String? = raw.str(key)
    fun bool(key: String): Boolean? = raw.bool(key)
    val from: String? get() = raw.str("from")
    val to: String? get() = raw.str("to")
    override fun toString(): String = "VehicleEvent($name ${raw.filterKeys { it !in setOf("v", "type", "name", "ts") }})"
}

/** Trả lời của lệnh (get_status, mark, sim_set...). */
class Reply(val cmd: String?, val id: String?, val ok: Boolean, val error: String?, val raw: JsonObject) {
    fun obj(key: String): JsonObject? = raw.obj(key)
    override fun toString(): String = if (ok) "Reply($cmd ok)" else "Reply($cmd error=$error)"
}

/** Bản tin `hello` (ngay khi kết nối): server hỗ trợ tín hiệu / event nào. */
class Hello(val raw: JsonObject) {
    val server: String? = raw.str("server")
    val version: String? = raw.str("version")
    val platform: String? = raw.str("platform")
    val rateHz: Double? = raw.double("rate_hz")
    val signals: List<String> = raw.strList("signals")
    val events: List<String> = raw.strList("events")
}

// --------------------------------------------------------------------------- JSON helpers

internal fun JsonObject.prim(key: String): JsonPrimitive? = (this[key] as? JsonPrimitive)?.takeIf { it !is JsonNull }
internal fun JsonObject.double(key: String): Double? = prim(key)?.takeIf { !it.isString }?.doubleOrNull
internal fun JsonObject.long(key: String): Long? = prim(key)?.longOrNull
internal fun JsonObject.bool(key: String): Boolean? = prim(key)?.takeIf { !it.isString }?.booleanOrNull
internal fun JsonObject.str(key: String): String? = prim(key)?.contentOrNull
internal fun JsonObject.obj(key: String): JsonObject? = this[key] as? JsonObject
internal fun JsonObject.strList(key: String): List<String> =
    (this[key] as? JsonArray)?.mapNotNull { (it as? JsonPrimitive)?.contentOrNull } ?: emptyList()

/** Giá trị Kotlin (Map/List/Number/String/Boolean/null) -> JsonElement, cho tham số của lệnh. */
fun toJsonElement(value: Any?): JsonElement = when (value) {
    null -> JsonNull
    is JsonElement -> value
    is String -> JsonPrimitive(value)
    is Boolean -> JsonPrimitive(value)
    is Number -> JsonPrimitive(value)
    is Map<*, *> -> JsonObject(value.entries.associate { it.key.toString() to toJsonElement(it.value) })
    is Iterable<*> -> JsonArray(value.map { toJsonElement(it) })
    else -> JsonPrimitive(value.toString())
}
