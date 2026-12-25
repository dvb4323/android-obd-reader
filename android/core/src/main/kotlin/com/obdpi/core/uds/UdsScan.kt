package com.obdpi.core.uds

import com.obdpi.core.Clock
import com.obdpi.core.JsonUtil
import com.obdpi.core.Log
import com.obdpi.core.elm.Elm327
import com.obdpi.core.elm.ElmException
import com.obdpi.core.elm.ElmNoData
import com.obdpi.core.elm.IncompleteResponse
import com.obdpi.core.elm.NegativeResponse
import com.obdpi.core.obd.Vin
import com.obdpi.core.parseHex
import com.obdpi.core.toHex
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonPrimitive
import java.io.File
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.time.LocalDateTime
import java.time.format.DateTimeFormatter
import java.util.Locale
import kotlin.math.abs
import kotlin.math.log10

/**
 * Dò dữ liệu chẩn đoán: BMW F/G (UDS 0x22) và Toyota (0x21 / 0x22) — bản Kotlin của src/obdpi/uds_scan.py.
 *
 * Hai scheme ([UdsScheme]): `bmw` như mô tả dưới; `toyota` = ECU chẩn đoán 11-bit cố định (7E0 động cơ, 7E1 hộp số,
 * 7B0 ABS, 7C0 đồng hồ...; trả lời ở +8) và ECU thân xe sau gateway 750 với byte đầu = địa chỉ ECU (trả lời 758, byte
 * đầu = chính địa chỉ đó); dữ liệu chủ yếu qua 0x21 (quét LID 01..FF). KHÔNG quét bừa CAN ID 7xx: frame trùng ID
 * message thật trên bus có thể làm ECU khác hiểu nhầm.
 *
 * Cổng OBD của BMW F/G chỉ có D-CAN chẩn đoán phía sau gateway (ZGM/BDC): nghe thụ động KHÔNG thấy vô-lăng, phanh,
 * cần số. Chỉ còn cách HỎI từng hộp điều khiển bằng UDS 0x22 (ReadDataByIdentifier, CHỈ ĐỌC) theo kiểu địa chỉ BMW:
 * tester gửi ở CAN ID 6F1 với byte đầu = địa chỉ ECU; ECU trả lời ở 0x600 + địa chỉ, byte đầu = F1.
 *
 *  1. findEcus          hỏi 22F186 tới từng địa chỉ: ECU nào trả lời (kể cả trả lời "từ chối") là có mặt.
 *  2. scanDids          quét dải DID trên các ECU đã chọn: DID nào trả lời dương tính thì giữ lại.
 *  3. snapshot          giữ xe ở MỘT trạng thái (số P, đạp phanh...) rồi chụp giá trị mọi DID tìm được, gắn nhãn.
 *  4. analyzeSnapshots  so các ảnh chụp: byte/bit/word nào đổi đúng theo trạng thái -> gợi ý dòng poll YAML.
 *
 * File phiên JSON dùng CHUNG với bản Python: dò trên Pi, `adb pull` về laptop rồi
 * `python main.py udsscan --analyze <file>` (hoặc ngược lại).
 *
 * AN TOÀN: chỉ gửi service 0x21 / 0x22 qua [Elm327.query] (whitelist chỉ-đọc). Không mở phiên chẩn đoán (0x10),
 * không security access (0x27), không ghi (0x2E), không điều khiển (0x2F/0x31). Chỉ chạy khi xe ĐỨNG YÊN, kéo phanh tay.
 */
object Uds {
    const val FORMAT = "obdpi-uds-scan"
    const val FORMAT_VERSION = 2 // 2: thêm "scheme" (bmw | toyota). File v1 (không có scheme) = bmw, đọc y như cũ.
    const val BMW_TESTER_HEADER = "6F1"
    const val PRESENCE_DID = 0xF186 // ActiveDiagnosticSessionDataIdentifier: ECU có mặt nào cũng trả lời
    val DEFAULT_ECU_ADDRS: List<Int> = (0x00 until 0xF0).filter { it != 0xDF } // DF: địa chỉ broadcast BMW

    // Tên gợi ý theo địa chỉ chẩn đoán BMW F-series. CHƯA kiểm chứng trên xe của bạn — chỉ để chọn ECU nên quét trước.
    val ECU_HINTS: Map<Int, String> = linkedMapOf(
        0x01 to "ACSM (túi khí, dây an toàn?)",
        0x02 to "SZL (cụm công tắc vô-lăng, góc lái?)",
        0x10 to "ZGM/BDC (gateway)",
        0x12 to "DME/DDE (động cơ)",
        0x18 to "EGS (hộp số: vị trí số?)",
        0x1C to "ICM (khung gầm, góc lái?)",
        0x29 to "DSC (phanh, phanh tay?)",
        0x30 to "EPS (trợ lực lái: góc lái?)",
        0x40 to "FEM/BDC (thân xe: cửa, xi-nhan?)",
        0x60 to "KOMBI (đồng hồ: số, phanh tay, dây an toàn?)",
    )
    val PRIORITY_ECUS = listOf(0x18, 0x29, 0x30, 0x60, 0x40, 0x02, 0x1C, 0x01)

    val DID_PRESETS: Map<String, List<IntRange>> = linkedMapOf(
        "nhanh" to listOf(0xD000..0xDFFF),
        "chuan" to listOf(0x4000..0x5FFF, 0xD000..0xDFFF),
        "day_du" to listOf(0x0000..0xFFFF),
    )
    val LABEL_PRESETS = listOf(
        "gear_P", "gear_R", "gear_N", "gear_D",
        "brake_on", "brake_off", "park_on", "park_off",
        "steer_left", "steer_center", "steer_right",
        "belt_on", "belt_off", "door_open", "door_closed",
    )

    // nhóm nhãn -> tín hiệu chuẩn của hợp đồng v1 (docs/CONTRACT.md)
    val SIGNAL_FOR_DIM = mapOf(
        "gear" to "gear", "brake" to "brake_on", "park" to "parking_brake", "steer" to "steer_deg",
        "belt" to "seatbelt_on", "door" to "door_open",
    )
    val BOOL_STATES = mapOf("brake" to ("on" to "off"), "park" to ("on" to "off"), "belt" to ("on" to "off"), "door" to ("open" to "closed"))
    val STEER_ORDER = listOf("left", "center", "right")

    // ECU hay chứa tín hiệu đó (gợi ý, chỉ dùng để xếp hạng khi điểm bằng nhau)
    val EXPECTED_ECUS = mapOf(
        "gear" to setOf(0x18, 0x60), "brake" to setOf(0x29, 0x12), "park" to setOf(0x29, 0x60),
        "steer" to setOf(0x30, 0x02, 0x1C), "belt" to setOf(0x01, 0x60, 0x40), "door" to setOf(0x40, 0x60),
    )

    fun didKey(ecu: Int, did: Int) = "%02X:%04X".format(ecu, did)

    fun splitKey(key: String): Pair<Int, Int> {
        val (e, d) = key.split(":", limit = 2)
        return e.toInt(16) to d.toInt(16)
    }

    /** BMW: ECU trả lời ở CAN ID 0x600 + địa chỉ. */
    fun bmwRx(ecu: Int) = "%03X".format(0x600 + ecu)

    /** "D000-DFFF,4000-40FF" -> [D000..DFFF, 4000..40FF]. */
    fun parseRanges(text: String): List<IntRange> {
        val out = mutableListOf<IntRange>()
        for (part in text.replace(" ", "").split(",")) {
            if (part.isEmpty()) continue
            val a = part.substringBefore("-")
            val b = if ("-" in part) part.substringAfter("-") else a
            val lo = a.toIntOrNull(16) ?: throw IllegalArgumentException("Dải DID không hợp lệ: $part")
            val hi = b.toIntOrNull(16) ?: throw IllegalArgumentException("Dải DID không hợp lệ: $part")
            if (!(0 <= lo && lo <= hi && hi <= 0xFFFF)) throw IllegalArgumentException("Dải DID không hợp lệ: $part")
            out += lo..hi
        }
        if (out.isEmpty()) throw IllegalArgumentException("Chưa có dải DID nào")
        return out
    }

    fun formatRanges(ranges: List<IntRange>) = ranges.joinToString(",") { "%04X-%04X".format(it.first, it.last) }

    /** Khởi tạo ELM cho CAN 11-bit 500k (protocol 6: D-CAN BMW, Toyota đời CAN), ghi thông tin adapter + VIN. */
    fun prepare(elm: Elm327, session: UdsSession, timeoutMs: Int = 150) {
        val info = elm.initialize(protocol = "6", timeoutMs = timeoutMs)
        elm.ensureProtocol()
        val p = elm.protocolNum
        if (p != null && p != "6") Log.w("uds", "Protocol $p (mong đợi 6 = CAN 11-bit 500k, ${session.sch.protocolNote})")
        session.adapter = listOf("elm", "device", "stn", "protocol", "voltage")
            .mapNotNull { k -> info[k]?.takeIf { it.isNotEmpty() }?.let { k to it } }.toMap(LinkedHashMap())
        if (session.vin == null) session.vin = elm.readVin()
    }

    /** ECU sẽ quét DID: theo danh sách người dùng chọn, không thì các ECU ưu tiên tìm thấy (hoặc mọi ECU tìm thấy). */
    fun scanTargets(session: UdsSession, ecus: List<Int>? = null): List<Int> {
        if (ecus != null) return ecus
        val preferred = session.sch.priorityEcus.filter { it in session.ecus }
        return preferred.ifEmpty { session.ecus.keys.sorted() }
    }

    fun newSessionFile(dir: File): File =
        File(dir, "uds_${LocalDateTime.now().format(DateTimeFormatter.ofPattern("yyyyMMdd_HHmmss"))}.json")
}

// --------------------------------------------------------------------------- scheme: cách đánh địa chỉ theo hãng

/** ATSH / ATCRA / ATCEA / byte địa chỉ đầu phản hồi (null = F1, kiểu BMW). */
data class UdsAddress(val header: String, val rx: String, val extAddr: Int? = null, val extRx: Int? = null)

/** Một hãng: ECU nào hỏi, hỏi thế nào, đặt tên khoá phiên ra sao. `ecu` / `rid` là số nguyên do scheme tự mã hoá. */
abstract class UdsScheme {
    abstract val name: String
    abstract val title: String
    abstract val protocolNote: String
    abstract val presenceId: Int
    abstract val findNote: String
    abstract val noneFound: String
    abstract val reportTitle: String
    abstract val defaultEcus: List<Int>
    abstract val priorityEcus: List<Int>
    abstract val ecuHints: Map<Int, String>
    abstract val expectedEcus: Map<String, Set<Int>>
    abstract val presets: Map<String, List<IntRange>>

    abstract fun ecuLabel(ecu: Int): String
    abstract fun parseEcu(text: String): Int
    abstract fun idLabel(rid: Int): String
    abstract fun request(rid: Int): String
    abstract fun address(ecu: Int, header: String = Uds.BMW_TESTER_HEADER): UdsAddress
    abstract fun parseRanges(text: String): List<IntRange>
    abstract fun formatRanges(ranges: List<IntRange>): String

    /** Tiền tố phản hồi dương: service + 0x40, rồi phần còn lại của request (62 D1 07 / 61 81). */
    fun prefix(rid: Int): ByteArray {
        val raw = parseHex(request(rid))!!
        return byteArrayOf((raw[0] + 0x40).toByte()) + raw.copyOfRange(1, raw.size)
    }

    fun key(ecu: Int, rid: Int) = "${ecuLabel(ecu)}:${idLabel(rid)}"

    fun splitKey(key: String): Pair<Int, Int> {
        val (e, d) = key.split(":", limit = 2)
        return parseEcu(e) to d.toInt(16)
    }

    fun hint(ecu: Int): String = ecuHints[ecu] ?: ""

    open fun describeId(rid: Int): String = idLabel(rid)

    fun pollBase(ecu: Int, rid: Int, signal: String, pos: Int, header: String = Uds.BMW_TESTER_HEADER): String {
        val a = address(ecu, header)
        val ext = a.extAddr?.let { ", ext_addr: \"%02X\"".format(it) + (a.extRx?.let { r -> ", ext_rx: \"%02X\"".format(r) } ?: "") } ?: ""
        return "{ name: $signal, header: \"${a.header}\"$ext, rx: \"${a.rx}\", request: \"${request(rid)}\", byte: $pos"
    }

    /** Một dòng `vehicle.fingerprint`: câu hỏi này trả lời dương tính đúng [length] byte = đúng dòng xe đã dò. */
    fun fingerprintYaml(ecu: Int, rid: Int, length: Int, header: String = Uds.BMW_TESTER_HEADER): String {
        val a = address(ecu, header)
        val ext = a.extAddr?.let { ", ext_addr: \"%02X\"".format(it) + (a.extRx?.let { r -> ", ext_rx: \"%02X\"".format(r) } ?: "") } ?: ""
        return "{ header: \"${a.header}\"$ext, rx: \"${a.rx}\", request: \"${request(rid)}\", length: $length }"
    }

    companion object {
        val ALL: Map<String, UdsScheme> by lazy { linkedMapOf(BmwScheme.name to BmwScheme, ToyotaScheme.name to ToyotaScheme) }
        const val AUTO = "auto" // chọn scheme theo hãng trong VIN ([forVin])
        private val FOR_MAKE: Map<String, UdsScheme> by lazy {
            mapOf("toyota" to ToyotaScheme, "lexus" to ToyotaScheme, "bmw" to BmwScheme, "mini" to BmwScheme, "rolls-royce" to BmwScheme)
        }

        fun of(name: String?): UdsScheme = ALL[(name ?: "bmw").lowercase()]
            ?: throw IllegalArgumentException("Scheme lạ: $name (có: ${ALL.keys.joinToString()})")

        /** Hãng theo WMI của VIN (data/wmi.json) -> cách dò chẩn đoán. null = không đọc được VIN / hãng chưa hỗ trợ. */
        fun forVin(vin: String?): UdsScheme? {
            if (vin == null || vin.length != 17) return null
            val make = Vin.decode(vin.uppercase())?.get("make")?.toString() ?: return null
            return FOR_MAKE[make.substringBefore(" ").lowercase()]
        }
    }
}

object BmwScheme : UdsScheme() {
    override val name = "bmw"
    override val title = "BMW F/G (UDS 0x22, địa chỉ mở rộng 6F1)"
    override val protocolNote = "D-CAN BMW: CAN 11-bit 500k"
    override val presenceId = Uds.PRESENCE_DID
    override val findNote = "hỏi 22F186 tới từng địa chỉ, ~1 phút"
    override val noneFound = "Không ECU nào trả lời theo kiểu địa chỉ BMW (6F1). Bật khoá điện (ON), kiểm tra protocol."
    override val reportTitle = "=== Kết quả dò DID (UDS 0x22, chỉ đọc) ==="
    override val defaultEcus get() = Uds.DEFAULT_ECU_ADDRS
    override val priorityEcus get() = Uds.PRIORITY_ECUS
    override val ecuHints get() = Uds.ECU_HINTS
    override val expectedEcus get() = Uds.EXPECTED_ECUS
    override val presets get() = Uds.DID_PRESETS

    override fun ecuLabel(ecu: Int) = "%02X".format(ecu)

    override fun parseEcu(text: String): Int {
        val v = text.trim().toInt(16)
        require(v in 0..0xFF) { "Địa chỉ ECU BMW phải trong 00..FF: $text" }
        return v
    }

    override fun idLabel(rid: Int) = "%04X".format(rid)
    override fun request(rid: Int) = "22%04X".format(rid)
    override fun address(ecu: Int, header: String) = UdsAddress(header, Uds.bmwRx(ecu), ecu, null)
    override fun parseRanges(text: String) = Uds.parseRanges(text)
    override fun formatRanges(ranges: List<IntRange>) = Uds.formatRanges(ranges)
    override fun describeId(rid: Int) = "DID %04X".format(rid)
}

object ToyotaScheme : UdsScheme() {
    const val BODY_HEADER = 0x750 // gateway thân xe: byte đầu frame = địa chỉ ECU, trả lời ở 758

    /**
     * ECU chẩn đoán 11-bit của Toyota (trả lời ở +8). Nguồn: openpilot (MIT) selfdrive/car/toyota — địa chỉ dùng để đọc
     * phiên bản firmware; chức năng ghi bên cạnh là GỢI Ý chưa kiểm chứng trên Vios. Thêm ECU khác bằng ô "ECU".
     */
    val STD_ECUS: Map<Int, String> = linkedMapOf(
        0x7E0 to "động cơ (ECM): phanh? ga?",
        0x7E1 to "hộp số (ECT): vị trí số?",
        0x7E2 to "hybrid",
        0x7B0 to "ABS/VSC: phanh, góc lái?",
        0x7A1 to "trợ lực lái (EPS): góc lái?",
        0x7C0 to "đồng hồ (combination meter): số, phanh tay, dây an toàn?",
        0x7C4 to "điều hoà",
        0x780 to "túi khí (SRS): dây an toàn?",
        0x791 to "radar/DSU",
        0x7D2 to "hybrid 2",
    )

    /** ECU thân xe sau gateway 750 -> mã ECU trong phiên (khác hẳn dải 11-bit 0x700..0x7FF). */
    fun body(addr: Int) = (BODY_HEADER shl 8) or addr

    override val name = "toyota"
    override val title = "Toyota (0x21 / 0x22, ECU 7xx + thân xe 750)"
    override val protocolNote = "Toyota: CAN 11-bit 500k"
    override val presenceId = 0x2101
    override val findNote = "hỏi 2101 tới các ECU chẩn đoán Toyota + 256 địa chỉ thân xe sau 750, ~1–2 phút"
    override val noneFound = "Không ECU Toyota nào trả lời (7E0/7E1/7B0/7C0... hoặc 750+địa chỉ). Bật khoá điện (ON), kiểm tra protocol."
    override val reportTitle = "=== Kết quả dò dữ liệu chẩn đoán Toyota (21xx / 22xxxx, chỉ đọc) ==="
    override val defaultEcus: List<Int> = STD_ECUS.keys.toList() + (0 until 0x100).map { body(it) }
    override val priorityEcus = listOf(0x7E1, 0x7C0, 0x7B0, body(0x40), 0x7A1, 0x780, 0x7E0)
    override val ecuHints: Map<Int, String> = STD_ECUS + (body(0x40) to "thân xe chính (main body): cửa, xi-nhan, phanh tay?")
    override val expectedEcus = mapOf(
        "gear" to setOf(0x7E1, 0x7C0, 0x7E0), "brake" to setOf(0x7B0, 0x7E0), "park" to setOf(0x7C0, body(0x40), 0x7B0),
        "steer" to setOf(0x7B0, 0x7A1), "belt" to setOf(0x780, 0x7C0, body(0x40)), "door" to setOf(body(0x40), 0x7C0),
    )

    // XP150: dữ liệu riêng gần như chỉ qua 21xx -> "nhanh" = "chuan". Đời mới (UDS) mới cần 22xxxx ("day_du", rất lâu).
    override val presets: Map<String, List<IntRange>> = linkedMapOf(
        "nhanh" to listOf(0x2101..0x21FF),
        "chuan" to listOf(0x2101..0x21FF),
        "day_du" to listOf(0x2101..0x21FF, 0x220000..0x22FFFF),
    )

    override fun ecuLabel(ecu: Int) = if (ecu > 0xFFF) "%03X+%02X".format(ecu shr 8, ecu and 0xFF) else "%03X".format(ecu)

    override fun parseEcu(text: String): Int {
        val t = text.trim().uppercase()
        if ("+" in t) {
            val h = t.substringBefore("+").toIntOrNull(16)
            val a = t.substringAfter("+").toIntOrNull(16)
            require(h == BODY_HEADER && a != null && a in 0..0xFF) { "ECU thân xe Toyota phải dạng 750+<00..FF>: $text" }
            return body(a)
        }
        val v = t.toIntOrNull(16)
        require(v != null && v in 0x700..0x7F7 && v != 0x7DF) {
            "ECU Toyota phải là CAN ID chẩn đoán 700..7F7 (không phải 7DF) hoặc 750+xx: $text"
        }
        return v
    }

    override fun idLabel(rid: Int) = if (rid <= 0xFFFF) "%04X".format(rid) else "%06X".format(rid)
    override fun request(rid: Int) = idLabel(rid)

    override fun address(ecu: Int, header: String): UdsAddress {
        if (ecu > 0xFFF) {
            val h = ecu shr 8
            val a = ecu and 0xFF
            return UdsAddress("%03X".format(h), "%03X".format(h + 8), a, a)
        }
        return UdsAddress("%03X".format(ecu), "%03X".format(ecu + 8))
    }

    /** "2101-21FF,220100-2201FF" -> dải request 21xx (LID) / 22xxxx (DID). */
    override fun parseRanges(text: String): List<IntRange> {
        val out = mutableListOf<IntRange>()
        for (part in text.replace(" ", "").uppercase().split(",")) {
            if (part.isEmpty()) continue
            val a = part.substringBefore("-")
            val b = if ("-" in part) part.substringAfter("-") else a
            val svc = if (a.length == 4) "21" else "22"
            require(a.length == b.length && a.length in listOf(4, 6) && a.take(2) == b.take(2) && a.take(2) == svc) {
                "Dải Toyota phải là 21xx-21yy hoặc 22xxxx-22yyyy: $part"
            }
            val lo = a.toIntOrNull(16)
            val hi = b.toIntOrNull(16)
            require(lo != null && hi != null && lo <= hi) { "Dải không hợp lệ: $part" }
            out += lo..hi
        }
        require(out.isNotEmpty()) { "Chưa có dải nào" }
        return out
    }

    override fun formatRanges(ranges: List<IntRange>) = ranges.joinToString(",") { "${idLabel(it.first)}-${idLabel(it.last)}" }
}

// --------------------------------------------------------------------------- phiên dò (lưu JSON)

class Snapshot(val label: String, val ts: Double, val values: Map<String, String?>) {
    fun toMap(): Map<String, Any?> = linkedMapOf("label" to label, "ts" to Math.round(ts * 1000) / 1000.0, "values" to values)

    companion object {
        fun fromMap(m: Map<*, *>): Snapshot = Snapshot(
            m["label"].toString(),
            (m["ts"] as? Number)?.toDouble() ?: 0.0,
            (m["values"] as Map<*, *>).entries.associate { (k, v) -> k.toString() to v?.toString() },
        )
    }
}

class UdsSession(
    var created: String = LocalDateTime.now().format(DateTimeFormatter.ofPattern("yyyy-MM-dd'T'HH:mm:ss")),
    var header: String = Uds.BMW_TESTER_HEADER,
    var vin: String? = null,
    var adapter: Map<String, String> = emptyMap(),
    val ecus: MutableMap<Int, String> = sortedMapOf(), // địa chỉ -> cách ECU trả lời lúc dò ("ok", "NRC 31")
    val scanned: MutableMap<Int, MutableList<String>> = sortedMapOf(), // địa chỉ -> các dải DID đã quét xong
    val dids: MutableMap<Int, MutableMap<Int, String>> = sortedMapOf(), // địa chỉ -> DID -> hex lúc quét
    val multiFrame: MutableSet<String> = sortedSetOf(),
    val snapshots: MutableList<Snapshot> = mutableListOf(),
    var scheme: String = "bmw",
) {
    val sch: UdsScheme get() = UdsScheme.of(scheme)

    fun targets(): List<Pair<Int, Int>> = dids.keys.sorted().flatMap { e -> dids[e]!!.keys.sorted().map { e to it } }

    fun didCount() = dids.values.sumOf { it.size }

    fun toMap(): Map<String, Any?> {
        val sc = sch
        return linkedMapOf(
            "format" to Uds.FORMAT,
            "version" to Uds.FORMAT_VERSION,
            "scheme" to sc.name,
            "created" to created,
            "header" to header,
            "vin" to vin,
            "adapter" to adapter,
            "ecus" to ecus.toSortedMap().entries.associate { sc.ecuLabel(it.key) to it.value },
            "scanned" to scanned.toSortedMap().entries.associate { sc.ecuLabel(it.key) to it.value },
            "dids" to dids.toSortedMap().entries.associate { (a, m) ->
                sc.ecuLabel(a) to m.toSortedMap().entries.associate { (d, h) -> sc.idLabel(d) to h }
            },
            "multi_frame" to multiFrame.sorted(),
            "snapshots" to snapshots.map { it.toMap() },
        )
    }

    fun toJson(): String = PRETTY.encodeToString(JsonElement.serializer(), JsonUtil.toJson(toMap()))

    /** Ghi file tạm rồi đổi tên: mất điện giữa chừng không làm hỏng file phiên cũ. */
    fun save(file: File) {
        val tmp = File(file.path + ".tmp")
        tmp.writeText(toJson(), Charsets.UTF_8)
        try {
            Files.move(tmp.toPath(), file.toPath(), StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE)
        } catch (_: Exception) {
            Files.move(tmp.toPath(), file.toPath(), StandardCopyOption.REPLACE_EXISTING)
        }
    }

    companion object {
        private val PRETTY = Json { prettyPrint = true }

        fun fromMap(d: Map<*, *>): UdsSession {
            if (d["format"] != Uds.FORMAT) throw IllegalArgumentException("Không phải file phiên dò UDS của obdpi (format=${d["format"]})")
            val version = (d["version"] as? Number)?.toInt() ?: 0
            if (version > Uds.FORMAT_VERSION) throw IllegalArgumentException("File phiên dò phiên bản $version mới hơn chương trình — cập nhật obdpi")
            fun obj(key: String): Map<*, *> = d[key] as? Map<*, *> ?: emptyMap<Any, Any>()
            val sc = UdsScheme.of(d["scheme"]?.toString()) // file v1 không có scheme = bmw
            val s = UdsSession(
                created = d["created"]?.toString() ?: "",
                header = d["header"]?.toString() ?: Uds.BMW_TESTER_HEADER,
                vin = d["vin"]?.toString(),
                adapter = obj("adapter").entries.associate { (k, v) -> k.toString() to v.toString() },
                scheme = sc.name,
            )
            obj("ecus").forEach { (a, v) -> s.ecus[sc.parseEcu(a.toString())] = v.toString() }
            obj("scanned").forEach { (a, v) -> s.scanned[sc.parseEcu(a.toString())] = (v as List<*>).map { it.toString() }.toMutableList() }
            obj("dids").forEach { (a, m) ->
                s.dids[sc.parseEcu(a.toString())] = (m as Map<*, *>).entries
                    .associate { (k, h) -> k.toString().toInt(16) to h.toString() }.toSortedMap()
            }
            (d["multi_frame"] as? List<*>)?.forEach { s.multiFrame += it.toString() }
            (d["snapshots"] as? List<*>)?.forEach { s.snapshots += Snapshot.fromMap(it as Map<*, *>) }
            return s
        }

        fun fromJson(text: String): UdsSession {
            val m = JsonUtil.fromJson(Json.parseToJsonElement(text)) as? Map<*, *>
                ?: throw IllegalArgumentException("File phiên dò không phải JSON object")
            return fromMap(m)
        }

        fun load(file: File): UdsSession = fromJson(file.readText(Charsets.UTF_8))
    }
}

// --------------------------------------------------------------------------- dò trên xe

/** Người dùng bấm dừng. */
class ScanStopped : Exception("Đã dừng")

fun interface UdsProgress {
    fun update(stage: String, done: Int, total: Int, note: String)
}

/**
 * Gửi câu hỏi đọc (BMW: 22 qua 6F1; Toyota: 21/22 qua 7xx hoặc 750) qua ELM327. Mọi lệnh đi qua [Elm327.query]
 * (whitelist chỉ-đọc). `ecu` / `did` là số do [scheme] mã hoá (Toyota: did = cả request, ví dụ 0x2181).
 */
class UdsScanner(
    val elm: Elm327,
    val header: String = Uds.BMW_TESTER_HEADER,
    private val progress: UdsProgress = UdsProgress { _, _, _, _ -> },
    private val shouldStop: () -> Boolean = { false },
    private val fast: Boolean = true,
    val multiFrame: MutableSet<String> = mutableSetOf(),
    val scheme: UdsScheme = BmwScheme,
) {
    val nrc = sortedMapOf<Int, Int>()
    val stats = linkedMapOf("requests" to 0, "positive" to 0, "negative" to 0, "no_data" to 0)

    private fun checkStop() {
        if (shouldStop()) throw ScanStopped()
    }

    private fun bump(key: String) {
        stats[key] = (stats[key] ?: 0) + 1
    }

    private fun query(ecu: Int, req: String, fastNow: Boolean, timeoutS: Double = 2.0): ByteArray {
        val a = scheme.address(ecu, header)
        elm.setReceiveAddress(a.rx)
        bump("requests")
        val resp = elm.query(
            req, header = a.header, timeoutS = timeoutS, responseCount = if (fastNow) 1 else null,
            extAddr = a.extAddr, extRx = a.extRx,
        )
        return resp[a.rx.toInt(16)]?.takeIf { it.isNotEmpty() } ?: resp.values.first()
    }

    /**
     * Đọc 1 DID (Toyota: 1 request 21xx/22xxxx) -> dữ liệu sau tiền tố phản hồi ('62 <DID>' / '61 <LID>').
     * Ném [NegativeResponse] / [ElmNoData] nếu không đọc được.
     */
    fun readDid(ecu: Int, did: Int): ByteArray {
        val key = scheme.key(ecu, did)
        val req = scheme.request(did)
        val fastNow = fast && key !in multiFrame
        val payload = try {
            query(ecu, req, fastNow)
        } catch (e: IncompleteResponse) {
            if (!fastNow) throw e
            multiFrame += key // "response count = 1" cắt phản hồi nhiều frame -> lần sau đọc đầy đủ
            elm.drain(0.1)
            query(ecu, req, false)
        } catch (e: NegativeResponse) {
            if (e.nrc != 0x78) throw e
            // 0x78 = "đang xử lý, chờ": phản hồi thật đến sau -> dọn bộ đệm rồi đọc lại, chờ lâu hơn
            elm.drain(0.3)
            query(ecu, req, false, 5.0)
        }
        val expect = scheme.prefix(did)
        val ok = payload.size >= expect.size && payload.copyOfRange(0, expect.size).contentEquals(expect)
        if (!ok) throw ElmNoData("$key: phản hồi không khớp DID (${payload.toHex()})")
        return payload.copyOfRange(expect.size, payload.size)
    }

    /** ECU có mặt -> "ok" hoặc "NRC xx" (vẫn là có mặt); null nếu không ai trả lời. */
    fun probeEcu(ecu: Int): String? = try {
        readDid(ecu, scheme.presenceId)
        "ok"
    } catch (e: NegativeResponse) {
        "NRC %02X".format(e.nrc)
    } catch (_: ElmNoData) {
        null
    }

    fun findEcus(addrs: List<Int> = scheme.defaultEcus): Map<Int, String> {
        val found = sortedMapOf<Int, String>()
        addrs.forEachIndexed { i, a ->
            checkStop()
            progress.update("ecu", i, addrs.size, "địa chỉ %s — đã thấy %d ECU".format(scheme.ecuLabel(a), found.size))
            probeEcu(a)?.let {
                found[a] = it
                Log.i("uds", "ECU %s trả lời (%s) %s".format(scheme.ecuLabel(a), it, scheme.hint(a)))
            }
        }
        progress.update("ecu", addrs.size, addrs.size, "xong — ${found.size} ECU")
        return found
    }

    /** Quét các dải DID trên 1 ECU. [found] được cập nhật dần để dừng giữa chừng không mất kết quả. */
    fun scanDids(
        ecu: Int,
        ranges: List<IntRange>,
        found: MutableMap<Int, String> = sortedMapOf(),
        onFound: ((Int, ByteArray) -> Unit)? = null,
    ): MutableMap<Int, String> {
        val total = ranges.sumOf { it.last - it.first + 1 }
        var done = 0
        var silent = 0
        val t0 = Clock.monotonic()
        for (range in ranges) {
            for (did in range) {
                checkStop()
                if (done % 16 == 0) {
                    val rate = done / maxOf(Clock.monotonic() - t0, 1e-3)
                    val eta = if (done > 0) (total - done) / rate else 0.0
                    progress.update(
                        "did", done, total,
                        "ECU %s %s — tìm được %d, còn ~%.0f phút".format(
                            Locale.ROOT, scheme.ecuLabel(ecu), scheme.describeId(did), found.size, eta / 60,
                        ),
                    )
                }
                done++
                val data = try {
                    readDid(ecu, did)
                } catch (e: NegativeResponse) {
                    bump("negative")
                    nrc[e.nrc] = (nrc[e.nrc] ?: 0) + 1
                    silent = 0
                    continue
                } catch (_: ElmNoData) {
                    bump("no_data")
                    silent++
                    if (silent >= 25) {
                        if (probeEcu(ecu) == null) {
                            throw ElmException("ECU ${scheme.ecuLabel(ecu)} ngừng trả lời (tắt khoá điện? xe vào chế độ ngủ?)")
                        }
                        silent = 0
                    }
                    continue
                }
                silent = 0
                bump("positive")
                found[did] = data.toHex()
                onFound?.invoke(did, data)
            }
        }
        progress.update("did", total, total, "ECU ${scheme.ecuLabel(ecu)} xong — ${found.size} DID")
        return found
    }

    fun snapshot(targets: List<Pair<Int, Int>>, label: String): Snapshot {
        val values = linkedMapOf<String, String?>()
        targets.forEachIndexed { i, (ecu, did) ->
            checkStop()
            if (i % 8 == 0) progress.update("snapshot", i, targets.size, "chụp '$label' $i/${targets.size}")
            values[scheme.key(ecu, did)] = try {
                readDid(ecu, did).toHex()
            } catch (_: NegativeResponse) {
                null
            } catch (_: ElmNoData) {
                null
            }
        }
        progress.update("snapshot", targets.size, targets.size, "đã chụp '$label'")
        return Snapshot(label, Clock.epoch(), values)
    }

    /** Trả ELM về OBD chuẩn (tắt CEA, bỏ bộ lọc nhận). */
    fun finish() {
        try {
            elm.setExtendedAddress(null)
            elm.setReceiveAddress(null)
        } catch (_: ElmException) {
        }
    }
}

// --------------------------------------------------------------------------- phân tích ảnh chụp

class Candidate(
    val dim: String, // nhóm nhãn: gear | brake | park | steer | belt | door | ...
    val key: String, // "18:D123"
    val kind: String, // byte | bit | word
    val pos: Int, // vị trí byte trong dữ liệu sau "62 <DID>" (word: byte đầu, big-endian)
    val values: Map<String, List<Int>>, // trạng thái -> các giá trị đã thấy
    val score: Double,
    val bit: Int? = null,
    val signed: Boolean = false,
    val scheme: UdsScheme = BmwScheme,
) {
    val ecu: Int get() = scheme.splitKey(key).first
    val did: Int get() = scheme.splitKey(key).second

    fun describe(): String {
        val where = when (kind) {
            "byte" -> "byte $pos"
            "bit" -> "byte $pos bit $bit"
            else -> "byte $pos-${pos + 1} (${if (signed) "có dấu" else "không dấu"})"
        }
        val vals = values.entries.joinToString(", ") { (st, vs) ->
            "$st=" + vs.toSortedSet().joinToString("/") { if (kind == "word") it.toString() else "%02X".format(it) }
        }
        val hint = scheme.hint(ecu).let { if (it.isEmpty()) "" else " $it" }
        return "ECU ${scheme.ecuLabel(ecu)}$hint · ${scheme.describeId(did)} · $where · $vals · điểm ${"%.1f".format(Locale.ROOT, score)}"
    }

    fun withScheme(s: UdsScheme) = Candidate(dim, key, kind, pos, values, score, bit, signed, s)

    fun pollYaml(header: String = Uds.BMW_TESTER_HEADER): String? {
        val signal = Uds.SIGNAL_FOR_DIM[dim] ?: return null
        val base = scheme.pollBase(ecu, did, signal, pos, header)
        val rep = values.mapValues { it.value.first() }
        if (dim == "gear") {
            if (kind != "byte") return null
            val m = rep.entries.sortedBy { it.value }.joinToString(", ") { "${it.value}: \"${it.key.uppercase()}\"" }
            return "$base, length: 1, map: { $m } }"
        }
        Uds.BOOL_STATES[dim]?.let { (on, off) ->
            val vOn = rep[on] ?: return null
            val vOff = rep[off] ?: return null
            val b = bit
            if (kind == "bit" && b != null && (vOn shr b) and 1 == 1) return "$base, length: 1, bit: $b }"
            if (kind == "bit" || kind == "byte") return "$base, length: 1, map: { $vOn: \"true\", $vOff: \"false\" } }"
            return null
        }
        if (dim == "steer" && kind == "word") {
            val means = values.mapValues { e -> e.value.average() }
            val l = means["left"]
            val r = means["right"]
            val sign = if (l == null || r == null || l > r) 1.0 else -1.0 // hợp đồng: DƯƠNG = trái
            return "$base, length: 2, signed: $signed, scale: ${"%.1f".format(Locale.ROOT, sign)} }   # TODO: đo hệ số scale (độ/bit)"
        }
        return null
    }
}

object UdsAnalysis {
    private fun group(snaps: List<Snapshot>): Map<String, Map<String, List<Snapshot>>> {
        val groups = LinkedHashMap<String, LinkedHashMap<String, MutableList<Snapshot>>>()
        for (s in snaps) {
            val label = s.label.trim()
            val i = label.indexOf('_')
            if (i <= 0 || i == label.length - 1) continue
            val dim = label.substring(0, i).lowercase()
            val raw = label.substring(i + 1)
            val state = if (dim == "gear") raw.uppercase() else raw.lowercase()
            groups.getOrPut(dim) { LinkedHashMap() }.getOrPut(state) { mutableListOf() } += s
        }
        return groups
    }

    /**
     * Mỗi nhóm nhãn (cần >= 2 trạng thái) -> các ứng viên xếp theo điểm giảm dần.
     * Một byte là ứng viên khi KHÔNG đổi giữa các ảnh chụp cùng trạng thái (loại nhiễu, bộ đếm) và CÓ đổi giữa các
     * trạng thái. Nhóm steer (liên tục): tìm word 16-bit có trung bình đơn điệu trái < giữa < phải (hoặc ngược lại).
     */
    fun analyze(snaps: List<Snapshot>, top: Int = 5, scheme: UdsScheme = BmwScheme): Map<String, List<Candidate>> {
        val out = LinkedHashMap<String, List<Candidate>>()
        for ((dim, states) in group(snaps)) {
            if (states.size < 2) continue
            val repeated = states.values.all { it.size >= 2 }
            val members = states.values.flatten()
            var keys = members[0].values.keys.toSet()
            for (s in members.drop(1)) keys = keys intersect s.values.keys
            val cands = mutableListOf<Candidate>()
            for (key in keys.sorted()) {
                if (members.any { it.values[key] == null }) continue
                val vals = states.mapValues { (_, lst) -> lst.map { parseHex(it.values[key]!!) ?: ByteArray(0) } }
                val lengths = vals.values.flatten().map { it.size }.toSet()
                if (lengths.size != 1) continue
                val n = lengths.first()
                val found = if (dim == "steer") wordCandidates(dim, key, vals, n, repeated) else byteCandidates(dim, key, vals, n, repeated)
                cands += found.map { it.withScheme(scheme) }
            }
            val expected = scheme.expectedEcus[dim] ?: emptySet()
            out[dim] = cands.sortedWith(
                compareBy<Candidate>({ -(it.score + if (it.ecu in expected) 0.1 else 0.0) }, { it.key }, { it.pos }),
            ).take(top)
        }
        return out
    }

    private fun byteCandidates(dim: String, key: String, vals: Map<String, List<ByteArray>>, n: Int, repeated: Boolean): List<Candidate> {
        val out = mutableListOf<Candidate>()
        for (pos in 0 until n) {
            val per = vals.mapValues { (_, lst) -> lst.map { it[pos].toInt() and 0xFF } }
            if (per.values.any { it.toSet().size > 1 }) continue // đổi ngay trong cùng một trạng thái -> nhiễu / bộ đếm
            val rep = per.mapValues { it.value.first() }
            val distinct = rep.values.toSet().size
            if (distinct < 2) continue
            val full = distinct == rep.size
            val score = (if (full) 2.0 else distinct.toDouble() / rep.size) + (if (repeated) 1.0 else 0.0)
            var cand = Candidate(dim, key, "byte", pos, per, score)
            val pair = Uds.BOOL_STATES[dim]
            if (pair != null) {
                val on = rep[pair.first]
                val off = rep[pair.second]
                if (on != null && off != null) {
                    val diff = on xor off
                    val bits = (0 until 8).filter { (diff shr it) and 1 == 1 }
                    if (bits.size == 1) cand = Candidate(dim, key, "bit", pos, per, score + 0.5, bit = bits[0])
                }
            }
            out += cand
        }
        return out
    }

    private fun wordCandidates(dim: String, key: String, vals: Map<String, List<ByteArray>>, n: Int, repeated: Boolean): List<Candidate> {
        val order = Uds.STEER_ORDER.filter { it in vals }
        if (order.size < 2) return emptyList()
        val out = mutableListOf<Candidate>()
        for (pos in 0 until n - 1) {
            for (signed in listOf(true, false)) {
                val per = vals.mapValues { (_, lst) ->
                    lst.map {
                        val u = ((it[pos].toInt() and 0xFF) shl 8) or (it[pos + 1].toInt() and 0xFF)
                        if (signed && u >= 0x8000) u - 0x10000 else u
                    }
                }
                val means = order.map { per[it]!!.average() }
                val spread = per.values.maxOf { it.max() - it.min() }
                val steps = means.zipWithNext { a, b -> b - a }
                if (!(steps.all { it > 0 } || steps.all { it < 0 })) continue
                val gap = steps.minOf { abs(it) }
                if (gap <= 3 * spread + 2) continue
                // tín hiệu thật: khoảng cách giữa các trạng thái lớn hơn hẳn dao động trong cùng trạng thái
                val clarity = 0.1 * minOf(log10(gap / (spread + 1)), 5.0)
                val score = 2.0 + (if (repeated) 1.0 else 0.0) + (if (order.size == 3) 0.5 else 0.0) + clarity
                out += Candidate(dim, key, "word", pos, order.associateWith { per[it]!! }, score, signed = signed)
                break // đọc có dấu đã đạt thì không cần thử không dấu
            }
        }
        return out
    }

    fun renderReport(session: UdsSession, results: Map<String, List<Candidate>>): String {
        val lines = mutableListOf(
            session.sch.reportTitle,
            "Phiên: ${session.created} · VIN: ${session.vin ?: "?"} · ${session.ecus.size} ECU · " +
                "${session.didCount()} DID · ${session.snapshots.size} ảnh chụp",
        )
        val labels = session.snapshots.groupingBy { it.label }.eachCount().toSortedMap()
        if (labels.isNotEmpty()) lines += "Ảnh chụp: " + labels.entries.joinToString(", ") { "${it.key}×${it.value}" }
        if (results.isEmpty()) lines += "Chưa so sánh được: cần ít nhất 2 trạng thái của cùng một nhóm (ví dụ brake_on và brake_off)."
        val yaml = mutableListOf<String>()
        for ((dim, cands) in results) {
            lines += ""
            lines += "[$dim -> ${Uds.SIGNAL_FOR_DIM[dim] ?: dim}]"
            if (cands.isEmpty()) {
                lines += "  (không có ứng viên — chụp thêm, hoặc tín hiệu nằm ở ECU/dải DID chưa quét)"
                continue
            }
            cands.forEachIndexed { i, c -> lines += "  ${i + 1}. ${c.describe()}" }
            cands[0].pollYaml(session.header)?.let { yaml += "      - $it" }
        }
        if (yaml.isNotEmpty()) {
            lines += ""
            lines += "Gợi ý thêm vào transport.elm.poll (hồ sơ xe thật) — CHỈ dùng sau khi kiểm chứng trên xe:"
            lines += yaml
        }
        lines += ""
        lines += "Kiểm chứng: thêm dòng gợi ý vào một hồ sơ riêng, Start gateway, đổi trạng thái thật (về số, đạp phanh...)"
        lines += "và xem giá trị trên màn hình OBD Gateway có đổi đúng không. Sai số N / phanh tay thì interlock mất tác dụng."
        return lines.joinToString("\n")
    }

    /** PID OBD chuẩn luôn có trong hồ sơ xe tạo từ phiên dò (giống STANDARD_POLL của bản Python). */
    val STANDARD_POLL = listOf(
        "{ pid: \"0C\" }", // rpm
        "{ pid: \"0D\" }", // speed_kph
        "{ pid: \"5A\", signal: accel_pct }",
        "{ pid: \"49\", signal: accel_pct, calib: [15.0, 80.0] }   # chỉ chạy khi xe không có 5A; calib: đo lại",
        "{ pid: \"11\", every: 5 }",
        "{ pid: \"05\", every: 20 }",
        "{ pid: \"42\", every: 20 }",
    )

    private fun q(s: String) = JsonPrimitive(s).toString() // chuỗi JSON = chuỗi YAML nháy kép hợp lệ

    /**
     * Kết quả dò -> nội dung hồ sơ xe vehicles/<id>.yaml (dòng poll tốt nhất của mỗi tín hiệu + PID chuẩn).
     * Tự nhận xe bằng `vin_pattern` = 8 ký tự đầu VIN (hãng + mã dòng xe): chỉ khớp đúng dòng xe đã dò.
     * Bản Kotlin của render_vehicle_profile (uds_scan.py) — cùng nội dung.
     */
    fun vehicleProfileYaml(session: UdsSession, results: Map<String, List<Candidate>>, name: String): String {
        val vin = (session.vin ?: "").uppercase()
        val make = if (vin.length == 17) Vin.decode(vin)?.get("make")?.toString() else null
        val out = mutableListOf(
            "# Hồ sơ xe tạo tự động từ phiên dò DID ${session.created} (${session.didCount()} DID, " +
                "${session.snapshots.size} ảnh chụp).",
            "# KIỂM CHỨNG trên xe trước khi dùng cho thử thách: đổi trạng thái thật và xem giá trị trên màn hình gateway.",
            "vehicle:",
            "  name: ${q(name)}",
        )
        if (make != null && make != "Unknown") out += "  make: ${q(make)}"
        if (vin.length == 17) out += "  vin_pattern: \"^${vin.take(8)}\"   # 8 ký tự đầu VIN $vin: hãng + mã dòng xe"
        out += listOf(
            "  notes: ${q("Tạo từ dò DID ${session.created}. Hệ số góc lái (scale) cần đo lại.")}",
            "transport:",
            "  elm:",
            "    protocol: \"6\"   # ${session.sch.protocolNote}",
            "    mode: poll",
            "    poll:",
        )
        out += STANDARD_POLL.map { "      - $it" }
        val missing = mutableListOf<String>()
        for (dim in Uds.SIGNAL_FOR_DIM.keys) {
            val line = results[dim]?.firstOrNull()?.pollYaml(session.header)
            if (line != null) out += "      - $line" else missing += dim
        }
        if (missing.isNotEmpty()) out += "      # chưa tìm thấy: ${missing.joinToString(", ")} — chụp thêm rồi tạo lại hồ sơ"
        val fp = vehicleFingerprint(session, results)
        if (fp.isNotEmpty()) {
            val at = out.indexOf("transport:") - 1 // ngay trước "notes:"
            out.addAll(at, listOf("  fingerprint:   # câu hỏi chỉ đọc mà xe này trả lời: tự nhận xe cả khi không đọc được VIN") + fp.map { "    - $it" })
        }
        return out.joinToString("\n") + "\n"
    }

    /** Vân tay cho hồ sơ xe: các câu hỏi chứa tín hiệu tốt nhất (không trùng), độ dài phản hồi như lúc quét. */
    fun vehicleFingerprint(session: UdsSession, results: Map<String, List<Candidate>>, limit: Int = 4): List<String> {
        val sc = session.sch
        val out = mutableListOf<String>()
        val seen = HashSet<Pair<Int, Int>>()
        for (dim in Uds.SIGNAL_FOR_DIM.keys) {
            val c = results[dim]?.firstOrNull() ?: continue
            val k = c.ecu to c.did
            if (!seen.add(k)) continue
            val data = session.dids[c.ecu]?.get(c.did) ?: continue
            out += sc.fingerprintYaml(c.ecu, c.did, data.length / 2, session.header)
            if (out.size >= limit) break
        }
        return out
    }
}
