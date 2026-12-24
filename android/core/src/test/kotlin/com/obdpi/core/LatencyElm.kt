package com.obdpi.core

import com.obdpi.core.elm.ByteLink
import com.obdpi.core.elm.LinkException
import java.util.concurrent.atomic.AtomicInteger

/** Trạng thái xe, sống qua các lần kết nối lại. [frames]: CAN ID -> (chu kỳ s, 16 ký tự hex). */
class Car(
    @Volatile var ignition: Boolean = true,
    responses: Map<String, List<String>> = emptyMap(),
    val frames: Map<Int, Pair<Double, String>> = emptyMap(),
) {
    val responses = FakeElm.DEFAULT_RESPONSES + responses
    val opens = AtomicInteger()
}

/**
 * ELM327 giả lập CÓ ĐỘ TRỄ + khoá điện bật/tắt được — port của tests/latency_elm.py.
 *
 * FakeElm trả lời tức thì và xe luôn nổ máy, nên không lộ các lỗi chỉ có trên xe thật. Ở đây:
 *  - mỗi lệnh AT mất [atS], mỗi request OBD mất [obdS] (thật ~20-50 ms qua Bluetooth);
 *  - khoá điện tắt: protocol tự dò -> "SEARCHING..." trong [searchS] rồi UNABLE TO CONNECT; protocol cố định -> NO DATA;
 *  - ký tự bất kỳ gửi tới lúc ELM đang bận sẽ cắt lệnh đang chạy ("STOPPED"), phần còn lại được đọc như lệnh mới.
 */
class LatencyElm(
    private val car: Car,
    private val atS: Double = 0.01,
    @Volatile var obdS: Double = 0.02,
    private val searchS: Double = 0.4,
) : ByteLink {
    private val out = ArrayDeque<Pair<Double, String>>()
    private val inbuf = StringBuilder()
    private var busyUntil = 0.0 // chỉ request OBD mới bị ký tự lạ cắt ngang
    private var monFrom: Double? = null
    private var echo = true
    private var proto = "0"
    private var auto = true

    @Volatile
    private var opened = false

    override fun open() {
        opened = true
        car.opens.incrementAndGet()
    }

    override fun close() {
        opened = false
    }

    override fun describe() = "fake://latency"

    private fun emit(delay: Double, text: String) {
        out.addLast(maxOf(Clock.monotonic() + delay, out.lastOrNull()?.first ?: 0.0) to text)
    }

    @Synchronized
    override fun write(data: ByteArray) {
        if (!opened) throw LinkException("fake: chưa mở")
        var text = String(data, Charsets.US_ASCII)
        val now = Clock.monotonic()
        if (monFrom != null) {
            pump(now)
            monFrom = null
            emit(atS, "STOPPED\r\r>")
            return
        }
        if (now < busyUntil) {
            busyUntil = 0.0
            out.clear()
            emit(atS, "STOPPED\r\r>")
            text = text.drop(1)
        }
        inbuf.append(text)
        while (true) {
            val p = inbuf.indexOf("\r")
            if (p < 0) break
            val line = inbuf.substring(0, p)
            inbuf.delete(0, p + 1)
            handle(line.replace(" ", "").uppercase())
        }
    }

    private fun handle(cmd: String) {
        var delay = atS
        var lines = listOf("OK")
        when {
            cmd == "ATZ" -> {
                echo = true
                proto = "0"
                auto = true
                lines = listOf("", "ELM327 v2.3")
            }
            cmd == "ATI" -> lines = listOf("ELM327 v2.3")
            cmd.startsWith("ATSP") -> {
                proto = cmd.drop(4)
                auto = proto == "0"
            }
            cmd == "ATDPN" -> lines = listOf((if (auto) "A" else "") + proto)
            cmd == "ATDP" -> lines = listOf(if (proto == "0") "AUTO" else "ISO 15765-4 (CAN 11/500)")
            cmd == "ATRV" -> lines = listOf("12.6V")
            cmd.startsWith("ST") -> lines = listOf("?")
            cmd == "ATMA" -> {
                monFrom = Clock.monotonic() + atS
                return
            }
            !cmd.startsWith("AT") -> {
                val r = obd(cmd)
                delay = r.first
                lines = r.second
                busyUntil = Clock.monotonic() + delay
            }
        }
        emit(delay, ((if (echo) listOf(cmd) else emptyList()) + lines).joinToString("\r") + "\r\r>")
        if (cmd == "ATE0") echo = false
    }

    private fun obd(cmd: String): Pair<Double, List<String>> {
        if (!car.ignition) {
            // đang tự dò: mất ECU thì ELM dò lại từ đầu
            return if (auto) searchS to listOf("SEARCHING...", "UNABLE TO CONNECT") else 0.05 to listOf("NO DATA")
        }
        if (proto == "0") proto = "6"
        val key = if (cmd.length % 2 == 0) cmd else cmd.dropLast(1) // bỏ số "response count"
        return obdS to (car.responses[key] ?: listOf("NO DATA"))
    }

    private fun pump(now: Double) {
        val start = monFrom ?: return
        if (now <= start) return
        monFrom = now
        if (!car.ignition) return
        for ((id, f) in car.frames) {
            repeat((now / f.first).toLong().minus((start / f.first).toLong()).toInt()) { emit(0.0, "%03X%s\r".format(id, f.second)) }
        }
    }

    override fun read(timeoutS: Double): ByteArray {
        val end = Clock.monotonic() + timeoutS
        while (true) {
            if (!opened) throw LinkException("fake: đã đóng")
            val now = Clock.monotonic()
            val got = StringBuilder()
            synchronized(this) {
                pump(now)
                while (out.isNotEmpty() && out.first().first <= now) got.append(out.removeFirst().second)
            }
            if (got.isNotEmpty() || now >= end) return got.toString().toByteArray(Charsets.US_ASCII)
            Thread.sleep(1)
        }
    }
}
