package com.obdpi.core

/**
 * Xe Toyota giả kiểu Vios XP150 — port của ToyotaFakeElm trong tests/fake_elm.py. Dữ liệu riêng qua service 0x21 / 0x22.
 *
 *  - `std[tx]["21xx"]`: ECU 11-bit chuẩn (ví dụ "7E1" hộp số), trả lời ở tx+8, frame KHÔNG có byte địa chỉ.
 *  - `body[addr]["21xx"]`: ECU thân xe sau gateway: gửi ATSH750 + ATCEA<addr>, trả lời ở 758 với byte đầu = <addr>.
 *    Consecutive Frame chỉ gửi khi flow control tuỳ biến đúng (ATFCSH750, ATFCSD<addr>30..., ATFCSM1).
 * Giá trị = hàm(state) -> dữ liệu sau "61 <LID>" / "62 <DID>". Request lạ -> "7F <sid> 31".
 * `pending` = {(đích, request)} trả "7F <sid> 78" trước phản hồi thật; đích = "7E1" hoặc "750+40".
 */
class ToyotaFakeElm(
    std: Map<String, Map<String, (Map<String, Any>) -> ByteArray>> = emptyMap(),
    body: Map<Int, Map<String, (Map<String, Any>) -> ByteArray>> = emptyMap(),
    state: Map<String, Any> = emptyMap(),
    private val pending: Set<Pair<String, String>> = emptySet(),
    responses: Map<String, List<String>> = emptyMap(),
) : FakeElm(responses = responses) {
    val std: MutableMap<String, MutableMap<String, (Map<String, Any>) -> ByteArray>> =
        std.entries.associateTo(LinkedHashMap()) { (k, t) -> k.uppercase() to t.mapKeys { it.key.uppercase() }.toMutableMap() }
    val body: MutableMap<Int, MutableMap<String, (Map<String, Any>) -> ByteArray>> =
        body.entries.associateTo(LinkedHashMap()) { (a, t) -> a to t.mapKeys { it.key.uppercase() }.toMutableMap() }

    @Volatile
    var state: Map<String, Any> = state

    /** (header, cea, request) mỗi câu hỏi nhận được — để đếm số lần ECU bị hỏi. */
    val requests: MutableList<Triple<String, Int?, String>> = java.util.Collections.synchronizedList(mutableListOf())

    var header = "7DF"
        private set
    var cea: Int? = null
        private set
    private var cra: String? = null
    private var fcsh: String? = null
    private var fcsd: String? = null
    private var fcsm = 0

    override fun handle(cmd: String) {
        val norm = cmd.replace(" ", "").uppercase()
        when {
            norm == "ATZ" -> {
                header = "7DF"; cea = null; cra = null; fcsh = null; fcsd = null; fcsm = 0
            }
            norm.startsWith("ATSH") -> header = norm.substring(4)
            norm == "ATCEA" -> cea = null
            norm.startsWith("ATCEA") -> cea = norm.substring(5).toInt(16)
            norm == "ATCRA" || norm == "ATAR" -> cra = null
            norm.startsWith("ATCRA") -> cra = norm.substring(5)
            norm.startsWith("ATFCSH") -> fcsh = norm.substring(6)
            norm.startsWith("ATFCSD") -> fcsd = norm.substring(6)
            norm.startsWith("ATFCSM") -> fcsm = norm.substring(6).toInt()
        }
        super.handle(cmd)
    }

    override fun respond(norm: String): List<String> {
        var req = norm
        var count: Int? = null
        if (req.length % 2 == 1) {
            count = req.last().digitToInt(16)
            req = req.dropLast(1)
        }
        requests += Triple(header, cea, req)
        val sid = req.substring(0, 2).toInt(16)
        val table: Map<String, (Map<String, Any>) -> ByteArray>
        val rx: String
        val addr: Int?
        val target: String
        val ecu = cea
        if (ecu == null) {
            val t = std[header]
            if (t == null || (req !in t && sid != 0x21 && sid != 0x22)) {
                var lines = super.respond(req) // OBD chuẩn (mode 01/09...) như FakeElm
                val c = cra
                if (c != null) lines = lines.filter { it.startsWith(c) }.ifEmpty { listOf("NO DATA") }
                return if (count != null) lines.take(count) else lines
            }
            table = t; rx = "%03X".format(header.toInt(16) + 8); addr = null; target = header
        } else {
            if (header != "750" || ecu !in body) return listOf("NO DATA")
            table = body[ecu]!!; rx = "758"; addr = ecu; target = "750+%02X".format(ecu)
        }
        if (cra != null && cra != rx) return listOf("NO DATA")
        val value = table[req]
        var lines = if (value == null) {
            listOf(sf(addr, rx, byteArrayOf(0x7F, sid.toByte(), 0x31)))
        } else {
            frames(addr, rx, byteArrayOf((sid + 0x40).toByte()) + parseHex(req.substring(2))!! + value(state))
        }
        if (value != null && (target to req) in pending) lines = listOf(sf(addr, rx, byteArrayOf(0x7F, sid.toByte(), 0x78))) + lines
        return if (count != null) lines.take(count) else lines
    }

    private fun pre(addr: Int?) = if (addr != null) byteArrayOf(addr.toByte()) else ByteArray(0)

    private fun sf(addr: Int?, rx: String, payload: ByteArray) = rx + (pre(addr) + byteArrayOf(payload.size.toByte()) + payload).toHex()

    private fun frames(addr: Int?, rx: String, payload: ByteArray): List<String> {
        val p = pre(addr)
        val room = 7 - p.size // byte dữ liệu tối đa của Single Frame
        if (payload.size <= room) return listOf(sf(addr, rx, payload))
        val first = room - 1 // First Frame có 2 byte PCI
        val lines = mutableListOf(
            rx + (p + byteArrayOf((0x10 or (payload.size shr 8)).toByte(), payload.size.toByte()) + payload.copyOfRange(0, first)).toHex(),
        )
        val fcOk = if (addr != null) {
            fcsm == 1 && fcsh == "750" && (fcsd ?: "").startsWith("%02X30".format(addr))
        } else {
            fcsm == 0 || fcsh == header // ELM tự gửi flow control cho địa chỉ chuẩn
        }
        if (!fcOk) return lines // flow control sai -> ECU không gửi tiếp
        var rest = payload.copyOfRange(first, payload.size)
        var seq = 1
        while (rest.isNotEmpty()) {
            val n = minOf(room, rest.size)
            lines += rx + (p + byteArrayOf((0x20 or (seq and 0xF)).toByte()) + rest.copyOfRange(0, n)).toHex()
            rest = rest.copyOfRange(n, rest.size)
            seq++
        }
        return lines
    }
}
