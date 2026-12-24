package com.obdpi.core

import com.obdpi.core.elm.ByteLink
import com.obdpi.core.elm.LinkException
import java.io.File

/**
 * ELM327 giả lập ở mức byte — port của tests/fake_elm.py (đủ hành vi để test driver không cần adapter thật).
 * Định dạng giống ELM327 v2.3 với ATE0 ATL0 ATS0 ATH1: mỗi dòng "<ID><PCI><data>", kết thúc "\r\r>".
 */
open class FakeElm(
    responses: Map<String, List<String>> = emptyMap(),
    monitorFrames: List<String>? = null,
    private val bufferFullEvery: Int? = null,
    private val st: Boolean = false,
    private val failOpen: Boolean = false,
    private val dpn: String = "A6",
) : ByteLink {
    private val responses = DEFAULT_RESPONSES + responses
    private val monitorFrames = monitorFrames ?: DEFAULT_MONITOR
    private val rx = StringBuilder()
    private val inbuf = StringBuilder()
    val sent = mutableListOf<String>()
    private var echo = true

    @Volatile
    private var monitoring = false
    private var monCount = 0

    @Volatile
    private var opened = false

    override fun open() {
        if (failOpen) throw LinkException("fake: không mở được")
        opened = true
    }

    override fun close() {
        opened = false
    }

    override fun describe() = "fake://elm"

    @Synchronized
    override fun write(data: ByteArray) {
        if (!opened) throw LinkException("fake: chưa mở")
        if (monitoring) { // ký tự bất kỳ dừng monitor
            monitoring = false
            rx.append("STOPPED\r\r>")
            return
        }
        inbuf.append(String(data, Charsets.US_ASCII))
        while (true) {
            val p = inbuf.indexOf("\r")
            if (p < 0) break
            val line = inbuf.substring(0, p)
            inbuf.delete(0, p + 1)
            handle(line.trim().uppercase())
        }
    }

    override fun read(timeoutS: Double): ByteArray {
        synchronized(this) {
            if (!opened) throw LinkException("fake: đã đóng")
            if (monitoring && rx.isEmpty() && monitorFrames.isNotEmpty()) {
                Thread.sleep(2) // ~2000 frame/s: sát bus 500k thật, không bắn vô hạn
                val lines = mutableListOf<String>()
                for (i in 0 until 4) {
                    monCount++
                    if (bufferFullEvery != null && monCount % bufferFullEvery == 0) {
                        monitoring = false
                        rx.append((lines + "BUFFER FULL").joinToString("\r")).append("\r\r>")
                        lines.clear()
                        break
                    }
                    lines += monitorFrames[monCount % monitorFrames.size]
                }
                if (lines.isNotEmpty()) rx.append(lines.joinToString("\r")).append("\r")
            }
            if (rx.isNotEmpty()) {
                val out = rx.toString().toByteArray(Charsets.US_ASCII)
                rx.setLength(0)
                return out
            }
        }
        Thread.sleep(minOf((timeoutS * 1000).toLong(), 2L).coerceAtLeast(1))
        return ByteArray(0)
    }

    protected open fun handle(cmd: String) {
        sent += cmd
        val norm = cmd.replace(" ", "")
        var out = if (echo) mutableListOf(cmd) else mutableListOf()
        when {
            norm == "ATZ" -> {
                echo = true
                out += listOf("", "ELM327 v2.3")
            }
            norm == "ATE0" -> {
                echo = false
                out = mutableListOf(cmd, "OK")
            }
            norm == "ATMA" || norm == "STMA" -> {
                if (norm == "STMA" && !st) {
                    out += "?"
                } else {
                    monitoring = true
                    if (out.isNotEmpty()) rx.append(out.joinToString("\r")).append("\r")
                    return
                }
            }
            norm == "ATI" -> out += "ELM327 v2.3"
            norm == "AT@1" -> out += "OBDII to RS232 Interpreter"
            norm == "ATRV" -> out += "12.6V"
            norm == "ATDPN" -> out += dpn
            norm == "ATDP" -> out += "AUTO, ISO 15765-4 (CAN 11/500)"
            norm == "STI" -> out += if (st) "STN2255 v5.10.3" else "?"
            norm.startsWith("ST") -> out += if (st) "OK" else "?"
            norm.startsWith("AT") -> out += "OK"
            else -> out += respond(norm)
        }
        rx.append(out.joinToString("\r")).append("\r\r>")
    }

    protected open fun respond(norm: String): List<String> {
        val key = if (norm in responses || norm.length % 2 == 0) norm else norm.dropLast(1) // bỏ "response count"
        return responses[key] ?: listOf("NO DATA")
    }

    companion object {
        const val TEST_VIN = "KNADE1234P1234567"

        private fun single(ecu: String, vararg data: Int): String =
            ecu + (byteArrayOf(data.size.toByte()) + ByteArray(data.size) { data[it].toByte() }).toHex()

        private fun bitmap(base: Int, pids: List<Int>): String {
            var bits = 0L
            for (p in pids) bits = bits or (1L shl (31 - (p - base - 1)))
            return single("7E8", 0x41, base, ((bits shr 24) and 0xFF).toInt(), ((bits shr 16) and 0xFF).toInt(),
                ((bits shr 8) and 0xFF).toInt(), (bits and 0xFF).toInt())
        }

        fun vinFrames(vin: String): List<String> {
            val payload = byteArrayOf(0x49, 0x02, 0x01) + vin.toByteArray(Charsets.US_ASCII) // 20 byte -> FF + 2 CF
            val first = byteArrayOf(0x10, payload.size.toByte()) + payload.copyOfRange(0, 6)
            val c1 = byteArrayOf(0x21) + payload.copyOfRange(6, 13)
            val c2 = byteArrayOf(0x22) + payload.copyOfRange(13, 20)
            return listOf(first, c1, c2).map { "7E8" + it.toHex() }
        }

        val DEFAULT_RESPONSES: Map<String, List<String>> = mapOf(
            "0100" to listOf(bitmap(0x00, listOf(0x04, 0x05, 0x0C, 0x0D, 0x0F, 0x11, 0x20))),
            "0120" to listOf(bitmap(0x20, listOf(0x40))),
            "0140" to listOf(bitmap(0x40, listOf(0x42, 0x5A))),
            "010C" to listOf(single("7E8", 0x41, 0x0C, 0x1A, 0xF8)), // 0x1AF8/4 = 1726 rpm
            "010D" to listOf(single("7E8", 0x41, 0x0D, 0x00)),
            "0105" to listOf(single("7E8", 0x41, 0x05, 0x82)),
            "0111" to listOf(single("7E8", 0x41, 0x11, 0x33)),
            "015A" to listOf(single("7E8", 0x41, 0x5A, 0x40)), // 25.1 %
            "0142" to listOf(single("7E8", 0x41, 0x42, 0x30, 0x70)),
            "0902" to vinFrames(TEST_VIN),
            "03" to listOf(single("7E8", 0x43, 0x02, 0x01, 0x33, 0x01, 0x00)), // P0133, P0100
            "22F010" to listOf(single("7E8", 0x62, 0xF0, 0x10, 0xFF, 0x4C)), // signed 0xFF4C = -180
            "22F011" to listOf(single("7E8", 0x7F, 0x22, 0x31)), // NRC requestOutOfRange
        )

        val DEFAULT_MONITOR = listOf(
            "0C0" + "7CFC0A0000000003", // STEERING: -90.0 deg
            "1A0" + "4B01000000000000", // PEDALS: accel 30 %, brake pressed
            "2B0" + "0201000000000000", // TRANSMISSION: N, parking brake
            "3C0" + "F80C000000000000", // ENGINE: 830 rpm
        )
    }
}

/** Thư mục gốc của repo (truyền từ Gradle) — test đọc CÙNG config/ dbc/ docs/ với bản Python. */
object Repo {
    val root: File = File(System.getProperty("obdpi.repoRoot") ?: "../..").absoluteFile
    fun file(path: String) = File(root, path)
}
