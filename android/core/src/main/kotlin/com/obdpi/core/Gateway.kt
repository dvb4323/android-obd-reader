package com.obdpi.core

import com.obdpi.core.config.AppConfig
import com.obdpi.core.config.ConfigError
import com.obdpi.core.elm.DefaultLinkFactory
import com.obdpi.core.elm.LinkFactory
import com.obdpi.core.log.CandumpLogger
import com.obdpi.core.log.SignalCsvLogger
import com.obdpi.core.server.WsServer
import com.obdpi.core.transport.ElmTransport
import com.obdpi.core.transport.ReplayTransport
import com.obdpi.core.transport.SimulatorTransport
import com.obdpi.core.transport.Transport
import com.obdpi.core.vehicle.Vehicles
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.contentOrNull
import java.io.File
import java.io.IOException
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.concurrent.Callable
import java.util.concurrent.Executors
import java.util.concurrent.RejectedExecutionException
import java.util.concurrent.ScheduledExecutorService
import java.util.concurrent.TimeUnit

/**
 * Ghép các khối: Transport -> (decode + state + interlock + log) -> WebSocket. Bản Kotlin của App + Pipeline +
 * WsPublisher trong bản Python.
 *
 * MỌI xử lý dữ liệu chạy trên MỘT thread "obdpi-engine" (giống event loop asyncio của bản Python):
 * transport thread và WebSocket thread chỉ đẩy việc vào engine -> state không cần lock, không có race.
 * Thứ tự: DECODE trước, GHI LOG sau — lỗi bộ nhớ (đầy) chỉ tắt log, không bao giờ làm mất dữ liệu cho UI.
 */
class Gateway(
    val cfg: AppConfig,
    linkFactory: LinkFactory = DefaultLinkFactory,
    transport: Transport? = null,
    val platform: String = "jvm",
) {
    val decoder: CanDecoder?
    val transport: Transport
    val interlock = SafetyInterlock(cfg.interlock, vehicleId = cfg.vehicleId)
    val state: VehicleStateStore
    private val server: WsServer
    private val engine: ScheduledExecutorService = Executors.newSingleThreadScheduledExecutor { r ->
        Thread(r, "obdpi-engine").apply { isDaemon = true }
    }

    private var logger: CandumpLogger? = null
    private var csv: SignalCsvLogger? = null
    var logError: String? = null
        private set

    private var frames = 0L
    private val idCounts = HashMap<Int, Long>()
    private var fps = 0.0
    private var fpsFrames = 0L
    private var fpsT = Clock.monotonic()
    private var sentStates = 0L
    private var loopErrors = 0L
    private var lastLoopErr = -1e9
    private var startedAt = Clock.epoch()

    @Volatile
    var running = false
        private set

    /** Khi transport chết vì lỗi không lường trước. Android: GatewayService khởi động lại gateway. */
    @Volatile
    var onFatal: ((Throwable) -> Unit)? = null

    /** Thông tin bổ sung cho get_status (Android: số lần restart service, thiết bị Bluetooth...). */
    @Volatile
    var extraStatus: (() -> Map<String, Any?>)? = null

    /**
     * Khi adapter đọc được thông tin xe (VIN...). Chạy trên thread engine, SAU khi state đã cập nhật.
     * Android: chế độ "Tự nhận theo VIN" dùng hook này để chuyển sang hồ sơ xe khớp VIN.
     */
    @Volatile
    var onVehicleInfo: ((VehicleInfo) -> Unit)? = null

    var exitCode = 0
        private set

    init {
        Log.minLevel = Log.parseLevel(cfg.logging.level)
        val dbc = cfg.resolvePath(cfg.decoder.dbc)
        decoder = when {
            cfg.decoder.signals.isNotEmpty() -> {
                if (dbc == null) throw ConfigError("decoder.signals có mapping nhưng thiếu decoder.dbc")
                CanDecoder(dbc, cfg.decoder.signals)
            }
            else -> {
                if (dbc != null && cfg.transport.type != "simulator") {
                    Log.i(TAG, "decoder.signals trống -> chưa giải mã CAN (chỉ PID). Điền sau Phase 2 (reverse-engineer).")
                }
                null
            }
        }
        this.transport = transport ?: buildTransport(cfg, decoder?.wantedIds ?: emptyList(), linkFactory)
        state = VehicleStateStore(cfg.state, interlock, linkType = this.transport.kind)
        state.setVehicleProfile(Vehicles.profileInfo(cfg))
        openLoggers()
        server = WsServer(
            cfg.publisher,
            onClientOpen = { conn -> post { server.send(conn, JsonUtil.encode(hello())) } },
            onClientText = { conn, text -> post { server.send(conn, JsonUtil.encode(reply(text))) } },
        )
        state.addListener { evt -> server.broadcast(JsonUtil.encode(evt)) }
    }

    private fun openLoggers() {
        val lc = cfg.logging
        val dir = cfg.resolvePath(lc.dir) ?: File(lc.dir)
        try { // thư mục log không ghi được -> chạy tiếp, không log
            if (lc.candump && transport.kind != "replay") {
                logger = CandumpLogger(dir, lc.label, lc.rotateMb, keepMb = lc.keepMb, minFreeMb = lc.minFreeMb)
            }
            if (lc.signalsCsv) {
                val session = logger?.session ?: SimpleDateFormat("yyyyMMdd_HHmmss", Locale.ROOT).format(Date())
                csv = SignalCsvLogger(dir, session, lc.csvHz, extra = transport.signalNames + cfg.decoder.signals.keys)
            }
        } catch (e: IOException) {
            logError = "${e.javaClass.simpleName}: ${e.message}"
            Log.e(TAG, "Không tạo được log trong $dir (${e.message}) -> chạy KHÔNG ghi log")
        }
    }

    // ------------------------------------------------------------------ lifecycle

    /** Mở WebSocket (ném IOException nếu cổng bận) rồi chạy transport và vòng phát state. */
    fun start() {
        check(!running) { "Gateway đã chạy" }
        startedAt = Clock.epoch()
        server.start()
        running = true
        transport.onFatal = { e -> post { onTransportFatal(e) } }
        transport.start { ev -> post { handle(ev) } }
        scheduleTick(Clock.monotonic())
        engine.scheduleWithFixedDelay(Runnable { guarded { updateFps() } }, 1, 1, TimeUnit.SECONDS)
    }

    fun stop() {
        if (!running) return
        running = false
        transport.stop()
        try {
            engine.submit(Runnable {
                for (c in listOf<() -> Unit>({ logger?.close() }, { csv?.close() })) {
                    try {
                        c()
                    } catch (e: IOException) {
                        Log.e(TAG, "Đóng file log lỗi: ${e.message}")
                    }
                }
            }).get(3, TimeUnit.SECONDS)
        } catch (_: Exception) {
        }
        server.stop()
        engine.shutdownNow()
        Log.i(TAG, "Đã dừng. Tổng frame: $frames")
    }

    val port: Int get() = server.port

    /** Chạy [block] trên thread engine và chờ kết quả (dùng cho UI Android đọc trạng thái an toàn). */
    fun <T> onEngine(timeoutMs: Long = 2000, block: () -> T): T = engine.submit(Callable { block() }).get(timeoutMs, TimeUnit.MILLISECONDS)

    private fun post(block: () -> Unit) {
        try {
            engine.execute { guarded(block) }
        } catch (_: RejectedExecutionException) {
            // engine đã dừng (đang shutdown) -> bỏ qua
        }
    }

    private fun guarded(block: () -> Unit) {
        try {
            block()
        } catch (e: Throwable) {
            loopErrors++
            val now = Clock.monotonic()
            if (now - lastLoopErr > 10) { // log tối đa 1 lần / 10 s
                lastLoopErr = now
                Log.e(TAG, "Lỗi trong engine (lần $loopErrors)", e)
            }
        }
    }

    private fun onTransportFatal(e: Throwable) {
        exitCode = 1
        Log.e(TAG, "Transport chết vì lỗi không lường trước (${e.message}) -> báo cho service khởi động lại")
        onFatal?.invoke(e)
    }

    // ------------------------------------------------------------------ pipeline (engine thread)

    internal fun handle(ev: GatewayEvent) {
        when (ev) {
            is CanFrame -> {
                frames++
                idCounts[ev.arbId] = (idCounts[ev.arbId] ?: 0L) + 1
                decoder?.decode(ev)?.forEach { state.apply(it) }
                logger?.let {
                    try {
                        it.write(ev)
                    } catch (e: IOException) {
                        disableLogger(e)
                    }
                }
            }
            is SignalUpdate -> state.apply(ev)
            is LinkStatus -> state.setLink(ev)
            is VehicleInfo -> {
                state.setVehicleInfo(ev)
                onVehicleInfo?.invoke(ev)
            }
        }
    }

    private fun disableLogger(e: Exception) {
        logError = "${e.javaClass.simpleName}: ${e.message}"
        Log.e(TAG, "Ghi CAN log lỗi (${e.message}) -> TẠM NGỪNG ghi log, dữ liệu cho UI vẫn chạy bình thường")
        val l = logger
        logger = null
        try {
            l?.close()
        } catch (_: IOException) {
        }
    }

    private fun scheduleTick(nextT: Double) {
        val period = 1.0 / cfg.publisher.rateHz
        try {
            engine.schedule(Runnable {
                guarded { tick() }
                var next = nextT + period
                val now = Clock.monotonic()
                if (next - now < -period) next = now // bị trễ nhiều (CPU bận) -> bỏ nhịp, không dồn
                if (running) scheduleTick(next)
            }, ((nextT - Clock.monotonic()) * 1e6).toLong().coerceAtLeast(0), TimeUnit.MICROSECONDS)
        } catch (_: RejectedExecutionException) {
        }
    }

    private fun tick() {
        val snap = state.snapshot()
        csv?.let {
            try {
                it.write(snap)
            } catch (e: IOException) {
                logError = "csv: ${e.message}"
                Log.e(TAG, "Ghi CSV tín hiệu lỗi (${e.message}) -> tạm ngừng ghi CSV")
                csv = null
                try {
                    it.close()
                } catch (_: IOException) {
                }
            }
        }
        if (server.clientCount > 0) {
            server.broadcast(JsonUtil.encode(snap))
            sentStates++
        }
    }

    private fun updateFps() {
        val now = Clock.monotonic()
        val dt = now - fpsT
        if (dt > 0) fps = (frames - fpsFrames) / dt
        fpsFrames = frames
        fpsT = now
    }

    // ------------------------------------------------------------------ bản tin & lệnh (engine thread)

    fun hello(): Map<String, Any?> = linkedMapOf(
        "v" to CONTRACT_VERSION,
        "type" to "hello",
        "server" to "obdpi",
        "version" to GATEWAY_VERSION,
        "platform" to platform,
        "rate_hz" to cfg.publisher.rateHz,
        "signals" to Contract.CORE_NAMES,
        "events" to Contract.EVENT_NAMES,
        "link" to linkedMapOf("type" to state.linkType, "state" to state.linkState.wire),
        "vehicle" to state.vehicleInfo,
        "ts" to Clock.epoch(),
    )

    /** Chuỗi JSON từ client -> bản tin `reply` (không bao giờ ném lỗi: lỗi lệnh không được làm rớt kết nối UI). */
    fun reply(raw: String): Map<String, Any?> {
        val base = linkedMapOf<String, Any?>("v" to CONTRACT_VERSION, "type" to "reply")
        val msg = try {
            JsonUtil.json.parseToJsonElement(raw) as? JsonObject
        } catch (_: Exception) {
            null
        }
        val cmdEl = msg?.get("cmd")
        if (msg == null || cmdEl == null) return base + mapOf("ok" to false, "error" to "invalid_json: cần {\"cmd\": ...}")
        val cmd = (cmdEl as? JsonPrimitive)?.contentOrNull ?: cmdEl.toString()
        base["cmd"] = cmd
        base["id"] = msg["id"] ?: JsonNull
        return try {
            val result = handleCommand(cmd, msg) ?: return base + mapOf("ok" to false, "error" to "unknown_command")
            base + mapOf("ok" to true) + result
        } catch (e: IllegalArgumentException) {
            base + mapOf("ok" to false, "error" to (e.message ?: e.javaClass.simpleName))
        } catch (e: Exception) {
            Log.e(TAG, "Lệnh $cmd lỗi", e)
            base + mapOf("ok" to false, "error" to "internal_error: ${e.javaClass.simpleName}: ${e.message}")
        }
    }

    /** null = lệnh không tồn tại. */
    fun handleCommand(cmd: String, msg: JsonObject): Map<String, Any?>? = when (cmd) {
        "ping" -> mapOf("ts" to Clock.epoch())
        "get_status" -> mapOf("status" to status())
        "get_vehicle_info" -> mapOf("vehicle" to state.vehicleInfo)
        "mark" -> {
            val label = ((msg["label"] as? JsonPrimitive)?.contentOrNull ?: "mark").ifEmpty { "mark" }.take(64)
            val l = logger ?: throw IllegalArgumentException(
                "Không có CAN log đang ghi (logging.candump=false, đang replay, hoặc lỗi bộ nhớ)",
            )
            val f = l.mark(label)
            Log.i(TAG, "MARK $label")
            mapOf("marked" to label, "file" to f.path)
        }
        "confirm_manual" -> mapOf("manual" to interlock.confirm(
            (msg["item"] as? JsonPrimitive)?.contentOrNull,
            if ("on" in msg) (msg["on"] as? JsonPrimitive)?.takeIf { !it.isString }?.booleanOrNull else true,
        ))
        "sim_set", "sim_reset" -> transport.control(cmd, msg)
        else -> null
    }

    fun status(): Map<String, Any?> {
        val top = idCounts.entries.sortedByDescending { it.value }.take(15)
        val out = linkedMapOf<String, Any?>(
            "version" to GATEWAY_VERSION,
            "platform" to platform,
            "uptime_s" to Math.round((Clock.epoch() - startedAt) * 10.0) / 10.0,
            "transport" to (linkedMapOf<String, Any?>("kind" to transport.kind) + transport.statsSnapshot() +
                mapOf("fatal_error" to transport.fatalError)),
            "frames" to frames,
            "fps" to Math.round(fps * 10.0) / 10.0,
            "unique_ids" to idCounts.size,
            "top_ids" to top.map { mapOf("id" to "%03X".format(it.key), "count" to it.value) },
            "decoder" to linkedMapOf(
                "dbc" to decoder?.dbcFile?.path,
                "wanted_ids" to (decoder?.wantedIds ?: emptyList()).map { "%03X".format(it) },
                "decode_errors" to (decoder?.decodeErrors ?: 0),
            ),
            "log_file" to logger?.currentFile?.path,
            "log_error" to logError,
            "signal_age_s" to listOf("steer_deg", "brake_on", "gear", "rpm", "speed_kph", "parking_brake")
                .associateWith { state.ageS(it) },
            "interlock" to interlock.status(),
            "clients" to server.clientCount,
            "sent_states" to sentStates,
            "loop_errors" to loopErrors,
            "link" to linkedMapOf("state" to state.linkState.wire, "detail" to state.linkDetail),
            "vehicle_profile" to state.vehicleProfile,
        )
        extraStatus?.let { out.putAll(it()) }
        return out
    }

    companion object {
        private const val TAG = "gateway"

        fun buildTransport(cfg: AppConfig, wantedIds: List<Int>, linkFactory: LinkFactory): Transport {
            val t = cfg.transport
            return when (t.type) {
                "elm" -> ElmTransport(t.elm, wantedIds, linkFactory)
                "replay" -> ReplayTransport(cfg.resolvePath(t.replay.path)!!, t.replay.speed, t.replay.loop)
                "simulator" -> SimulatorTransport(
                    t.simulator,
                    cfg.resolvePath(cfg.decoder.dbc) ?: throw ConfigError("Simulator cần decoder.dbc trỏ tới dbc/sim_vehicle.dbc"),
                )
                "socketcan" -> throw ConfigError("transport.type=socketcan chỉ có ở bản Python trên Linux, không có trên Android")
                else -> throw ConfigError("transport.type không hỗ trợ: ${t.type}")
            }
        }
    }
}

