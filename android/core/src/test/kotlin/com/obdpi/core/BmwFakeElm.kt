package com.obdpi.core

/**
 * Xe BMW F/G giả: gateway chặn, chỉ trả lời UDS 0x22 theo địa chỉ mở rộng — port của BmwFakeElm trong tests/fake_elm.py.
 *
 * Chỉ trả lời khi ELM được cấu hình ĐÚNG như xe thật đòi hỏi: ATSH6F1, ATCEA<ecu>, ATCRA = 6<ecu> (hoặc không lọc),
 * và chỉ gửi Consecutive Frame khi flow control tuỳ biến đúng (ATFCSH6F1, ATFCSD<ecu>30..., ATFCSM1).
 * `ecus[addr][did]` = hàm(state) -> dữ liệu sau "62 <DID>"; `state` đổi được giữa các lần chụp.
 */
class BmwFakeElm(
    private val ecus: Map<Int, Map<Int, (Map<String, Any>) -> ByteArray>>,
    state: Map<String, Any> = emptyMap(),
    private val pending: Set<Pair<Int, Int>> = emptySet(), // (ecu, did) trả "7F 22 78" trước phản hồi thật
    responses: Map<String, List<String>> = emptyMap(), // PID OBD thay mặc định (vd. "0902" = VIN BMW)
) : FakeElm(responses) {
    @Volatile
    var state: Map<String, Any> = state

    var header = "7DF"
        private set
    var cea: Int? = null
        private set
    var cra: String? = null
        private set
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
        val ecu = cea
        if (ecu == null) {
            var lines = super.respond(req)
            val c = cra
            if (c != null) lines = lines.filter { it.startsWith(c) }.ifEmpty { listOf("NO DATA") } // ATCRA BMW còn đặt
            return if (count != null) lines.take(count) else lines
        }
        if (header != "6F1" || ecu !in ecus || !req.startsWith("22") || req.length != 6) return listOf("NO DATA")
        val rx = "%03X".format(0x600 + ecu)
        if (cra != null && cra != rx) return listOf("NO DATA")
        val did = req.substring(2).toInt(16)
        val value = ecus[ecu]!![did]
        var lines = if (value == null) {
            listOf(sf(rx, byteArrayOf(0x7F, 0x22, 0x31)))
        } else {
            frames(ecu, rx, byteArrayOf(0x62, (did shr 8).toByte(), did.toByte()) + value(state))
        }
        if (value != null && (ecu to did) in pending) lines = listOf(sf(rx, byteArrayOf(0x7F, 0x22, 0x78))) + lines
        return if (count != null) lines.take(count) else lines
    }

    private fun sf(rx: String, payload: ByteArray) = rx + (byteArrayOf(0xF1.toByte(), payload.size.toByte()) + payload).toHex()

    private fun frames(ecu: Int, rx: String, payload: ByteArray): List<String> {
        if (payload.size <= 6) return listOf(sf(rx, payload)) // 8 byte = F1 + PCI + 6 byte dữ liệu
        val lines = mutableListOf(
            rx + (byteArrayOf(0xF1.toByte(), (0x10 or (payload.size shr 8)).toByte(), payload.size.toByte()) + payload.copyOfRange(0, 5)).toHex(),
        )
        val fcOk = fcsm == 1 && fcsh == "6F1" && (fcsd ?: "").startsWith("%02X30".format(ecu))
        if (!fcOk) return lines // flow control sai -> ECU không gửi tiếp
        var rest = payload.copyOfRange(5, payload.size)
        var seq = 1
        while (rest.isNotEmpty()) {
            val n = minOf(6, rest.size)
            lines += rx + (byteArrayOf(0xF1.toByte(), (0x20 or (seq and 0xF)).toByte()) + rest.copyOfRange(0, n)).toHex()
            rest = rest.copyOfRange(n, rest.size)
            seq++
        }
        return lines
    }
}
