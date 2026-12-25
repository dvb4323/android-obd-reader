package com.obdpi.core.config

import com.obdpi.core.Contract
import com.obdpi.core.obd.Pids
import org.snakeyaml.engine.v2.api.Load
import org.snakeyaml.engine.v2.api.LoadSettings
import org.snakeyaml.engine.v2.exceptions.YamlEngineException
import org.snakeyaml.engine.v2.schema.CoreSchema
import java.io.File

/**
 * Cấu hình YAML -> data class có kiểu. Bản Kotlin của src/obdpi/config.py, đọc ĐÚNG CÙNG các file YAML trong thư mục config của repo.
 *  - Key lạ báo lỗi ngay (bắt lỗi gõ sai tên key thay vì âm thầm bỏ qua).
 *  - Đường dẫn tương đối (dbc, logging.dir, replay.path) tính theo thư mục chứa file config.
 *
 * Hai lớp (một app cho nhiều hãng xe):
 *  - HỒ SƠ ADAPTER config/<x>.yaml: Bluetooth (link), WebSocket, log, interlock/state (an toàn).
 *  - HỒ SƠ XE vehicles/<id>.yaml (tuỳ chọn): CHỈ `vehicle`, `transport.elm` (trừ link) và `decoder` — ghép đè lên
 *    hồ sơ adapter. File xe không được chạm interlock/state -> nhập file xe lạ không thể nới lỏng an toàn.
 */
class ConfigError(message: String) : IllegalArgumentException(message)

// --------------------------------------------------------------------------- links / transports

/**
 * Kênh byte tới adapter ELM327.
 *  rfcomm -> Bluetooth Classic SPP. Trên Android: BluetoothSocket tới [mac] (UUID SPP, fallback kênh [channel]).
 *  tcp    -> host:port (ELM327-emulator trên PC, adapter WiFi 192.168.0.10:35000).
 *  serial -> chỉ bản Python (COMx / /dev/rfcomm0). Android không hỗ trợ.
 */
data class LinkConfig(
    var type: String = "rfcomm",
    var mac: String = "",
    var channel: String = "1", // số kênh RFCOMM, hoặc "auto"
    var port: String = "",
    var baudrate: Int = 38400,
    var host: String = "127.0.0.1",
    var tcpPort: Int = 35000,
    var connectTimeoutS: Double = 10.0,
)

/** Một yêu cầu poll: `pid` (Mode 01 chuẩn) HOẶC `request` (tuỳ biến, ví dụ UDS 0x22). */
data class PollRequestConfig(
    var pid: String? = null,
    var signal: String? = null,
    var every: Int = 1,
    var calib: List<Double>? = null,
    var name: String? = null,
    var header: String? = null,
    var rx: String? = null,
    // CAN Extended Addressing (BMW F/G): địa chỉ ECU ở byte đầu, ví dụ "18" = hộp số. Cần kèm header + rx:
    //   { header: "6F1", ext_addr: "18", rx: "618", request: "22XXXX", ... }  — tìm DID bằng màn hình "Dò DID BMW"
    var extAddr: String? = null,
    // Byte địa chỉ ở đầu mỗi frame PHẢN HỒI (mặc định F1 = tester, kiểu BMW). Toyota thân xe trả về chính địa chỉ ECU:
    //   { header: "750", ext_addr: "40", ext_rx: "40", rx: "758", request: "21XX", ... }
    var extRx: String? = null,
    var request: String? = null,
    var responsePrefix: String? = null,
    var byte: Int = 0,
    var length: Int = 1,
    var signed: Boolean = false,
    var scale: Double = 1.0,
    var offset: Double = 0.0,
    var bit: Int? = null,
    var map: Map<Int, String>? = null,
)

fun defaultPoll(): List<PollRequestConfig> = listOf(
    PollRequestConfig(pid = "0C"),
    PollRequestConfig(pid = "0D"),
    PollRequestConfig(pid = "5A", signal = "accel_pct"),
    PollRequestConfig(pid = "11", every = 5),
    PollRequestConfig(pid = "05", every = 20),
    PollRequestConfig(pid = "42", every = 20),
)

data class ElmConfig(
    var mode: String = "monitor", // monitor | poll | hybrid
    var protocol: String = "0",
    var timeoutMs: Int = 200,
    var adaptiveTiming: Int = 1,
    var fastResponse: Boolean = true,
    var monitorAll: Boolean = false,
    var monitorIds: List<String> = emptyList(),
    var useStFilters: String = "auto",
    var hybridMonitorMs: Int = 400,
    var noDataTimeoutS: Double = 3.0,
    var readVehicleInfo: Boolean = true,
    var reconnectMinS: Double = 1.0,
    var reconnectMaxS: Double = 15.0,
    var poll: List<PollRequestConfig> = defaultPoll(),
    var link: LinkConfig = LinkConfig(),
    // KHÔNG đọc từ YAML: GatewayService (chế độ Tự nhận) điền các hồ sơ xe có vân tay để transport hỏi xe lúc kết nối
    var fingerprints: List<VehicleConfig> = emptyList(),
)

/** Chỉ để đọc được config/socketcan.yaml dùng chung với bản Python. Android không có SocketCAN. */
data class SocketCanConfig(
    var `interface`: String = "socketcan",
    var channel: String = "can0",
    var bitrate: Int? = null,
    var hwFilters: Boolean = true,
    var silenceTimeoutS: Double = 2.0,
)

data class ReplayConfig(var path: String = "", var speed: Double = 1.0, var loop: Boolean = true)

data class SimulatorConfig(var scenario: String = "demo", var noiseIds: Int = 8)

data class TransportConfig(
    var type: String = "elm", // elm | replay | simulator  (socketcan: chỉ bản Python)
    var elm: ElmConfig = ElmConfig(),
    var socketcan: SocketCanConfig = SocketCanConfig(),
    var replay: ReplayConfig = ReplayConfig(),
    var simulator: SimulatorConfig = SimulatorConfig(),
)

// --------------------------------------------------------------------------- decode / state

/** Ánh xạ 1 tín hiệu trong DBC -> tên tín hiệu chuẩn của hợp đồng. */
data class SignalMapConfig(
    var message: String,
    var signal: String,
    var scale: Double = 1.0,
    var offset: Double = 0.0,
    var invert: Boolean = false,
    var map: Map<Int, String>? = null,
    var threshold: Double? = null,
    var holdTrueS: Double? = null,
)

data class DecoderConfig(var dbc: String? = null, var signals: Map<String, SignalMapConfig> = emptyMap())

data class StateConfig(
    var staleS: Double = 0.5,
    var pollStaleS: Double = 2.5,
    var staleOverrides: Map<String, Double> = emptyMap(),
    var engineRunningRpm: Double = 350.0,
    var steerRateAlpha: Double = 0.3,
)

data class InterlockConfig(
    var allowedGears: List<String> = listOf("N"),
    var maxSpeedKph: Double = 1.0,
    var requireGear: Boolean = true,
    var requireSpeed: Boolean = true,
    var requireEngineRunning: Boolean = true,
    var requireLink: Boolean = true,
    var requireParkingBrake: Boolean = false,
    var warnRpm: Double = 3000.0,
    var recoverS: Double = 1.0,
)

data class PublisherConfig(var host: String = "0.0.0.0", var port: Int = 8765, var rateHz: Double = 30.0)

data class LoggingConfig(
    var dir: String = "logs",
    var candump: Boolean = true,
    var signalsCsv: Boolean = false,
    var csvHz: Double = 10.0,
    var rotateMb: Double = 50.0,
    var keepMb: Double = 2000.0,
    var minFreeMb: Double = 200.0,
    var label: String = "",
    var level: String = "INFO",
)

/** Mô tả chiếc xe — có trong hồ sơ xe (vehicles/<id>.yaml). Dùng để hiển thị và TỰ NHẬN XE theo VIN. */
/**
 * Một câu hỏi CHỈ ĐỌC trong `vehicle.fingerprint`: xe trả lời dương tính (và đúng [length] nếu khai báo) thì đúng là
 * dòng xe của hồ sơ này. Dùng để tự nhận xe khi VIN không đủ (cùng hãng nhiều dòng xe) hoặc không đọc được VIN.
 *   - { header: "7E1", request: "2181", length: 3 }                                  # rx mặc định = header + 8
 *   - { header: "750", ext_addr: "40", ext_rx: "40", rx: "758", request: "21A7" }    # Toyota thân xe
 */
data class FingerprintProbeConfig(
    var header: String,
    var request: String,
    var rx: String? = null, // bắt buộc khi có ext_addr hoặc header 29-bit
    var extAddr: String? = null,
    var extRx: String? = null,
    var length: Int? = null, // số byte dữ liệu sau tiền tố phản hồi (61 81 / 62 D1 07); null = không kiểm
)

data class VehicleConfig(
    var name: String = "", // tên hiển thị, ví dụ "BMW (D-CAN, đời ~2008+)"
    var make: String = "",
    var model: String = "",
    var years: List<Int> = emptyList(), // [từ, đến] năm model theo ký tự 10 của VIN; trống = mọi năm
    var wmi: List<String> = emptyList(), // 3 ký tự đầu VIN (hãng), ví dụ ["WBA", "5UX"]
    var vinPattern: String? = null, // regex trên VIN, cụ thể hơn wmi (đúng một dòng xe); có thì wmi bị bỏ qua
    // Vân tay: tối đa 8 câu hỏi chỉ đọc xác nhận đúng dòng xe (Vehicles.probesToSend / matchScore)
    var fingerprint: List<FingerprintProbeConfig> = emptyList(),
    var notes: String = "",
)

data class AppConfig(
    var transport: TransportConfig = TransportConfig(),
    var decoder: DecoderConfig = DecoderConfig(),
    var state: StateConfig = StateConfig(),
    var interlock: InterlockConfig = InterlockConfig(),
    var publisher: PublisherConfig = PublisherConfig(),
    var logging: LoggingConfig = LoggingConfig(),
    var vehicle: VehicleConfig = VehicleConfig(),
    var baseDir: String = ".", // được điền tự động = thư mục chứa file config
    var vehicleId: String = "", // được điền tự động = tên file hồ sơ xe (không đuôi), "" = không dùng hồ sơ xe
) {
    fun resolvePath(p: String?): File? {
        if (p.isNullOrEmpty()) return null
        val f = File(p)
        val abs = if (f.isAbsolute) f else File(baseDir, p)
        return try {
            abs.canonicalFile
        } catch (_: Exception) {
            abs.absoluteFile
        }
    }
}

// --------------------------------------------------------------------------- strict YAML reader

/** Đọc một mapping YAML, ghi nhận key đã dùng để báo key lạ (giống `from_dict` của bản Python). */
private class Node(val where: String, val raw: Map<*, *>) {
    private val known = linkedSetOf<String>()

    private fun has(key: String): Boolean {
        known += key
        return raw.containsKey(key)
    }

    private fun get(key: String): Any? = raw[key]

    fun str(key: String, default: String): String = strOrNull(key, default) ?: throw ConfigError("$where.$key: cần chuỗi")

    fun strOrNull(key: String, default: String?): String? {
        if (!has(key)) return default
        return toStr("$where.$key", get(key))
    }

    fun int(key: String, default: Int): Int = intOrNull(key, default) ?: throw ConfigError("$where.$key: cần số nguyên")

    fun intOrNull(key: String, default: Int?): Int? {
        if (!has(key)) return default
        return toInt("$where.$key", get(key))
    }

    fun double(key: String, default: Double): Double =
        doubleOrNull(key, default) ?: throw ConfigError("$where.$key: cần số")

    fun doubleOrNull(key: String, default: Double?): Double? {
        if (!has(key)) return default
        return toDouble("$where.$key", get(key))
    }

    fun bool(key: String, default: Boolean): Boolean {
        if (!has(key)) return default
        return when (val v = get(key)) {
            is Boolean -> v
            else -> throw ConfigError("$where.$key: cần true/false, nhận '$v'")
        }
    }

    fun strList(key: String, default: List<String>): List<String> {
        if (!has(key)) return default
        val v = get(key) as? List<*> ?: throw ConfigError("$where.$key: cần một list")
        return v.mapIndexed { i, x -> toStr("$where.$key[$i]", x) ?: throw ConfigError("$where.$key[$i]: cần chuỗi") }
    }

    fun intList(key: String, default: List<Int>): List<Int> {
        if (!has(key)) return default
        val v = get(key) ?: return default
        val list = v as? List<*> ?: throw ConfigError("$where.$key: cần một list")
        return list.mapIndexed { i, x -> toInt("$where.$key[$i]", x) ?: throw ConfigError("$where.$key[$i]: cần số nguyên") }
    }

    fun doubleList(key: String): List<Double>? {
        if (!has(key)) return null
        val v = get(key) ?: return null
        val list = v as? List<*> ?: throw ConfigError("$where.$key: cần một list")
        return list.mapIndexed { i, x -> toDouble("$where.$key[$i]", x) ?: throw ConfigError("$where.$key[$i]: cần số") }
    }

    fun intStrMap(key: String): Map<Int, String>? {
        if (!has(key)) return null
        val v = get(key) ?: return null
        val m = v as? Map<*, *> ?: throw ConfigError("$where.$key: cần một mapping")
        return m.entries.associate { (k, x) ->
            val ik = toInt("$where.$key.key", k) ?: throw ConfigError("$where.$key: key '$k' phải là số nguyên")
            ik to (toStr("$where.$key.$k", x) ?: throw ConfigError("$where.$key.$k: cần chuỗi"))
        }
    }

    fun strDoubleMap(key: String): Map<String, Double> {
        if (!has(key)) return emptyMap()
        val v = get(key) ?: return emptyMap()
        val m = v as? Map<*, *> ?: throw ConfigError("$where.$key: cần một mapping")
        return m.entries.associate { (k, x) ->
            k.toString() to (toDouble("$where.$key.$k", x) ?: throw ConfigError("$where.$key.$k: cần số"))
        }
    }

    fun child(key: String): Node? {
        if (!has(key)) return null
        val v = get(key) ?: return null
        val m = v as? Map<*, *> ?: throw ConfigError("$where.$key: cần một mapping, nhận ${typeName(v)}")
        return Node("$where.$key", m)
    }

    fun childMap(key: String): Map<String, Node> {
        if (!has(key)) return emptyMap()
        val v = get(key) ?: return emptyMap()
        val m = v as? Map<*, *> ?: throw ConfigError("$where.$key: cần một mapping")
        return m.entries.associate { (k, x) ->
            val mm = x as? Map<*, *> ?: throw ConfigError("$where.$key.$k: cần một mapping")
            k.toString() to Node("$where.$key.$k", mm)
        }
    }

    fun childList(key: String): List<Node>? {
        if (!has(key)) return null
        val v = get(key) ?: return null
        val list = v as? List<*> ?: throw ConfigError("$where.$key: cần một list")
        return list.mapIndexed { i, x ->
            val m = x as? Map<*, *> ?: throw ConfigError("$where.$key[$i]: cần một mapping")
            Node("$where.$key[$i]", m)
        }
    }

    /** Key hợp lệ nhưng không dùng (ví dụ `base_dir` — bản Python cũng bỏ qua). */
    fun ignore(key: String) {
        known += key
    }

    /** Gọi sau khi đọc hết các key hợp lệ: key còn lại = gõ sai. */
    fun done() {
        val unknown = raw.keys.map { it.toString() }.filter { it !in known }
        if (unknown.isNotEmpty()) {
            throw ConfigError("$where: key không hợp lệ ${unknown.sorted()} (hợp lệ: ${known.sorted()})")
        }
    }

    companion object {
        fun typeName(v: Any?): String = when (v) {
            null -> "null"
            is Map<*, *> -> "mapping"
            is List<*> -> "list"
            is String -> "chuỗi"
            is Boolean -> "bool"
            is Number -> "số"
            else -> v.javaClass.simpleName
        }

        fun toStr(where: String, v: Any?): String? = when (v) {
            null -> null
            is Boolean -> throw ConfigError("$where: cần chuỗi, nhận bool")
            is String -> v
            is Number -> v.toString()
            else -> throw ConfigError("$where: cần chuỗi, nhận ${typeName(v)}")
        }

        fun toInt(where: String, v: Any?): Int? = when (v) {
            null -> null
            is Boolean -> throw ConfigError("$where: cần số nguyên")
            is Int -> v
            is Long -> if (v in Int.MIN_VALUE..Int.MAX_VALUE) v.toInt() else throw ConfigError("$where: số quá lớn")
            is java.math.BigInteger -> throw ConfigError("$where: số quá lớn")
            is String -> v.trim().toIntOrNull() ?: throw ConfigError("$where: cần số nguyên, nhận '$v'")
            else -> throw ConfigError("$where: cần số nguyên, nhận ${typeName(v)}")
        }

        fun toDouble(where: String, v: Any?): Double? = when (v) {
            null -> null
            is Boolean -> throw ConfigError("$where: cần số")
            is Number -> v.toDouble()
            else -> throw ConfigError("$where: cần số, nhận ${typeName(v)}")
        }
    }
}

// --------------------------------------------------------------------------- mapping YAML -> data class

private fun Node.toLink() = LinkConfig(
    type = str("type", "rfcomm"),
    mac = str("mac", ""),
    channel = str("channel", "1"),
    port = str("port", ""),
    baudrate = int("baudrate", 38400),
    host = str("host", "127.0.0.1"),
    tcpPort = int("tcp_port", 35000),
    connectTimeoutS = double("connect_timeout_s", 10.0),
).also { done() }

private fun Node.toPoll() = PollRequestConfig(
    pid = strOrNull("pid", null),
    signal = strOrNull("signal", null),
    every = int("every", 1),
    calib = doubleList("calib"),
    name = strOrNull("name", null),
    header = strOrNull("header", null),
    rx = strOrNull("rx", null),
    extAddr = strOrNull("ext_addr", null),
    extRx = strOrNull("ext_rx", null),
    request = strOrNull("request", null),
    responsePrefix = strOrNull("response_prefix", null),
    byte = int("byte", 0),
    length = int("length", 1),
    signed = bool("signed", false),
    scale = double("scale", 1.0),
    offset = double("offset", 0.0),
    bit = intOrNull("bit", null),
    map = intStrMap("map"),
).also { done() }

private fun Node.toElm(): ElmConfig {
    val d = ElmConfig()
    return ElmConfig(
        mode = str("mode", d.mode),
        protocol = str("protocol", d.protocol),
        timeoutMs = int("timeout_ms", d.timeoutMs),
        adaptiveTiming = int("adaptive_timing", d.adaptiveTiming),
        fastResponse = bool("fast_response", d.fastResponse),
        monitorAll = bool("monitor_all", d.monitorAll),
        monitorIds = strList("monitor_ids", d.monitorIds),
        useStFilters = str("use_st_filters", d.useStFilters).lowercase(),
        hybridMonitorMs = int("hybrid_monitor_ms", d.hybridMonitorMs),
        noDataTimeoutS = double("no_data_timeout_s", d.noDataTimeoutS),
        readVehicleInfo = bool("read_vehicle_info", d.readVehicleInfo),
        reconnectMinS = double("reconnect_min_s", d.reconnectMinS),
        reconnectMaxS = double("reconnect_max_s", d.reconnectMaxS),
        poll = childList("poll")?.map { it.toPoll() } ?: d.poll,
        link = child("link")?.toLink() ?: d.link,
    ).also { done() }
}

private fun Node.toSocketCan() = SocketCanConfig(
    `interface` = str("interface", "socketcan"),
    channel = str("channel", "can0"),
    bitrate = intOrNull("bitrate", null),
    hwFilters = bool("hw_filters", true),
    silenceTimeoutS = double("silence_timeout_s", 2.0),
).also { done() }

private fun Node.toTransport() = TransportConfig(
    type = str("type", "elm"),
    elm = child("elm")?.toElm() ?: ElmConfig(),
    socketcan = child("socketcan")?.toSocketCan() ?: SocketCanConfig(),
    replay = child("replay")?.let {
        ReplayConfig(it.str("path", ""), it.double("speed", 1.0), it.bool("loop", true)).also { _ -> it.done() }
    } ?: ReplayConfig(),
    simulator = child("simulator")?.let {
        SimulatorConfig(it.str("scenario", "demo"), it.int("noise_ids", 8)).also { _ -> it.done() }
    } ?: SimulatorConfig(),
).also { done() }

private fun Node.toSignalMap(): SignalMapConfig {
    val message = strOrNull("message", null) ?: throw ConfigError("$where: thiếu 'message'")
    val signal = strOrNull("signal", null) ?: throw ConfigError("$where: thiếu 'signal'")
    return SignalMapConfig(
        message = message,
        signal = signal,
        scale = double("scale", 1.0),
        offset = double("offset", 0.0),
        invert = bool("invert", false),
        map = intStrMap("map"),
        threshold = doubleOrNull("threshold", null),
        holdTrueS = doubleOrNull("hold_true_s", null),
    ).also { done() }
}

private fun Node.toVehicle() = VehicleConfig(
    name = str("name", ""),
    make = str("make", ""),
    model = str("model", ""),
    years = intList("years", emptyList()),
    wmi = strList("wmi", emptyList()),
    vinPattern = strOrNull("vin_pattern", null),
    fingerprint = childList("fingerprint")?.map { it.toFingerprint() } ?: emptyList(),
    notes = str("notes", ""),
).also { done() }

private fun Node.toFingerprint() = FingerprintProbeConfig(
    header = strOrNull("header", null) ?: throw ConfigError("$where: thiếu 'header'"),
    request = strOrNull("request", null) ?: throw ConfigError("$where: thiếu 'request'"),
    rx = strOrNull("rx", null),
    extAddr = strOrNull("ext_addr", null),
    extRx = strOrNull("ext_rx", null),
    length = intOrNull("length", null),
).also { done() }

private fun Node.toApp(): AppConfig {
    val decoder = child("decoder")?.let { n ->
        DecoderConfig(n.strOrNull("dbc", null), n.childMap("signals").mapValues { it.value.toSignalMap() }).also { n.done() }
    } ?: DecoderConfig()
    val state = child("state")?.let { n ->
        val d = StateConfig()
        StateConfig(
            staleS = n.double("stale_s", d.staleS),
            pollStaleS = n.double("poll_stale_s", d.pollStaleS),
            staleOverrides = n.strDoubleMap("stale_overrides"),
            engineRunningRpm = n.double("engine_running_rpm", d.engineRunningRpm),
            steerRateAlpha = n.double("steer_rate_alpha", d.steerRateAlpha),
        ).also { n.done() }
    } ?: StateConfig()
    val interlock = child("interlock")?.let { n ->
        val d = InterlockConfig()
        InterlockConfig(
            allowedGears = n.strList("allowed_gears", d.allowedGears),
            maxSpeedKph = n.double("max_speed_kph", d.maxSpeedKph),
            requireGear = n.bool("require_gear", d.requireGear),
            requireSpeed = n.bool("require_speed", d.requireSpeed),
            requireEngineRunning = n.bool("require_engine_running", d.requireEngineRunning),
            requireLink = n.bool("require_link", d.requireLink),
            requireParkingBrake = n.bool("require_parking_brake", d.requireParkingBrake),
            warnRpm = n.double("warn_rpm", d.warnRpm),
            recoverS = n.double("recover_s", d.recoverS),
        ).also { n.done() }
    } ?: InterlockConfig()
    val publisher = child("publisher")?.let { n ->
        PublisherConfig(n.str("host", "0.0.0.0"), n.int("port", 8765), n.double("rate_hz", 30.0)).also { n.done() }
    } ?: PublisherConfig()
    val logging = child("logging")?.let { n ->
        val d = LoggingConfig()
        LoggingConfig(
            dir = n.str("dir", d.dir),
            candump = n.bool("candump", d.candump),
            signalsCsv = n.bool("signals_csv", d.signalsCsv),
            csvHz = n.double("csv_hz", d.csvHz),
            rotateMb = n.double("rotate_mb", d.rotateMb),
            keepMb = n.double("keep_mb", d.keepMb),
            minFreeMb = n.double("min_free_mb", d.minFreeMb),
            label = n.str("label", d.label),
            level = n.str("level", d.level),
        ).also { n.done() }
    } ?: LoggingConfig()
    val transport = child("transport")?.toTransport() ?: TransportConfig()
    val vehicle = child("vehicle")?.toVehicle() ?: VehicleConfig()
    ignore("base_dir")
    ignore("vehicle_id")
    return AppConfig(transport, decoder, state, interlock, publisher, logging, vehicle).also { done() }
}

// --------------------------------------------------------------------------- public API

object ConfigLoader {
    /** Các mục được phép trong hồ sơ xe (vehicles/<id>.yaml) — giống VEHICLE_SECTIONS của bản Python. */
    val VEHICLE_SECTIONS = listOf("vehicle", "transport", "decoder")

    private fun parseYaml(text: String, name: String): Map<*, *> {
        val raw: Any? = try {
            // CoreSchema (YAML 1.2 core) gần với PyYAML nhất: true/false, số nguyên/thực, null, ~
            Load(LoadSettings.builder().setLabel(name).setSchema(CoreSchema()).build()).loadFromString(text)
        } catch (e: YamlEngineException) {
            throw ConfigError("$name: YAML sai cú pháp — ${e.message}")
        }
        return when (raw) {
            null -> emptyMap<String, Any?>()
            is Map<*, *> -> raw
            else -> throw ConfigError("$name: nội dung gốc phải là mapping")
        }
    }

    private fun build(map: Map<*, *>, baseDir: String, vehicleId: String = ""): AppConfig {
        val cfg = Node("config", map).toApp()
        cfg.baseDir = baseDir
        cfg.vehicleId = vehicleId
        validate(cfg)
        return cfg
    }

    fun parse(text: String, baseDir: String, name: String = "config"): AppConfig = build(parseYaml(text, name), baseDir)

    fun readYaml(file: File, what: String = "config"): Map<*, *> {
        val f = file.absoluteFile
        if (!f.isFile) throw ConfigError("Không tìm thấy file $what: $f")
        val text = try {
            f.readText(Charsets.UTF_8)
        } catch (e: Exception) {
            throw ConfigError("${f.name}: không đọc được (${e.message})")
        }
        return parseYaml(text, f.name)
    }

    /** Đọc hồ sơ xe + kiểm tra phạm vi được phép. `decoder.dbc` tương đối -> tuyệt đối theo thư mục file xe. */
    fun readVehicleOverlay(file: File): Map<Any?, Any?> {
        val f = canonical(file)
        val raw = LinkedHashMap<Any?, Any?>(readYaml(f, "hồ sơ xe"))
        val extra = raw.keys.map { it.toString() }.filter { it !in VEHICLE_SECTIONS }.sorted()
        if (extra.isNotEmpty()) {
            throw ConfigError(
                "${f.name}: hồ sơ xe chỉ được khai báo $VEHICLE_SECTIONS, không được có $extra " +
                    "(interlock/state/publisher/logging do hồ sơ adapter quyết định — file xe không thể nới lỏng an toàn)",
            )
        }
        val veh = raw["vehicle"]
        if (veh !is Map<*, *> || (veh["name"]?.toString() ?: "").isBlank()) {
            throw ConfigError("${f.name}: hồ sơ xe cần mục vehicle.name (tên hiển thị)")
        }
        val t = raw["transport"]
        if (t != null) {
            if (t !is Map<*, *> || t.keys.any { it != "elm" }) throw ConfigError("${f.name}: transport trong hồ sơ xe chỉ được có 'elm'")
            val elm = t["elm"]
            if (elm != null && (elm !is Map<*, *> || elm.containsKey("link"))) {
                throw ConfigError("${f.name}: transport.elm.link thuộc về adapter, không khai báo trong hồ sơ xe")
            }
        }
        val dec = raw["decoder"]
        if (dec is Map<*, *>) {
            val dbc = dec["dbc"]?.toString()
            if (!dbc.isNullOrEmpty() && !File(dbc).isAbsolute) {
                raw["decoder"] = LinkedHashMap<Any?, Any?>(dec).apply { put("dbc", canonical(File(f.parentFile, dbc)).path) }
            }
        }
        return raw
    }

    /**
     * Ghép hồ sơ xe lên config gốc: mapping ghép đệ quy, list/giá trị thay thế; `decoder` thay CẢ khối
     * (mapping tín hiệu phải đi cùng đúng file DBC của nó).
     */
    fun mergeVehicle(base: Map<*, *>, overlay: Map<*, *>): Map<*, *> {
        fun merge(a: Any?, b: Any?, path: List<String>): Any? {
            if (a is Map<*, *> && b is Map<*, *> && path != listOf("decoder")) {
                val out = LinkedHashMap<Any?, Any?>(a)
                for ((k, v) in b) out[k] = if (a.containsKey(k)) merge(a[k], v, path + k.toString()) else v
                return out
            }
            return b
        }
        return merge(base, overlay, emptyList()) as Map<*, *>
    }

    /** Phần `vehicle` của một hồ sơ xe (đã kiểm tra) — để liệt kê / tự nhận xe mà không cần ghép cả config. */
    fun readVehicle(file: File): VehicleConfig {
        val raw = readVehicleOverlay(file)
        val v = Node("vehicle", raw["vehicle"] as Map<*, *>).toVehicle()
        validateVehicle(v)
        return v
    }

    /** Nạp hồ sơ adapter [file], ghép thêm hồ sơ xe [vehicle] (vehicles/<id>.yaml) nếu có. */
    fun load(file: File, vehicle: File? = null): AppConfig {
        val f = file.absoluteFile
        var raw: Map<*, *> = readYaml(f)
        var vehicleId = ""
        if (vehicle != null) {
            val vf = canonical(vehicle)
            val overlay = readVehicleOverlay(vf)
            val t = raw["transport"]
            if (t is Map<*, *> && t["type"] == "simulator") {
                throw ConfigError("${f.name}: xe giả lập dùng DBC riêng — không ghép được hồ sơ xe ${vf.name}")
            }
            raw = mergeVehicle(raw, overlay)
            vehicleId = vf.nameWithoutExtension
        }
        return build(raw, f.parentFile?.absolutePath ?: ".", vehicleId)
    }

    private fun canonical(f: File): File = try {
        f.canonicalFile
    } catch (_: Exception) {
        f.absoluteFile
    }

    private val WMI = Regex("^[A-HJ-NPR-Z0-9]{3}$") // ký tự VIN không có I, O, Q

    fun validateVehicle(v: VehicleConfig, where: String = "vehicle") {
        v.wmi.forEachIndexed { i, w ->
            if (!WMI.matches(w.uppercase())) throw ConfigError("$where.wmi[$i]: '$w' phải là 3 ký tự VIN (chữ/số, không có I O Q)")
        }
        if (v.years.isNotEmpty() && (v.years.size != 2 || v.years[0] < 1980 || v.years[0] > v.years[1] || v.years[1] > 2100)) {
            throw ConfigError("$where.years: cần [năm_đầu, năm_cuối] trong 1980..2100, nhận ${v.years}")
        }
        v.vinPattern?.let {
            try {
                Regex(it)
            } catch (e: java.util.regex.PatternSyntaxException) {
                throw ConfigError("$where.vin_pattern: regex sai — ${e.description}")
            }
        }
        if (v.fingerprint.size > MAX_FINGERPRINT) {
            throw ConfigError("$where.fingerprint: tối đa $MAX_FINGERPRINT câu hỏi (đang có ${v.fingerprint.size})")
        }
        v.fingerprint.forEachIndexed { i, p ->
            val w = "$where.fingerprint[$i]"
            val req = hexField("$w.request", p.request, even = true)
            if (req.substring(0, 2).toInt(16) !in com.obdpi.core.elm.ElmProtocol.READ_ONLY_SERVICES) {
                throw ConfigError(
                    "$w.request ${p.request}: chỉ cho phép service đọc " +
                        com.obdpi.core.elm.ElmProtocol.READ_ONLY_SERVICES.sorted().map { "%02X".format(it) },
                )
            }
            val header = hexField("$w.header", p.header, lengths = listOf(3, 8))
            p.rx?.let { hexField("$w.rx", it, lengths = listOf(3, 8)) }
            p.extAddr?.let { hexField("$w.ext_addr", it, lengths = listOf(1, 2)) }
            p.extRx?.let {
                hexField("$w.ext_rx", it, lengths = listOf(1, 2))
                if (p.extAddr == null) throw ConfigError("$w: ext_rx chỉ dùng kèm ext_addr")
            }
            if (p.rx == null && (p.extAddr != null || header.length != 3)) {
                throw ConfigError("$w: cần 'rx' khi có ext_addr hoặc header 29-bit (chỉ header 11-bit mới mặc định rx = header + 8)")
            }
            p.length?.let { if (it !in 0..4095) throw ConfigError("$w.length phải trong 0..4095") }
        }
    }

    const val MAX_FINGERPRINT = 8 // câu hỏi vân tay tối đa mỗi hồ sơ xe

    private val HEX = Regex("^[0-9A-Fa-f]+$")

    private fun hexField(where: String, value: String, lengths: Collection<Int>? = null, even: Boolean = false): String {
        val v = value.replace(" ", "")
        if (v.isEmpty() || !HEX.matches(v)) throw ConfigError("$where: '$value' không phải số hex")
        if (lengths != null && v.length !in lengths) {
            throw ConfigError("$where: '$value' phải dài ${lengths.joinToString(" hoặc ")} ký tự hex")
        }
        if (even && v.length % 2 != 0) throw ConfigError("$where: '$value' phải có số ký tự hex chẵn (mỗi byte 2 ký tự)")
        return v
    }

    private fun positive(where: String, value: Double, allowZero: Boolean = false) {
        if (value < 0 || (value == 0.0 && !allowZero) || value.isNaN()) {
            throw ConfigError("$where phải ${if (allowZero) ">= 0" else "> 0"} (đang là $value)")
        }
    }

    fun validate(cfg: AppConfig) {
        validateVehicle(cfg.vehicle)
        val t = cfg.transport
        if (t.type !in setOf("elm", "socketcan", "replay", "simulator")) throw ConfigError("transport.type không hợp lệ: ${t.type}")
        if (t.elm.mode !in setOf("monitor", "poll", "hybrid")) throw ConfigError("transport.elm.mode không hợp lệ: ${t.elm.mode}")
        if (t.elm.link.type !in setOf("rfcomm", "serial", "tcp")) {
            throw ConfigError("transport.elm.link.type không hợp lệ: ${t.elm.link.type}")
        }
        if (t.elm.useStFilters !in setOf("auto", "true", "false")) {
            throw ConfigError("transport.elm.use_st_filters phải là auto | true | false")
        }
        t.elm.monitorIds.forEachIndexed { i, x ->
            val v = hexField("transport.elm.monitor_ids[$i]", x, lengths = (1..8).toList())
            if (v.toLong(16) > 0x1FFFFFFF) throw ConfigError("transport.elm.monitor_ids[$i]: $x vượt quá CAN ID 29-bit")
        }
        t.elm.poll.forEachIndexed { i, req ->
            val where = "transport.elm.poll[$i]"
            if ((req.pid == null) == (req.request == null)) throw ConfigError("$where: cần đúng một trong 'pid' hoặc 'request'")
            req.pid?.let {
                val pid = hexField("$where.pid", it, lengths = listOf(1, 2)).toInt(16)
                if (pid !in Pids.ALL) {
                    throw ConfigError("$where.pid $it: chưa có trong bảng PID (có: ${Pids.ALL.keys.sorted().map { p -> "%02X".format(p) }})")
                }
            }
            req.request?.let {
                if (req.name == null && req.signal == null) throw ConfigError("$where: request tuỳ biến cần 'name' (tên tín hiệu)")
                hexField("$where.request", it, even = true)
            }
            req.header?.let { hexField("$where.header", it, lengths = listOf(3, 6, 8)) }
            req.rx?.let { hexField("$where.rx", it, lengths = listOf(3, 8)) }
            req.extAddr?.let {
                hexField("$where.ext_addr", it, lengths = listOf(1, 2))
                if (req.pid != null || req.header == null || req.rx == null) {
                    throw ConfigError(
                        "$where: ext_addr chỉ dùng với 'request' và cần kèm 'header' + 'rx' " +
                            "(BMW: header 6F1, rx = 6 + địa chỉ ECU, ví dụ ext_addr 18 -> rx 618)",
                    )
                }
            }
            req.extRx?.let {
                hexField("$where.ext_rx", it, lengths = listOf(1, 2))
                if (req.extAddr == null) {
                    throw ConfigError("$where: ext_rx chỉ dùng kèm ext_addr (Toyota: header 750, ext_addr 40, ext_rx 40, rx 758)")
                }
            }
            req.responsePrefix?.let { hexField("$where.response_prefix", it, even = true) }
            if (req.every < 1) throw ConfigError("$where: every phải >= 1")
            if (req.length !in 1..8 || req.byte < 0) throw ConfigError("$where: cần byte >= 0 và 1 <= length <= 8")
            req.bit?.let { if (it !in 0 until 8 * req.length) throw ConfigError("$where: bit phải trong [0, ${8 * req.length - 1}]") }
            req.calib?.let {
                if (it.size != 2 || it[0] == it[1]) {
                    throw ConfigError("$where: calib phải là [raw_khi_nhả, raw_khi_đạp_hết] với 2 số khác nhau")
                }
            }
        }
        if (t.type == "replay" && t.replay.path.isEmpty()) throw ConfigError("transport.replay.path là bắt buộc khi type=replay")
        positive("transport.elm.hybrid_monitor_ms", t.elm.hybridMonitorMs.toDouble())
        cfg.decoder.signals.forEach { (name, m) ->
            m.holdTrueS?.let { positive("decoder.signals.$name.hold_true_s", it, allowZero = true) }
        }
        positive("state.stale_s", cfg.state.staleS)
        positive("state.poll_stale_s", cfg.state.pollStaleS)
        val il = cfg.interlock
        val bad = il.allowedGears.filter { it.uppercase() !in Contract.GEAR_VALUES || it.uppercase() == "UNKNOWN" }
        if (bad.isNotEmpty() || il.allowedGears.isEmpty()) {
            throw ConfigError("interlock.allowed_gears không hợp lệ: ${il.allowedGears} (chọn trong P R N D S L M)")
        }
        positive("interlock.recover_s", il.recoverS, allowZero = true)
        if (cfg.publisher.rateHz <= 0 || cfg.publisher.rateHz > 200) throw ConfigError("publisher.rate_hz phải trong (0, 200]")
        if (cfg.publisher.port !in 0..65535) throw ConfigError("publisher.port phải trong [0, 65535]")
        positive("logging.rotate_mb", cfg.logging.rotateMb)
        positive("logging.keep_mb", cfg.logging.keepMb, allowZero = true)
        positive("logging.min_free_mb", cfg.logging.minFreeMb, allowZero = true)
        positive("logging.csv_hz", cfg.logging.csvHz)
    }
}
