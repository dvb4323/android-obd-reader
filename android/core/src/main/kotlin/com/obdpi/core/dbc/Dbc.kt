package com.obdpi.core.dbc

import java.io.File
import kotlin.math.min

/**
 * Đọc file DBC (định dạng Vector, cùng file với cantools của bản Python) và giải mã / mã hoá tín hiệu.
 *
 * Hỗ trợ: BO_ (ID 11-bit và 29-bit — bit 31 của ID), SG_ Intel (@1) và Motorola (@0), có dấu / không dấu,
 * factor/offset, multiplex đơn giản (M / mN), VAL_ (bảng giá trị), CM_ nhiều dòng. Frame CAN cổ điển ≤ 8 byte.
 * Không hỗ trợ: tín hiệu float (SIG_VALTYPE_), CAN FD (> 8 byte) — báo lỗi rõ ràng khi được map tới.
 */
class DbcError(message: String) : IllegalArgumentException(message)

class DbcSignal(
    val name: String,
    val startBit: Int,
    val length: Int,
    val littleEndian: Boolean,
    val signed: Boolean,
    val factor: Double,
    val offset: Double,
    val minimum: Double,
    val maximum: Double,
    val unit: String,
    val isMultiplexer: Boolean = false,
    val multiplexValue: Int? = null,
) {
    /** 0 = số nguyên, 1 = float32, 2 = float64 (SIG_VALTYPE_). Chỉ hỗ trợ 0. */
    var valueType: Int = 0
        internal set

    /** Motorola: start bit trong DBC là MSB theo đánh số "răng cưa" -> đổi sang vị trí trong chuỗi bit big-endian. */
    private val msbNet: Int = if (littleEndian) -1 else (startBit / 8) * 8 + (7 - startBit % 8)

    val mask: Long = if (length >= 64) -1L else (1L shl length) - 1

    init {
        if (length !in 1..64) throw DbcError("SG_ $name: độ dài $length không hợp lệ")
        val end = if (littleEndian) startBit + length else msbNet + length
        if (startBit < 0 || end > 64) throw DbcError("SG_ $name: vượt quá 8 byte (start $startBit, len $length)")
    }

    /** Số byte tối thiểu của frame để chứa tín hiệu này. */
    val requiredBytes: Int = if (littleEndian) (startBit + length + 7) / 8 else (msbNet + length + 7) / 8

    internal fun rawFrom(le: Long, be: Long): Long {
        val r = if (littleEndian) (le ushr startBit) and mask else (be ushr (64 - msbNet - length)) and mask
        return if (signed && length < 64 && (r ushr (length - 1)) and 1L == 1L) r or mask.inv() else r
    }

    fun decodeRaw(data: ByteArray): Long = rawFrom(leOf(data), beOf(data))

    fun toPhysical(raw: Long): Double = raw * factor + offset

    /** Giá trị vật lý -> raw (làm tròn, kẹp về khoảng biểu diễn được của số bit). */
    fun toRaw(physical: Double): Long {
        val r = if (physical.isFinite()) Math.round((physical - offset) / factor) else 0L
        if (length >= 64) return r
        val lo = if (signed) -(1L shl (length - 1)) else 0L
        val hi = if (signed) (1L shl (length - 1)) - 1 else mask
        return r.coerceIn(lo, hi)
    }

    /** Ghi giá trị vật lý vào [data] (đúng vị trí bit, giữ nguyên các bit khác). */
    fun encodeInto(data: ByteArray, physical: Double) {
        val raw = toRaw(physical) and mask
        if (littleEndian) {
            var v = leOf(data)
            v = (v and (mask shl startBit).inv()) or (raw shl startBit)
            leInto(v, data)
        } else {
            val shift = 64 - msbNet - length
            var v = beOf(data)
            v = (v and (mask shl shift).inv()) or (raw shl shift)
            beInto(v, data)
        }
    }

    override fun toString(): String =
        "$name: $startBit|$length@${if (littleEndian) 1 else 0}${if (signed) "-" else "+"} ($factor,$offset)"
}

class DbcMessage(
    val frameId: Int,
    val extended: Boolean,
    val name: String,
    val length: Int,
    val signals: List<DbcSignal>,
) {
    val multiplexer: DbcSignal? = signals.firstOrNull { it.isMultiplexer }
    val choices: MutableMap<String, Map<Long, String>> = linkedMapOf()
    private val byName = signals.associateBy { it.name }

    fun signal(name: String): DbcSignal? = byName[name]

    /**
     * Giải mã toàn bộ tín hiệu (giá trị vật lý). null nếu frame ngắn hơn DLC khai báo trong DBC
     * (dòng hỏng qua Bluetooth) — giống `allow_truncated=False` của cantools.
     */
    fun decode(data: ByteArray): Map<String, Double>? {
        if (data.size < length) return null
        val le = leOf(data)
        val be = beOf(data)
        val mux = multiplexer?.rawFrom(le, be)
        val out = LinkedHashMap<String, Double>(signals.size * 2)
        for (s in signals) {
            if (s.multiplexValue != null && s.multiplexValue.toLong() != mux) continue
            if (s.requiredBytes > data.size) continue
            out[s.name] = s.toPhysical(s.rawFrom(le, be))
        }
        return out
    }

    /** Mã hoá (dùng cho xe giả lập). Tín hiệu không có trong [values] = 0. */
    fun encode(values: Map<String, Double>): ByteArray {
        val data = ByteArray(length)
        for ((k, v) in values) {
            val s = byName[k] ?: throw DbcError("Message $name không có signal '$k'")
            s.encodeInto(data, v)
        }
        return data
    }

    fun idHex(): String = if (extended) "%08X".format(frameId) else "%03X".format(frameId)
}

class DbcDatabase(val messages: List<DbcMessage>, val name: String = "") {
    private val byName = messages.associateBy { it.name }
    private val byId = messages.associateBy { it.frameId }

    fun message(name: String): DbcMessage? = byName[name]
    fun messageById(frameId: Int): DbcMessage? = byId[frameId]

    companion object {
        fun load(file: File): DbcDatabase {
            if (!file.isFile) throw DbcError("Không tìm thấy DBC: $file")
            // Vector DBC thường là cp1252; đọc ISO-8859-1 để không bao giờ lỗi giải mã (tên tín hiệu là ASCII).
            return parse(file.readText(Charsets.ISO_8859_1), file.name)
        }

        private val BO = Regex("""^BO_\s+(\d+)\s+(\w+)\s*:\s*(\d+)""")
        private val SG = Regex(
            """^SG_\s+(\w+)\s*(M|m\d+M?)?\s*:\s*(\d+)\s*\|\s*(\d+)\s*@\s*([01])\s*([+-])\s*""" +
                """\(\s*([^,\s]+)\s*,\s*([^)\s]+)\s*\)\s*\[\s*([^|\]]*?)\s*\|\s*([^\]]*?)\s*]\s*"([^"]*)"""",
        )
        private val VAL = Regex("""^VAL_\s+(\d+)\s+(\w+)\s+(.*);\s*$""")
        private val VAL_ITEM = Regex("""(-?\d+)\s+"([^"]*)"""")
        private val VALTYPE = Regex("""^SIG_VALTYPE_\s+(\d+)\s+(\w+)\s*:?\s*(\d)""")

        fun parse(text: String, name: String = "dbc"): DbcDatabase {
            data class Pending(val rawId: Long, val name: String, val length: Int, val signals: MutableList<DbcSignal>)

            val pending = mutableListOf<Pending>()
            var current: Pending? = null
            val vals = mutableListOf<Triple<Long, String, Map<Long, String>>>()
            val valTypes = mutableListOf<Triple<Long, String, Int>>()
            var inString = false // đang ở giữa chuỗi "..." nhiều dòng (CM_ dài)

            text.lineSequence().forEachIndexed { idx, rawLine ->
                val line = rawLine.trim()
                if (inString) {
                    if (line.count { it == '"' } % 2 == 1) inString = false
                    return@forEachIndexed
                }
                if (line.count { it == '"' } % 2 == 1) {
                    inString = true
                    return@forEachIndexed
                }
                when {
                    line.startsWith("BO_ ") -> {
                        val m = BO.find(line) ?: throw DbcError("$name:${idx + 1}: BO_ sai cú pháp: $line")
                        val p = Pending(m.groupValues[1].toLong(), m.groupValues[2], m.groupValues[3].toInt(), mutableListOf())
                        pending += p
                        current = p
                    }
                    line.startsWith("SG_ ") -> {
                        val cur = current ?: throw DbcError("$name:${idx + 1}: SG_ nằm ngoài BO_")
                        val m = SG.find(line) ?: throw DbcError("$name:${idx + 1}: SG_ sai cú pháp: $line")
                        val g = m.groupValues
                        val mux = g[2]
                        try {
                            cur.signals += DbcSignal(
                                name = g[1],
                                startBit = g[3].toInt(),
                                length = g[4].toInt(),
                                littleEndian = g[5] == "1",
                                signed = g[6] == "-",
                                factor = g[7].toDouble(),
                                offset = g[8].toDouble(),
                                minimum = g[9].toDoubleOrNull() ?: 0.0,
                                maximum = g[10].toDoubleOrNull() ?: 0.0,
                                unit = g[11],
                                isMultiplexer = mux == "M", // "m3M" (multiplex mở rộng) coi như tín hiệu con m3
                                multiplexValue = if (mux.startsWith("m")) mux.drop(1).removeSuffix("M").toIntOrNull() else null,
                            )
                        } catch (e: NumberFormatException) {
                            throw DbcError("$name:${idx + 1}: số không hợp lệ trong SG_ ${g[1]}")
                        } catch (e: DbcError) {
                            throw DbcError("$name:${idx + 1}: ${e.message}")
                        }
                    }
                    line.startsWith("VAL_ ") -> {
                        VAL.find(line)?.let { m ->
                            val items = VAL_ITEM.findAll(m.groupValues[3]).associate { it.groupValues[1].toLong() to it.groupValues[2] }
                            vals += Triple(m.groupValues[1].toLong(), m.groupValues[2], items)
                        }
                    }
                    line.startsWith("SIG_VALTYPE_ ") -> {
                        VALTYPE.find(line)?.let { m ->
                            valTypes += Triple(m.groupValues[1].toLong(), m.groupValues[2], m.groupValues[3].toInt())
                        }
                    }
                    line.isEmpty() -> current = null
                    else -> if (!line.startsWith("SG_")) current = null
                }
            }

            val byRawId = LinkedHashMap<Long, DbcMessage>()
            for (p in pending) {
                if (p.name == "VECTOR__INDEPENDENT_SIG_MSG") continue
                val extended = p.rawId and 0x80000000L != 0L
                val id = (p.rawId and 0x1FFFFFFFL).toInt()
                if (p.length > 8) throw DbcError("$name: message ${p.name} dài ${p.length} byte (CAN FD) — chưa hỗ trợ")
                byRawId[p.rawId] = DbcMessage(id, extended, p.name, p.length, p.signals.toList())
            }
            for ((rawId, sig, items) in vals) byRawId[rawId]?.choices?.put(sig, items)
            for ((rawId, sig, type) in valTypes) byRawId[rawId]?.signal(sig)?.valueType = type
            return DbcDatabase(byRawId.values.toList(), name)
        }
    }
}

// --------------------------------------------------------------------------- bit helpers (frame ≤ 8 byte)

internal fun leOf(b: ByteArray): Long {
    var v = 0L
    for (i in 0 until min(8, b.size)) v = v or ((b[i].toLong() and 0xFF) shl (8 * i))
    return v
}

internal fun beOf(b: ByteArray): Long {
    var v = 0L
    for (i in 0 until 8) v = (v shl 8) or (if (i < b.size) b[i].toLong() and 0xFF else 0L)
    return v
}

internal fun leInto(v: Long, b: ByteArray) {
    for (i in 0 until min(8, b.size)) b[i] = ((v ushr (8 * i)) and 0xFF).toByte()
}

internal fun beInto(v: Long, b: ByteArray) {
    for (i in 0 until min(8, b.size)) b[i] = ((v ushr (56 - 8 * i)) and 0xFF).toByte()
}
