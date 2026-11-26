package com.obdpi.core.elm

import com.obdpi.core.CanFrame
import com.obdpi.core.Clock
import com.obdpi.core.Log
import com.obdpi.core.hex
import com.obdpi.core.obd.Dtc
import com.obdpi.core.obd.Pids
import com.obdpi.core.obd.Vin
import com.obdpi.core.parseHex

/**
 * Giao thức ELM327 (AT command set v1.x–v2.3) + STN extensions — bản Kotlin của src/obdpi/elm/protocol.py.
 *
 * Hai chế độ:
 *  - Query (CAF1): gửi request OBD/UDS, gom phản hồi ISO-TP nhiều frame theo từng ECU.
 *  - Monitor (CAF0 + ATMA/STMA): nghe thụ động bus CAN, có filter để không tràn buffer.
 *
 * AN TOÀN: [Elm327.query] chỉ cho phép các service ĐỌC (whitelist). Clear DTC (0x04), session (0x10),
 * security (0x27), write DID (0x2E), IO control (0x2F), routine (0x31)... đều bị từ chối.
 */
open class ElmException(message: String) : Exception(message)
class ElmTimeout(message: String) : ElmException(message)
class ElmNoData(message: String) : ElmException(message)
class ElmUnsupported(message: String) : ElmException(message) // adapter trả '?'
class NegativeResponse(val service: Int, val nrc: Int) :
    ElmException("Negative response service=0x%02X NRC=0x%02X".format(service, nrc))

/** Từ chối service ghi/điều khiển: obdpi chỉ ĐỌC. */
class ForbiddenService(message: String) : IllegalArgumentException(message)

class HeaderData(val id: Int, val data: ByteArray, val extended: Boolean)

object ElmProtocol {
    val READ_ONLY_SERVICES = setOf(0x01, 0x02, 0x03, 0x06, 0x07, 0x09, 0x0A, 0x19, 0x22)
    val CAN_PROTOCOLS = setOf("6", "7", "8", "9", "A", "B", "C")
    val EXTENDED_PROTOCOLS = setOf("7", "9", "A")
    val STANDARD_PROTOCOLS = setOf("6", "8") // B/C (user CAN) có thể là cả hai -> không ép độ rộng ID

    private val HEX_RE = Regex("^[0-9A-F]+$")
    private val WS = Regex("\\s+")

    fun norm(line: String): String = line.replace(" ", "").uppercase()

    /**
     * Tách 1 dòng (ATH1) thành (CAN ID, data, extended); null nếu dòng hỏng.
     *  - Không dấu cách (ATS0): <ID 3 hoặc 8 hex><data>. ID 11-bit + 2n ký tự -> độ dài lẻ; 29-bit -> chẵn.
     *  - Có dấu cách: kiểm tra cấu trúc token ("7E8 03 41 0D 00", "18DAF110 03 ..." hoặc "18 DA F1 10 03 ...").
     *  - [idLen] (3 hoặc 8) = độ rộng ID theo protocol (ATDPN). Khi biết, dòng không khớp bị loại — nếu không, dòng
     *    11-bit bị rơi 1 ký tự qua Bluetooth (lẻ -> chẵn) sẽ bị đọc nhầm thành frame 29-bit giả.
     */
    fun splitHeaderData(line: String, idLen: Int? = null): HeaderData? {
        val s = line.trim().uppercase()
        if (s.isEmpty()) return null
        val tokens = s.split(WS)
        val ident: String
        val dataHex: String
        val extended: Boolean
        if (tokens.size > 1) {
            if (!tokens.all { HEX_RE.matches(it) }) return null
            val head = tokens[0]
            val rest = tokens.subList(1, tokens.size)
            if ((head.length == 3 || head.length == 8) && rest.all { it.length == 2 }) {
                ident = head
                dataHex = rest.joinToString("")
                extended = head.length == 8
            } else if (tokens.size >= 4 && tokens.all { it.length == 2 }) {
                ident = tokens.subList(0, 4).joinToString("")
                dataHex = tokens.subList(4, tokens.size).joinToString("")
                extended = true
            } else {
                return null
            }
            if (idLen != null && ident.length != idLen) return null
        } else {
            if (!HEX_RE.matches(s)) return null
            val hl = if (idLen != null) {
                if ((s.length - idLen) % 2 != 0) return null
                idLen
            } else {
                if (s.length % 2 == 1) 3 else 8
            }
            if (s.length < hl) return null
            ident = s.substring(0, hl)
            dataHex = s.substring(hl)
            extended = hl == 8
        }
        if (dataHex.length > 16) return null
        val data = parseHex(dataHex) ?: return null
        val id = ident.toLongOrNull(16) ?: return null
        return HeaderData(id.toInt(), data, extended)
    }

    /** Dòng monitor (ATH1 ATCAF0 ATD0) -> CanFrame, hoặc null nếu là thông báo/dòng hỏng. */
    fun parseMonitorLine(line: String, ts: Double, idLen: Int? = null): CanFrame? {
        val p = splitHeaderData(line, idLen) ?: return null
        return CanFrame(ts, p.id, p.data, p.extended)
    }

    fun reassembleIsotp(chunks: List<ByteArray>): ByteArray {
        val first = chunks.first()
        if (first.isEmpty()) return ByteArray(0)
        val b0 = first[0].toInt() and 0xFF
        val pciType = b0 shr 4
        val low = b0 and 0xF
        if (pciType == 0 && low >= 1 && low <= first.size - 1) return first.copyOfRange(1, 1 + low)
        if (pciType == 1 && first.size >= 2) {
            val total = (low shl 8) or (first[1].toInt() and 0xFF)
            val buf = java.io.ByteArrayOutputStream()
            buf.write(first, 2, first.size - 2)
            for (c in chunks.drop(1)) {
                if (c.isNotEmpty() && (c[0].toInt() and 0xFF) shr 4 == 2) buf.write(c, 1, c.size - 1)
            }
            val all = buf.toByteArray()
            return all.copyOf(minOf(total, all.size))
        }
        // adapter không hiển thị PCI
        val buf = java.io.ByteArrayOutputStream()
        for (c in chunks) buf.write(c)
        return buf.toByteArray()
    }

    /** Phản hồi query với ATH1 ATS0 ATCAF1 -> {ecu_id: payload (đã bỏ PCI, đã ghép multi-frame)}. */
    fun parseResponseLines(lines: List<String>, idLen: Int? = null): Map<Int, ByteArray> {
        val frames = LinkedHashMap<Int, MutableList<ByteArray>>()
        for (line in lines) {
            val p = splitHeaderData(line, idLen) ?: continue
            if (p.data.isEmpty()) continue
            frames.getOrPut(p.id) { mutableListOf() } += p.data
        }
        return frames.mapValues { reassembleIsotp(it.value) }
    }

    /** Filter/mask kiểu ELM (ATCF/ATCM) bao trùm mọi ID: mask = các bit mà mọi ID đều giống nhau. */
    fun computeMaskFilter(ids: List<Int>, extended: Boolean = false): Pair<Int, Int> {
        val full = if (extended) 0x1FFFFFFF else 0x7FF
        val base = ids[0]
        var diff = 0
        for (i in ids.drop(1)) diff = diff or (i xor base)
        val mask = full and diff.inv()
        return (base and mask) to mask
    }
}

/** Gom byte thành dòng; nhận biết prompt '>' (ELM sẵn sàng nhận lệnh mới). */
class LineReader {
    private val buf = StringBuilder()

    fun clear() = buf.setLength(0)

    fun feed(data: ByteArray): Pair<List<String>, Boolean> {
        for (b in data) {
            val c = (b.toInt() and 0xFF).toChar()
            if (c != '\u0000') buf.append(c)
        }
        val p = buf.indexOf(">")
        val parts: List<String>
        val prompt: Boolean
        if (p >= 0) {
            val head = buf.substring(0, p)
            buf.delete(0, p + 1)
            parts = head.split('\r', '\n')
            prompt = true
        } else {
            val all = buf.toString().split('\r', '\n')
            buf.setLength(0)
            buf.append(all.last())
            parts = all.dropLast(1)
            prompt = false
        }
        return parts.map { it.trim() }.filter { it.isNotEmpty() } to prompt
    }
}

class Elm327(val link: ByteLink) {
    private val tag = "elm"
    val reader = LineReader()
    val info = LinkedHashMap<String, String>()
    var stSupported = false
        private set
    var stMonitorOk: Boolean? = null // null = chưa thử; false = STFAP/STMA không chạy -> dùng filter ELM
    var protocolNum: String? = null
        private set
    var monitoring = false
        private set
    var monitorCmd = "ATMA"
        private set
    private var header: String? = null
    private var caf = true
    private var elmFilters = false
    private var stFilters = false
    private var stClearCmd: String? = null
    private var pending = mutableListOf<String>()
    private var pendingPrompt = false

    // Dải bitmap PID đọc ĐƯỢC (0x00, 0x20...) và chuỗi bitmap có kết thúc hợp lệ không.
    // Chỉ kết luận "xe không hỗ trợ PID" trong dải đã đọc được — lỗi Bluetooth giữa chừng không tính.
    var pidRangesRead: Set<Int> = emptySet()
        private set
    var pidBitmapComplete = false
        private set

    private fun mono() = Clock.monotonic()

    // ------------------------------------------------------------------ low level

    fun drain(maxS: Double = 0.3) {
        reader.clear()
        val end = mono() + maxS
        while (mono() < end) {
            if (link.read(0.02).isEmpty()) break
        }
        reader.clear()
    }

    fun sendRaw(text: String) = link.write((text + "\r").toByteArray(Charsets.US_ASCII))

    fun readUntilPrompt(timeoutS: Double): List<String> {
        val lines = mutableListOf<String>()
        val end = mono() + timeoutS
        while (true) {
            val remaining = end - mono()
            if (remaining <= 0) throw ElmTimeout("Không nhận được prompt '>' sau %.1fs (đã nhận: %s)".format(timeoutS, lines))
            val (new, prompt) = reader.feed(link.read(minOf(remaining, 0.05)))
            lines += new
            if (prompt) return lines
        }
    }

    fun command(cmd: String, timeoutS: Double = 2.0): List<String> {
        if (monitoring) throw ElmException("Đang ở chế độ monitor — gọi stopMonitor() trước")
        sendRaw(cmd)
        val lines = readUntilPrompt(timeoutS)
        val echo = ElmProtocol.norm(cmd)
        return lines.filter { ElmProtocol.norm(it) != echo && !it.uppercase().startsWith("SEARCHING") }
    }

    fun at(cmd: String, timeoutS: Double = 2.0): List<String> {
        val lines = command("AT$cmd", timeoutS)
        if (lines.isNotEmpty() && lines.last().trim() == "?") throw ElmUnsupported("AT$cmd")
        return lines
    }

    fun atOk(cmd: String, timeoutS: Double = 2.0): Boolean = try {
        at(cmd, timeoutS).any { "OK" in it.uppercase() }
    } catch (_: ElmUnsupported) {
        Log.d(tag, "AT$cmd không được hỗ trợ")
        false
    }

    // ------------------------------------------------------------------ init

    fun initialize(protocol: String = "0", timeoutMs: Int = 200, adaptive: Int = 1): Map<String, String> {
        drain()
        val reset = try {
            command("ATZ", 5.0)
        } catch (_: ElmTimeout) {
            drain(1.0)
            command("ATZ", 5.0)
        }
        Thread.sleep(200)
        drain()
        info["reset"] = reset.joinToString(" ")
        for (c in listOf("E0", "L0", "S0", "H1", "D0", "CAF1")) {
            if (!atOk(c)) Log.w(tag, "Adapter không xác nhận AT$c")
        }
        caf = true
        val st = Math.rint(timeoutMs / 4.0).toInt().coerceIn(1, 255)
        atOk("ST%02X".format(st))
        atOk("AT$adaptive")
        atOk("SP$protocol")
        info["elm"] = at("I").joinToString(" ")
        for ((key, cmd) in listOf("device" to "@1", "voltage" to "RV")) {
            try {
                info[key] = at(cmd).joinToString(" ")
            } catch (_: ElmUnsupported) {
            }
        }
        try {
            val lines = command("STI", 1.0)
            if (lines.isNotEmpty() && lines.last().trim() != "?") {
                stSupported = true
                info["stn"] = lines.joinToString(" ")
            }
        } catch (_: ElmTimeout) {
            drain()
        }
        header = null
        Log.i(tag, "ELM init xong: $info")
        return info
    }

    /** Gửi 0100 để ELM dò/khóa protocol, rồi đọc ATDPN (ví dụ 'A6' = tự dò, CAN 11-bit 500k). */
    fun ensureProtocol(timeoutS: Double = 10.0): String? {
        try {
            query("0100", timeoutS = timeoutS)
        } catch (e: ElmException) {
            Log.w(tag, "0100 thất bại khi dò protocol: ${e.message}")
        }
        try {
            val lines = at("DPN")
            var num = if (lines.isNotEmpty()) ElmProtocol.norm(lines.last()) else ""
            // "A6" = tự dò, đang dùng 6. Protocol A (J1939) báo "A" hoặc "AA" -> chỉ bỏ tiền tố "A" khi dài 2.
            if (num.length == 2 && num[0] == 'A') num = num.substring(1)
            protocolNum = num.ifEmpty { null }
            info["protocol"] = at("DP").joinToString(" ")
            info["protocol_num"] = protocolNum ?: ""
        } catch (_: ElmUnsupported) {
        }
        return protocolNum
    }

    val isCan: Boolean get() = protocolNum?.let { it in ElmProtocol.CAN_PROTOCOLS } ?: true
    val extendedIds: Boolean get() = protocolNum?.let { it in ElmProtocol.EXTENDED_PROTOCOLS } ?: false

    /** Số ký tự hex của CAN ID theo protocol đã chốt (3 / 8), null nếu chưa biết. */
    val idLen: Int?
        get() {
            val p = protocolNum ?: return null
            if (p in ElmProtocol.EXTENDED_PROTOCOLS) return 8
            return if (p in ElmProtocol.STANDARD_PROTOCOLS) 3 else null
        }

    // ------------------------------------------------------------------ query

    private fun defaultHeader() = if (extendedIds) "18DB33F1" else "7DF"

    fun setHeader(h: String?) {
        val target = (h ?: defaultHeader()).uppercase()
        if (target == header) return
        if (header == null && h == null) {
            header = target // sau ATZ header đã là mặc định
            return
        }
        if (!atOk("SH$target")) throw ElmException("ATSH$target thất bại")
        header = target
    }

    /** ATCRA <rx> cho request tuỳ biến (ECU trả lời ở ID không theo quy ước +8); null = về tự động. */
    fun setReceiveAddress(rx: String?) {
        if (!rx.isNullOrEmpty()) {
            atOk("CRA${rx.uppercase()}")
            elmFilters = true
        } else if (elmFilters) {
            atOk("CRA")
            atOk("AR")
            elmFilters = false
        }
    }

    fun setCaf(on: Boolean) {
        if (on != caf) {
            atOk(if (on) "CAF1" else "CAF0")
            caf = on
        }
    }

    fun query(request: String, header: String? = null, timeoutS: Double = 2.0, responseCount: Int? = null): Map<Int, ByteArray> {
        val req = ElmProtocol.norm(request)
        if (req.isEmpty() || req.length % 2 != 0 || parseHex(req) == null) throw IllegalArgumentException("Request không hợp lệ: '$request'")
        val service = req.substring(0, 2).toInt(16)
        if (service !in ElmProtocol.READ_ONLY_SERVICES) {
            throw ForbiddenService("Từ chối service 0x%02X: obdpi chỉ cho phép đọc (read-only)".format(service))
        }
        setCaf(true)
        setHeader(header)
        val cmd = req + (if (responseCount != null && responseCount > 0) Integer.toHexString(responseCount).uppercase() else "")
        val lines = command(cmd, timeoutS)
        return parseOrRaise(lines, req, service)
    }

    private fun parseOrRaise(lines: List<String>, req: String, service: Int): Map<Int, ByteArray> {
        if (lines.isEmpty()) throw ElmNoData("$req: không có phản hồi")
        if (lines.last().trim() == "?") throw ElmUnsupported(req)
        val responses = ElmProtocol.parseResponseLines(lines, idLen)
        if (responses.isEmpty()) throw ElmNoData("$req: ${lines.joinToString(" | ")}")
        val positives = responses.filterValues { it.isNotEmpty() && (it[0].toInt() and 0xFF) == service + 0x40 }
        if (positives.isNotEmpty()) return positives
        val neg = responses.values.firstOrNull { it.size >= 3 && (it[0].toInt() and 0xFF) == 0x7F }
        if (neg != null) throw NegativeResponse(neg[1].toInt() and 0xFF, neg[2].toInt() and 0xFF)
        throw ElmNoData("$req: phản hồi không khớp ${lines.joinToString(" | ")}")
    }

    /** Đọc chuỗi bitmap 0100, 0120, ... Ghi lại dải nào đọc được vào [pidRangesRead]. */
    fun readSupportedPids(): Set<Int> {
        val supported = mutableSetOf<Int>()
        val ranges = mutableSetOf<Int>()
        pidRangesRead = ranges
        pidBitmapComplete = false
        var finished = true
        for (base in 0x00 until 0xE0 step 0x20) {
            if (base != 0 && base !in supported) {
                pidBitmapComplete = true // ECU báo không còn dải tiếp theo -> các PID sau chắc chắn không có
                finished = false
                break
            }
            val resp = try {
                query("01%02X".format(base))
            } catch (e: ElmException) {
                Log.i(tag, "Không đọc được bitmap PID %02X: %s".format(base, e.message))
                finished = false
                break
            }
            var ok = false
            for (payload in resp.values) {
                try {
                    supported += Pids.decodeSupported(base, payload)
                    ok = true
                } catch (_: IllegalArgumentException) {
                }
            }
            if (!ok) {
                finished = false
                break
            }
            ranges += base
        }
        if (finished) pidBitmapComplete = true
        return supported
    }

    /** true nếu bitmap đã cho biết chắc PID này có/không được hỗ trợ. */
    fun pidSupportKnown(pid: Int): Boolean {
        if (pidRangesRead.isEmpty()) return false
        val base = if (pid != 0) ((pid - 1) / 0x20) * 0x20 else 0
        return base in pidRangesRead || (pidBitmapComplete && base > pidRangesRead.max())
    }

    fun readVin(): String? {
        val resp = try {
            query("0902", timeoutS = 4.0)
        } catch (e: ElmException) {
            Log.i(tag, "Không đọc được VIN: ${e.message}")
            return null
        }
        return resp.values.firstNotNullOfOrNull { Vin.extract(it) }
    }

    fun readDtcs(): List<String> {
        val resp = try {
            query("03", timeoutS = 4.0)
        } catch (_: ElmNoData) {
            return emptyList()
        }
        val codes = mutableListOf<String>()
        for (payload in resp.values) {
            val decoded = try {
                Dtc.decode(payload, can = isCan)
            } catch (_: IllegalArgumentException) {
                continue
            }
            for (c in decoded) if (c !in codes) codes += c
        }
        return codes
    }

    // ------------------------------------------------------------------ monitor

    private fun clearFilters() {
        val clear = stClearCmd
        if (stFilters && clear != null) {
            command(clear, 1.0)
            stFilters = false
        }
        if (elmFilters) {
            atOk("CRA")
            atOk("AR")
            elmFilters = false
        }
    }

    private fun setStFilters(ids: List<Int>): Boolean {
        val width = if (extendedIds) 8 else 3
        val mask = if (extendedIds) "1FFFFFFF" else "7FF"
        stClearCmd = null
        for (clearCmd in listOf("STFCP", "STFPC")) {
            val lines = command(clearCmd, 1.0)
            if (lines.isNotEmpty() && lines.last().trim() != "?") {
                stClearCmd = clearCmd
                break
            }
        }
        val clear = stClearCmd ?: return false
        for (addCmd in listOf("STFAP", "STFPA")) {
            var ok = true
            for (i in ids) {
                val lines = command("$addCmd ${hex(i, width)},$mask", 1.0)
                if (lines.isEmpty() || lines.last().trim() == "?") {
                    ok = false
                    break
                }
            }
            if (ok) {
                stFilters = true
                return true
            }
        }
        command(clear, 1.0)
        return false
    }

    /** Bắt đầu nghe bus. ids=null -> không lọc (bắt mọi frame, dễ BUFFER FULL trên bus 500k). */
    fun startMonitor(ids: List<Int>?, useSt: String = "auto") {
        setCaf(false)
        clearFilters()
        var cmd = "ATMA"
        if (!ids.isNullOrEmpty()) {
            val sorted = ids.toSortedSet().toList()
            var stUsed = false
            if (stSupported && stMonitorOk != false && (useSt == "auto" || useSt == "true")) {
                stUsed = setStFilters(sorted)
                if (!stUsed) stMonitorOk = false // nhớ lại, không thử STFAP mỗi chu kỳ hybrid nữa
            }
            val w = if (extendedIds) 8 else 3
            if (stUsed) {
                cmd = "STMA"
            } else if (sorted.size == 1) {
                atOk("CRA${hex(sorted[0], w)}")
                elmFilters = true
            } else {
                val (filt, mask) = ElmProtocol.computeMaskFilter(sorted, extendedIds)
                atOk("CF${hex(filt, w)}")
                atOk("CM${hex(mask, w)}")
                elmFilters = true
                val full = if (extendedIds) 0x1FFFFFFF else 0x7FF
                val bits = Integer.bitCount(mask xor full)
                if (bits > 5) {
                    Log.w(tag, "Filter ELM lỏng: mask ${hex(mask, w)} cho qua tới ${1L shl bits} ID. Nên dùng adapter STN hoặc giảm số ID.")
                }
            }
        }
        monitorCmd = cmd
        startMonitorCmd(cmd)
        if (pendingPrompt && pending.isNotEmpty() && pending.last().trim() == "?") {
            pending = mutableListOf()
            pendingPrompt = false
            monitoring = false
            if (cmd == "STMA") {
                Log.i(tag, "STMA không được hỗ trợ, quay về ATMA + filter ELM (ghi nhớ cho các lần sau)")
                stMonitorOk = false
                startMonitor(ids, useSt = "false")
                return
            }
            throw ElmUnsupported("ATMA (adapter không hỗ trợ monitor)")
        }
    }

    private fun startMonitorCmd(cmd: String) {
        sendRaw(cmd)
        monitoring = true
        pending = mutableListOf()
        pendingPrompt = false
        val end = mono() + 0.1 // đủ để bắt "?" nếu adapter không hỗ trợ lệnh monitor
        while (mono() < end) {
            val (lines, prompt) = reader.feed(link.read(0.03))
            pending += lines
            if (prompt) {
                pendingPrompt = true
                monitoring = false
                break
            }
        }
    }

    /** Monitor bị dừng (BUFFER FULL...) -> chạy lại đúng lệnh cũ, filter vẫn giữ nguyên. */
    fun restartMonitor() = startMonitorCmd(monitorCmd)

    /** (các dòng, prompt_seen). prompt_seen = adapter đã thoát monitor. */
    fun readMonitor(timeoutS: Double): Pair<List<String>, Boolean> {
        if (pending.isNotEmpty() || pendingPrompt) {
            val out = pending to pendingPrompt
            pending = mutableListOf()
            pendingPrompt = false
            return out
        }
        val (lines, prompt) = reader.feed(link.read(timeoutS))
        if (prompt) monitoring = false
        return lines to prompt
    }

    /**
     * Dừng monitor (gửi 1 ký tự) và TRẢ VỀ các dòng còn lại (frame nhận trước prompt — đừng bỏ).
     * Không gửi CR khi adapter đã ở prompt vì CR trống = lặp lại lệnh trước (sẽ chạy ATMA lần nữa).
     */
    fun stopMonitor(timeoutS: Double = 1.0): List<String> {
        val lines = pending
        pending = mutableListOf()
        pendingPrompt = false
        if (!monitoring) return lines
        link.write(byteArrayOf('\r'.code.toByte()))
        try {
            lines += readUntilPrompt(timeoutS)
        } catch (_: ElmTimeout) {
            drain()
        }
        monitoring = false
        return lines
    }

    /** Chuyển từ monitor sang query. Trả về các dòng monitor còn sót (frame thật — đừng bỏ). */
    fun enterQueryMode(): List<String> {
        val lines = stopMonitor()
        drain(0.05) // một số adapter còn xả vài byte sau prompt -> dọn trước khi gửi lệnh
        clearFilters()
        setCaf(true)
        return lines
    }

    fun close() {
        try {
            if (monitoring) stopMonitor(0.5)
        } catch (_: Exception) {
        }
        link.close()
    }
}
