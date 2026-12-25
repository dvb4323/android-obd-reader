package com.obdpi.core

/**
 * Các kiểu dữ liệu đi qua pipeline (bản Kotlin của src/obdpi/models.py).
 *
 * Transport chạy ở thread riêng và chỉ phát ra 4 loại [GatewayEvent] qua [Sink]. Toàn bộ xử lý phía sau
 * (decode, state, interlock, log, publish) chạy trên MỘT thread "engine" của [Gateway] -> không cần lock.
 */
sealed interface GatewayEvent

fun interface Sink {
    fun accept(event: GatewayEvent)
}

/** Một CAN frame cổ điển (tối đa 8 byte). `ts` = epoch giây lúc host nhận được. */
class CanFrame(
    val ts: Double,
    val arbId: Int,
    val data: ByteArray,
    val extended: Boolean = false,
) : GatewayEvent {
    fun idHex(): String = if (extended) hex(arbId, 8) else hex(arbId, 3)

    /** Định dạng `candump -l` (can-utils) — đọc được bằng SavvyCAN, cantools, python-can và `obdpi analyze`. */
    fun toCandump(channel: String = "can0"): String {
        val sb = StringBuilder(40 + data.size * 2)
        sb.append('(')
        appendTimestamp(sb, ts)
        sb.append(") ").append(channel).append(' ').append(idHex()).append('#')
        for (b in data) appendHexByte(sb, b.toInt() and 0xFF)
        return sb.toString()
    }

    fun withTs(newTs: Double) = CanFrame(newTs, arbId, data, extended)

    override fun equals(other: Any?): Boolean =
        other is CanFrame && other.arbId == arbId && other.extended == extended &&
            other.data.contentEquals(data) && other.ts == ts

    override fun hashCode(): Int = (arbId * 31 + data.contentHashCode()) * 31 + extended.hashCode()

    override fun toString(): String = "CanFrame(${idHex()}#${data.toHex()} @ $ts)"

    companion object {
        /**
         * Đọc 1 dòng log có timestamp. Hỗ trợ 2 định dạng của can-utils:
         *  - `candump -l`:  `(1700000000.123456) can0 123#1122`
         *  - `candump -ta`: `(1700000000.123456)  can0  123   [2]  11 22`
         * Dòng không có timestamp, CAN FD, dòng hỏng -> null.
         */
        fun fromCandump(line: String): CanFrame? {
            val s = line.trim()
            if (s.isEmpty() || s.startsWith("#")) return null
            val parts = s.split(WHITESPACE)
            if (parts.size < 3 || !parts[0].startsWith("(")) return null
            val ts = parts[0].trim('(', ')').toDoubleOrNull() ?: return null
            val token = parts[2]
            val hashPos = token.indexOf('#')
            val ident: String
            val data: ByteArray
            if (hashPos >= 0) {
                ident = token.substring(0, hashPos)
                var payload = token.substring(hashPos + 1)
                if (payload.startsWith("#")) return null // CAN FD ("##")
                if (payload.uppercase().startsWith("R")) payload = "" // remote frame
                data = parseHex(payload) ?: return null
            } else if (parts.size >= 4 && parts[3].startsWith("[") && parts[3].endsWith("]")) {
                ident = token
                val dlc = parts[3].substring(1, parts[3].length - 1).toIntOrNull() ?: return null
                val tokens = parts.drop(4).take(dlc)
                if (tokens.size != dlc || tokens.any { it.length != 2 }) return null
                data = parseHex(tokens.joinToString("")) ?: return null
            } else {
                return null
            }
            if (ident.isEmpty() || ident.length > 8 || data.size > 8) return null
            val id = ident.toLongOrNull(16) ?: return null
            if (id > 0x1FFFFFFF) return null
            return CanFrame(ts, id.toInt(), data, extended = ident.length > 3)
        }

        private val WHITESPACE = Regex("\\s+")
    }
}

/** Một giá trị tín hiệu đã giải mã, theo tên chuẩn của hợp đồng (docs/CONTRACT.md). */
class SignalUpdate(
    val name: String,
    val value: Any?,
    val ts: Double,
    val source: String = "", // "can:0C0", "pid:0C", "uds:7E0:22F010", "derived", "sim"
    /** Nguồn biết chu kỳ cập nhật của nó (PID `every: 20`) -> tuổi tối đa trước khi coi là cũ. */
    var maxAge: Double? = null,
) : GatewayEvent {
    override fun toString(): String = "SignalUpdate($name=$value from $source)"
}

enum class LinkState(val wire: String) {
    CONNECTING("connecting"),
    UP("up"),            // adapter đã kết nối và dữ liệu đang chạy
    NO_DATA("no_data"),  // adapter đã kết nối nhưng bus im lặng (xe tắt, filter sai...)
    DOWN("down"),
}

data class LinkStatus(val state: LinkState, val detail: String = "", val ts: Double = Clock.epoch()) : GatewayEvent

/** Thông tin đọc một lần lúc kết nối: VIN, DTC, adapter, protocol. */
data class VehicleInfo(
    val adapter: Map<String, String> = emptyMap(),
    val protocol: String? = null,
    val vin: String? = null,
    val vinDecoded: Map<String, Any?>? = null,
    val dtcs: List<Map<String, String>> = emptyList(),
    val supportedPids: List<String> = emptyList(),
    val ts: Double = Clock.epoch(),
    // kết quả vân tay {probeKey: hex dữ liệu | "-"} — chỉ dùng nội bộ để tự nhận xe, KHÔNG gửi cho UI (không trong toMap)
    val fingerprint: Map<String, String> = emptyMap(),
) : GatewayEvent {
    fun toMap(): Map<String, Any?> = linkedMapOf(
        "adapter" to adapter,
        "protocol" to protocol,
        "vin" to vin,
        "vin_decoded" to vinDecoded,
        "dtcs" to dtcs,
        "supported_pids" to supportedPids,
        "ts" to ts,
    )
}

// --------------------------------------------------------------------------- hex helpers

private const val HEX_DIGITS = "0123456789ABCDEF"

internal fun appendHexByte(sb: StringBuilder, v: Int) {
    sb.append(HEX_DIGITS[(v ushr 4) and 0xF]).append(HEX_DIGITS[v and 0xF])
}

fun ByteArray.toHex(): String {
    val sb = StringBuilder(size * 2)
    for (b in this) appendHexByte(sb, b.toInt() and 0xFF)
    return sb.toString()
}

fun hex(value: Int, width: Int): String {
    val s = Integer.toHexString(value).uppercase()
    return if (s.length >= width) s else "0".repeat(width - s.length) + s
}

/** "1A2b" -> [0x1A, 0x2B]; null nếu không phải hex hoặc độ dài lẻ. */
fun parseHex(s: String): ByteArray? {
    if (s.length % 2 != 0) return null
    val out = ByteArray(s.length / 2)
    for (i in out.indices) {
        val hi = Character.digit(s[2 * i], 16)
        val lo = Character.digit(s[2 * i + 1], 16)
        if (hi < 0 || lo < 0) return null
        out[i] = ((hi shl 4) or lo).toByte()
    }
    return out
}

/** Timestamp dạng 1700000000.123456 (6 chữ số thập phân) mà không dùng String.format (chậm). */
internal fun appendTimestamp(sb: StringBuilder, ts: Double) {
    var sec = kotlin.math.floor(ts).toLong()
    var micros = Math.round((ts - sec) * 1_000_000.0)
    if (micros >= 1_000_000) {
        sec += 1
        micros -= 1_000_000
    }
    sb.append(sec).append('.')
    val m = micros.toString()
    for (i in m.length until 6) sb.append('0')
    sb.append(m)
}
