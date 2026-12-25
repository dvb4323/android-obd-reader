package com.obdpi.core.transport

import com.obdpi.core.Clock
import com.obdpi.core.LinkState
import com.obdpi.core.LinkStatus
import com.obdpi.core.Log
import com.obdpi.core.SignalUpdate
import com.obdpi.core.Sink
import com.obdpi.core.VehicleInfo
import com.obdpi.core.config.ConfigError
import com.obdpi.core.config.ElmConfig
import com.obdpi.core.config.PollRequestConfig
import com.obdpi.core.elm.ByteLink
import com.obdpi.core.elm.DefaultLinkFactory
import com.obdpi.core.elm.Elm327
import com.obdpi.core.elm.ElmException
import com.obdpi.core.elm.ElmNoData
import com.obdpi.core.elm.ElmProtocol
import com.obdpi.core.elm.ElmTimeout
import com.obdpi.core.elm.ElmUnsupported
import com.obdpi.core.elm.IncompleteResponse
import com.obdpi.core.elm.LinkFactory
import com.obdpi.core.elm.NegativeResponse
import com.obdpi.core.obd.DtcDatabase
import com.obdpi.core.obd.Pids
import com.obdpi.core.obd.Vin
import com.obdpi.core.parseHex
import com.obdpi.core.toHex
import com.obdpi.core.vehicle.Vehicles
import java.io.IOException

/** Một yêu cầu poll đã kiểm tra (PID Mode 01 hoặc request tuỳ biến UDS 0x22). */
class PollRequest(val cfg: PollRequestConfig) {
    val every = cfg.every
    var failures = 0
    var disabledUntil = 0.0
    var unsupported = false

    // Dòng PID dự phòng (cùng `signal` với một dòng đứng trước mà xe hỗ trợ) -> không chạy. Ví dụ 5A rồi 49 cho
    // accel_pct: xe có 5A thì bỏ 49; xe không có 5A (nhiều xe Toyota) thì dùng 49.
    var shadowed = false
    var multiFrame = false // phản hồi dài hơn 1 frame -> không dùng "response count = 1" nữa
        private set
    val extAddr: Int? = cfg.extAddr?.toIntOrNull(16)
    val extRx: Int? = cfg.extRx?.toIntOrNull(16)
    val pid: Int?
    val signal: String
    val request: String
    val label: String
    private val prefix: ByteArray

    init {
        if (cfg.pid != null) {
            val p = cfg.pid!!.toIntOrNull(16) ?: throw ConfigError("PID ${cfg.pid} không phải hex")
            val def = Pids.ALL[p] ?: throw ConfigError("PID ${cfg.pid} chưa có trong bảng PID")
            pid = p
            signal = cfg.signal ?: def.signal
            request = "01%02X".format(p)
            label = "pid:%02X".format(p)
            prefix = ByteArray(0)
        } else {
            pid = null
            request = (cfg.request ?: "").replace(" ", "").uppercase()
            val raw = parseHex(request) ?: throw ConfigError("request không phải hex: ${cfg.request}")
            if (raw.isEmpty() || (raw[0].toInt() and 0xFF) !in ElmProtocol.READ_ONLY_SERVICES) {
                throw ConfigError("request $request: chỉ cho phép service đọc ${ElmProtocol.READ_ONLY_SERVICES.sorted()}")
            }
            signal = cfg.signal ?: cfg.name ?: request
            val defaultPrefix = byteArrayOf(((raw[0].toInt() and 0xFF) + 0x40).toByte()) + raw.copyOfRange(1, raw.size)
            prefix = cfg.responsePrefix?.let { parseHex(it.replace(" ", "")) } ?: defaultPrefix
            val ext = extAddr?.let { ":%02X".format(it) } ?: ""
            label = "uds:${cfg.header ?: "default"}$ext:$request"
        }
    }

    /** Các dòng cùng khoá này hỏi ĐÚNG MỘT câu tới ĐÚNG MỘT ECU -> trong 1 vòng poll chỉ gửi 1 lần (xem [execute]). */
    val queryKey: List<Any?> = listOf(
        request,
        if (pid != null) null else cfg.header,
        if (pid != null) null else cfg.rx,
        extAddr,
        extRx,
    )

    // Mỗi request tự đặt bộ lọc nhận của mình (driver nhớ giá trị cũ nên poll liên tiếp cùng ECU không tốn lệnh AT).
    private fun queryElm(elm: Elm327, fast: Boolean): Map<Int, ByteArray> {
        elm.setReceiveAddress(if (pid == null) cfg.rx else null)
        val header = if (pid == null) cfg.header else null
        val count = if (fast && !multiFrame) 1 else null
        return try {
            elm.query(request, header = header, responseCount = count, extAddr = extAddr, extRx = extRx)
        } catch (e: IncompleteResponse) {
            if (count == null) throw e
            // "response count = 1" cắt mất phần sau của phản hồi nhiều frame -> nhớ lại và đọc đầy đủ
            multiFrame = true
            elm.drain(0.1)
            elm.query(request, header = header, extAddr = extAddr, extRx = extRx)
        }
    }

    /**
     * [cache] = kết quả các câu hỏi đã gửi trong vòng poll này (cả lỗi): một câu `21xx` của Toyota trả về nhiều tín hiệu
     * (cần số, phanh...) -> mỗi dòng poll đọc một phần của cùng một phản hồi, ECU chỉ bị hỏi một lần.
     */
    private fun query(elm: Elm327, fast: Boolean, cache: MutableMap<List<Any?>, Any>?): Map<Int, ByteArray> {
        cache?.get(queryKey)?.let { hit ->
            if (hit is Exception) throw hit
            @Suppress("UNCHECKED_CAST")
            return hit as Map<Int, ByteArray>
        }
        val resp = try {
            queryElm(elm, fast)
        } catch (e: Exception) {
            if (e is ElmNoData || e is NegativeResponse || e is ElmUnsupported || e is IllegalArgumentException) cache?.put(queryKey, e)
            throw e
        }
        cache?.put(queryKey, resp)
        return resp
    }

    fun execute(elm: Elm327, fast: Boolean, cache: MutableMap<List<Any?>, Any>? = null): List<SignalUpdate> {
        val ts = Clock.epoch()
        if (pid != null) {
            val resp = query(elm, fast, cache)
            val value = Pids.rescale(Pids.decodeResponse(pid, pick(resp)), cfg.calib)
            return listOf(SignalUpdate(signal, value, ts, label))
        }
        val c = cfg
        val resp = query(elm, fast, cache)
        val payload = resp.values.firstOrNull { it.size >= prefix.size && it.copyOfRange(0, prefix.size).contentEquals(prefix) }
            ?: throw ElmNoData("$label: không có payload bắt đầu bằng ${prefix.toHex()}")
        val data = payload.copyOfRange(prefix.size, payload.size)
        if (data.size < c.byte + c.length) throw ElmNoData("$label: payload quá ngắn (${data.toHex()})")
        var raw = 0L
        for (i in 0 until c.length) raw = (raw shl 8) or (data[c.byte + i].toLong() and 0xFF)
        if (c.signed && (raw ushr (8 * c.length - 1)) and 1L == 1L) raw -= 1L shl (8 * c.length)
        val value: Any? = when {
            c.bit != null -> (raw ushr c.bit!!) and 1L == 1L
            c.map != null -> c.map!![raw.toInt()] ?: "UNKNOWN"
            else -> raw * c.scale + c.offset
        }
        return listOf(SignalUpdate(signal, value, ts, label))
    }

    private fun pick(resp: Map<Int, ByteArray>): ByteArray {
        for (ecu in DIAG_RESPONSE_ECUS) resp[ecu]?.let { return it }
        return resp[resp.keys.min()]!!
    }

    companion object {
        private val DIAG_RESPONSE_ECUS = listOf(0x7E8, 0x7E9, 0x7EA, 0x7EB)
    }
}

/**
 * Transport ELM327 (Vgate iCar Pro 2S / OBDLink / clone) — bản Kotlin của src/obdpi/transports/elm.py.
 *
 *  monitor : nghe CAN thụ động (ATMA/STMA) với filter = các ID trong DBC mapping (Path A).
 *  poll    : chỉ poll PID/UDS (Path B — xe có gateway). `fast_response` -> mỗi PID ~20-50 ms.
 *  hybrid  : xen kẽ monitor (hybrid_monitor_ms) và 1 vòng poll. Chưa có ID nào để lọc thì tự chạy như poll
 *            (nghe cả bus mỗi chu kỳ gây BUFFER FULL).
 */
class ElmTransport(
    val cfg: ElmConfig,
    monitorIds: List<Int> = emptyList(),
    private val linkFactory: LinkFactory = DefaultLinkFactory,
) : Transport("elm") {
    val monitorIds: List<Int>

    // Dựng (và kiểm tra) MỌI request ngay từ đầu, kể cả ở mode monitor: nếu xe không phải CAN, loop chuyển sang poll
    // — lỗi config lúc đó sẽ làm chết thread giữa chừng thay vì báo ngay khi khởi động.
    private val allRequests: List<PollRequest> = cfg.poll.map { PollRequest(it) }
    var requests: List<PollRequest> = if (cfg.mode == "poll" || cfg.mode == "hybrid") allRequests else emptyList()
        private set

    @Volatile
    private var link: ByteLink? = null
    private val dtcDb by lazy { DtcDatabase() }
    private var round = 0L
    private var lastRestartWarn = -1e9
    private var idLen: Int? = null
    private var lastRoundM: Double? = null

    /** EMA thời gian 1 chu kỳ poll (hybrid: gồm cả cửa sổ monitor). */
    var roundS: Double? = null
        private set

    init {
        val extra = cfg.monitorIds.map {
            it.replace(" ", "").toIntOrNull(16) ?: throw ConfigError("transport.elm.monitor_ids phải là hex: ${cfg.monitorIds}")
        }
        this.monitorIds = (monitorIds + extra).toSortedSet().toList()
        for (k in listOf("connects", "disconnects", "frames", "monitor_lines", "parse_errors", "buffer_full", "bus_errors",
            "monitor_restarts", "poll_ok", "poll_fail")) stat(k, 0L)
        stat("mode", cfg.mode)
        stat("adapter", emptyMap<String, String>())
        if (cfg.mode == "monitor" && this.monitorIds.isEmpty() && !cfg.monitorAll) {
            Log.w(TAG, "Chưa có CAN ID nào trong DBC mapping -> monitor KHÔNG lọc (dễ BUFFER FULL). " +
                "Dùng cho reverse-engineer; khi chạy thật hãy cấu hình decoder.signals.")
        } else if (cfg.mode == "hybrid" && this.monitorIds.isEmpty() && !cfg.monitorAll) {
            Log.i(TAG, "hybrid: chưa có CAN ID để lọc -> chỉ poll PID. Sau Phase 2, khai báo decoder.signals để bật monitor.")
        }
    }

    override fun interrupt() {
        try {
            link?.close()
        } catch (_: IOException) {
        }
    }

    // ------------------------------------------------------------------ main loop

    override fun run(sink: Sink) {
        var backoff = cfg.reconnectMinS
        while (!stopping) {
            val l = try {
                linkFactory.create(cfg.link)
            } catch (e: IOException) { // thiếu quyền Bluetooth, MAC sai... -> báo lý do, thử lại sau
                inc("disconnects")
                Log.w(TAG, "Không tạo được kết nối: ${e.message} — thử lại sau ${backoff.toInt()}s")
                sink.accept(LinkStatus(LinkState.DOWN, e.message ?: e.javaClass.simpleName))
                if (waitStop(backoff)) break
                backoff = minOf(backoff * 2, cfg.reconnectMaxS)
                continue
            }
            link = l
            sink.accept(LinkStatus(LinkState.CONNECTING, l.describe()))
            var elm: Elm327? = null
            try {
                l.open()
                if (stopping) break
                val e = Elm327(l)
                elm = e
                val info = e.initialize(cfg.protocol, cfg.timeoutMs, cfg.adaptiveTiming)
                e.ensureProtocol()
                idLen = e.idLen
                lastRoundM = null
                stat("adapter", LinkedHashMap(info))
                inc("connects")
                sink.accept(vehicleInfo(e))
                sink.accept(LinkStatus(LinkState.UP, "${l.describe()} ${info["elm"] ?: ""} ${info["protocol"] ?: ""}".trim()))
                backoff = cfg.reconnectMinS
                loop(e, sink)
            } catch (ex: Exception) {
                if (ex !is IOException && ex !is ElmException) throw ex // bug thật -> Transport.safeRun -> onFatal
                if (stopping) break
                inc("disconnects")
                Log.w(TAG, "Mất kết nối ELM (${l.describe()}): ${ex.message} — thử lại sau ${backoff.toInt()}s")
                sink.accept(LinkStatus(LinkState.DOWN, ex.message ?: ex.javaClass.simpleName))
            } finally {
                try {
                    if (elm != null) elm.close() else l.close()
                } catch (_: Exception) {
                }
                link = null
            }
            if (stopping) break
            if (waitStop(backoff)) break
            backoff = minOf(backoff * 2, cfg.reconnectMaxS)
        }
        sink.accept(LinkStatus(LinkState.DOWN, "stopped"))
    }

    private fun vehicleInfo(elm: Elm327): VehicleInfo {
        for (req in allRequests) req.unsupported = false // mỗi lần kết nối lại đánh giá từ đầu
        var info = VehicleInfo(adapter = LinkedHashMap(elm.info), protocol = elm.info["protocol"])
        if (!cfg.readVehicleInfo) {
            applyFallbacks()
            return info
        }
        try {
            try {
                val supported = elm.readSupportedPids()
                info = info.copy(supportedPids = supported.sorted().map { "%02X".format(it) })
                for (req in allRequests) {
                    val p = req.pid ?: continue
                    // Chỉ kết luận "không hỗ trợ" khi bitmap của dải chứa PID đó đã đọc được thật sự.
                    if (p !in supported && elm.pidSupportKnown(p)) {
                        req.unsupported = true
                        Log.w(TAG, "Xe không hỗ trợ PID %02X (%s) -> bỏ qua".format(p, req.signal))
                    }
                }
            } finally {
                applyFallbacks()
            }
            val vin = elm.readVin()
            info = info.copy(
                vin = vin,
                vinDecoded = vin?.let { Vin.decode(it) },
                dtcs = elm.readDtcs().map { dtcDb.describe(it).toMap() },
            )
        } catch (e: ElmTimeout) {
            throw e
        } catch (e: ElmException) {
            Log.i(TAG, "Đọc thông tin xe không đầy đủ: ${e.message}")
        }
        if (cfg.fingerprints.isNotEmpty()) {
            // Tự nhận xe: hỏi vân tay các hồ sơ (chỉ câu được phép theo VIN vừa đọc, xem Vehicles.sendableProbes)
            val probes = Vehicles.probesToSend(cfg.fingerprints, info.vin)
            info = info.copy(fingerprint = Vehicles.runProbes(elm, probes))
        }
        return info
    }

    /**
     * Nhiều dòng PID cùng `signal`: chỉ chạy dòng ĐẦU TIÊN mà xe hỗ trợ, các dòng sau là dự phòng.
     * Chưa đọc được bitmap (không biết xe có gì) -> chạy dòng đầu như cũ.
     */
    private fun applyFallbacks() {
        val groups = LinkedHashMap<String, MutableList<PollRequest>>()
        for (req in allRequests) {
            req.shadowed = false
            if (req.pid != null) groups.getOrPut(req.signal) { mutableListOf() } += req
        }
        for ((signal, reqs) in groups) {
            if (reqs.size < 2) continue
            val chosen = reqs.firstOrNull { !it.unsupported }
            for (r in reqs) r.shadowed = r !== chosen && !r.unsupported
            if (chosen != null && chosen !== reqs[0]) {
                val skipped = reqs.subList(0, reqs.indexOf(chosen)).joinToString { "%02X".format(it.pid) }
                Log.i(TAG, "%s: xe không có PID %s -> dùng PID %02X".format(signal, skipped, chosen.pid))
            }
        }
    }

    private fun loop(elm: Elm327, sink: Sink) {
        var mode = cfg.mode
        if ((mode == "monitor" || mode == "hybrid") && !elm.isCan) {
            Log.e(TAG, "Protocol ${elm.protocolNum} không phải CAN -> không thể monitor, chuyển sang poll")
            mode = "poll"
            requests = allRequests
        } else if (mode == "hybrid" && monitorIds.isEmpty() && !cfg.monitorAll) {
            mode = "poll"
        }
        stat("active_mode", mode)
        when (mode) {
            "monitor" -> monitor(elm, sink, windowS = null)
            "poll" -> while (!stopping) pollRound(elm, sink)
            else -> {
                val window = cfg.hybridMonitorMs / 1000.0
                while (!stopping) {
                    monitor(elm, sink, windowS = window)
                    handleLines(elm.enterQueryMode(), sink)
                    pollRound(elm, sink)
                }
            }
        }
    }

    // ------------------------------------------------------------------ monitor

    private fun monitor(elm: Elm327, sink: Sink, windowS: Double?) {
        val ids = if (cfg.monitorAll || monitorIds.isEmpty()) null else monitorIds
        val start = Clock.monotonic() // tính cả thời gian khởi động monitor vào cửa sổ hybrid
        elm.startMonitor(ids, cfg.useStFilters)
        var lastFrame = Clock.monotonic()
        var noData = false
        val restarts = ArrayDeque<Double>()
        while (!stopping) {
            val nowM = Clock.monotonic()
            val (lines, prompt) = elm.readMonitor(0.05)
            if (handleLines(lines, sink)) {
                lastFrame = Clock.monotonic()
                if (noData) {
                    noData = false
                    sink.accept(LinkStatus(LinkState.UP, "bus hoạt động trở lại"))
                }
            } else if (!noData && Clock.monotonic() - lastFrame > cfg.noDataTimeoutS) {
                noData = true
                sink.accept(LinkStatus(LinkState.NO_DATA, "không có frame CAN (xe tắt máy? filter sai? gateway?)"))
            }
            if (prompt) {
                inc("monitor_restarts")
                while (restarts.isNotEmpty() && nowM - restarts.first() >= 10) restarts.removeFirst()
                restarts.addLast(nowM)
                if (restarts.size >= 5 && nowM - lastRestartWarn > 30) {
                    lastRestartWarn = nowM
                    Log.w(TAG, "Monitor bị dừng liên tục (${statLong("monitor_restarts")} lần, buffer_full=${statLong("buffer_full")}) " +
                        "-> giảm số ID hoặc dùng adapter STN")
                }
                if (windowS != null && Clock.monotonic() - start >= windowS) break
                if (restarts.count { nowM - it < 1.0 } >= 5) { // chống "restart storm" dồn lệnh vào adapter
                    inc("restart_backoffs")
                    if (waitStop(0.2)) break
                    elm.drain(0.05)
                }
                elm.restartMonitor()
            }
            if (windowS != null && Clock.monotonic() - start >= windowS) break
        }
        handleLines(elm.stopMonitor(), sink) // frame nhận trước prompt cũng là dữ liệu thật
    }

    private fun handleLines(lines: List<String>, sink: Sink): Boolean {
        val ts = Clock.epoch()
        var got = false
        var frames = 0L
        for (line in lines) {
            val frame = ElmProtocol.parseMonitorLine(line, ts, idLen)
            if (frame != null) {
                frames++
                got = true
                sink.accept(frame)
            } else {
                classify(line)
            }
        }
        if (lines.isNotEmpty()) inc("monitor_lines", lines.size.toLong())
        if (frames > 0) inc("frames", frames)
        return got
    }

    private fun classify(line: String) {
        val u = line.uppercase()
        when {
            "BUFFER FULL" in u -> inc("buffer_full")
            "ERROR" in u -> inc("bus_errors")
            u != "STOPPED" && u != "OK" && u != "?" -> {
                inc("parse_errors")
                Log.d(TAG, "Dòng monitor không hiểu: '$line'")
            }
        }
    }

    // ------------------------------------------------------------------ poll

    private fun trackRoundTime() {
        val now = Clock.monotonic()
        lastRoundM?.let { last ->
            val dt = now - last
            if (dt > 0 && dt < 30) {
                val r = roundS?.let { 0.2 * dt + 0.8 * it } ?: dt
                roundS = r
                stat("round_ms", Math.round(r * 1000))
            }
        }
        lastRoundM = now
    }

    private fun pollRound(elm: Elm327, sink: Sink) {
        round++
        trackRoundTime()
        var anyOk = false
        var attempted = 0
        val cache = HashMap<List<Any?>, Any>() // câu hỏi đã gửi trong vòng này -> nhiều dòng cùng câu chỉ hỏi 1 lần
        for (req in requests) {
            if (stopping) return
            if (req.unsupported || req.shadowed || round % req.every != 0L || req.disabledUntil > Clock.monotonic()) continue
            attempted++
            val updates = try {
                req.execute(elm, cfg.fastResponse, cache).also { ups ->
                    // PID `every: 20` chỉ được đọc lại sau ~20 chu kỳ -> không được coi là "cũ" sau poll_stale_s.
                    roundS?.let { r -> ups.forEach { it.maxAge = req.every * r * 1.5 + 0.5 } }
                }
            } catch (e: Exception) {
                if (e !is ElmNoData && e !is NegativeResponse && e !is ElmUnsupported && e !is IllegalArgumentException) throw e
                req.failures++
                inc("poll_fail")
                if (req.failures >= 5) {
                    req.disabledUntil = Clock.monotonic() + 30
                    req.failures = 0
                    Log.w(TAG, "${req.label} lỗi liên tục (${e.message}) -> tạm bỏ qua 30s")
                }
                continue
            }
            req.failures = 0
            anyOk = true
            inc("poll_ok")
            updates.forEach { sink.accept(it) }
        }
        if (attempted > 0 && !anyOk) {
            sink.accept(LinkStatus(LinkState.NO_DATA, "ECU không trả lời (xe tắt máy?)"))
            waitStop(0.5)
        } else if (anyOk) {
            sink.accept(LinkStatus(LinkState.UP, "poll"))
        } else {
            waitStop(0.05)
        }
    }

    companion object {
        private const val TAG = "elm"
    }
}
