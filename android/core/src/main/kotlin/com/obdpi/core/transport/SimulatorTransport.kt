package com.obdpi.core.transport

import com.obdpi.core.CanFrame
import com.obdpi.core.Clock
import com.obdpi.core.LinkState
import com.obdpi.core.LinkStatus
import com.obdpi.core.Sink
import com.obdpi.core.config.ConfigError
import com.obdpi.core.config.SimulatorConfig
import com.obdpi.core.dbc.DbcDatabase
import com.obdpi.core.dbc.DbcError
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.doubleOrNull
import java.io.File
import java.util.Random
import kotlin.math.PI
import kotlin.math.max
import kotlin.math.sin

/**
 * Xe GIẢ LẬP số tự động: sinh CAN frame thật (encode bằng dbc/sim_vehicle.dbc) -> đi qua ĐÚNG pipeline như xe thật.
 * Bản Kotlin của src/obdpi/transports/simulator.py — kịch bản phải giống nhau.
 *
 * Kịch bản "demo" lặp mỗi 60 s (xem [demoScenario]). Điều khiển trực tiếp qua WebSocket:
 *   {"cmd": "sim_set", "steer_deg": -90, "gear": "D", "turn_signal": "LEFT"}   ghi đè giá trị
 *   {"cmd": "sim_reset"}                                                       bỏ ghi đè
 */
class SimulatorTransport(val cfg: SimulatorConfig, dbcFile: File) : Transport("simulator") {
    private val db: DbcDatabase = try {
        DbcDatabase.load(dbcFile)
    } catch (e: DbcError) {
        throw ConfigError("Simulator: ${e.message}")
    }
    private val lock = Any()
    private val overrides = LinkedHashMap<String, Any>()
    private val rng = Random(42)
    private val noise = (0 until cfg.noiseIds).map { 0x100 + 0x45 * it }
    private var rpm = 780.0
    private var counter = 0
    private var prevSteer: Pair<Double, Double>? = null
    private var t0 = Clock.monotonic()

    init {
        val missing = REQUIRED_MESSAGES.filter { db.message(it) == null }
        if (missing.isNotEmpty()) throw ConfigError("Simulator cần dbc/sim_vehicle.dbc (thiếu message $missing trong ${dbcFile.name})")
        if (cfg.scenario !in setOf("demo", "idle")) throw ConfigError("transport.simulator.scenario phải là demo | idle")
        stat("frames", 0L)
        stat("scenario", cfg.scenario)
    }

    // ------------------------------------------------------------------ control (từ WebSocket)

    override fun control(cmd: String, msg: JsonObject): Map<String, Any?> {
        when (cmd) {
            "sim_reset" -> {
                synchronized(lock) { overrides.clear() }
                return mapOf("overrides" to emptyMap<String, Any>())
            }
            "sim_set" -> {
                val updates = LinkedHashMap<String, Any>()
                for ((k, v) in msg) {
                    if (k == "cmd" || k == "id") continue
                    val parser = OVERRIDABLE[k]
                        ?: throw IllegalArgumentException("sim_set: không hỗ trợ '$k' (hỗ trợ: ${OVERRIDABLE.keys.sorted()})")
                    updates[k] = parser(k, v) // kiểm tra TẤT CẢ trước khi áp dụng: lỗi -> không đổi gì
                }
                synchronized(lock) {
                    overrides.putAll(updates)
                    return mapOf("overrides" to LinkedHashMap(overrides))
                }
            }
        }
        return super.control(cmd, msg)
    }

    // ------------------------------------------------------------------ generation

    private fun values(t: Double, dt: Double): MutableMap<String, Any> {
        val s = demoScenario(if (cfg.scenario == "demo") t else 4.0) // idle: đứng yên ở N, đã cài dây
        synchronized(lock) { s.putAll(overrides) }
        // vòng tua đáp ứng bàn đạp ga với độ trễ bậc 1 (tau = 0,3 s); vào D/R khi đứng yên -> tải hộp số làm tụt ~60 rpm
        val loaded = s["gear"] in setOf("D", "R")
        val target = 780.0 - (if (loaded) 60.0 else 0.0) + (s["accel_pct"] as Double) * 45.0
        rpm += (target - rpm) * minOf(1.0, dt / 0.3)
        s["rpm"] = rpm + (rng.nextDouble() * 16.0 - 8.0)
        // Tốc độ lái tính theo CÙNG mốc thời gian t của kịch bản (đo đồng hồ lần nữa sẽ lệch vài ms -> nhiễu lớn)
        val steer = s["steer_deg"] as Double
        s["steer_rate"] = prevSteer?.let { (pv, pt) -> if (t > pt) (steer - pv) / (t - pt) else 0.0 } ?: 0.0
        prevSteer = steer to t
        return s
    }

    private fun encode(name: String, s: Map<String, Any>): CanFrame {
        fun d(k: String) = (s[k] as Number).toDouble()
        fun b(k: String) = if (s[k] == true) 1.0 else 0.0
        val data: Map<String, Double> = when (name) {
            "STEERING" -> {
                counter = (counter + 1) and 0xF
                mapOf(
                    "STEER_ANGLE" to d("steer_deg").coerceIn(-3276.0, 3276.0),
                    "STEER_RATE" to d("steer_rate").toInt().coerceIn(-32000, 32000).toDouble(),
                    "STEER_COUNTER" to counter.toDouble(),
                )
            }
            "PEDALS" -> mapOf(
                "ACCEL_PEDAL" to d("accel_pct").coerceIn(0.0, 100.0),
                "BRAKE_PRESSED" to b("brake_on"),
                "BRAKE_PEDAL" to d("brake_pct").coerceIn(0.0, 100.0),
            )
            "TRANSMISSION" -> mapOf("GEAR_LEVER" to (GEAR_RAW[s["gear"]] ?: 2).toDouble(), "PARKING_BRAKE" to b("parking_brake"))
            "BODY" -> {
                val turn = s["turn_signal"]
                val lit = ((Clock.monotonic() - t0) % BLINK_PERIOD_S) < BLINK_PERIOD_S / 2 // đèn nhấp nháy như xe thật
                mapOf(
                    "TURN_LEFT_LAMP" to if (lit && (turn == "LEFT" || turn == "HAZARD")) 1.0 else 0.0,
                    "TURN_RIGHT_LAMP" to if (lit && (turn == "RIGHT" || turn == "HAZARD")) 1.0 else 0.0,
                    "SEATBELT_DRIVER" to b("seatbelt_on"),
                    "DOOR_OPEN_ANY" to b("door_open"),
                )
            }
            else -> mapOf(
                "ENGINE_RPM" to d("rpm").coerceIn(0.0, 16000.0),
                "VEHICLE_SPEED" to d("speed_kph").coerceIn(0.0, 655.0),
                "COOLANT_TEMP" to 88.0,
            )
        }
        val msg = db.message(name)!!
        return CanFrame(Clock.epoch(), msg.frameId, msg.encode(data))
    }

    private fun noiseFrame(arbId: Int): CanFrame {
        val data = ByteArray(8) { i -> (if (i % 3 == 0) rng.nextInt(256) else (arbId ushr i) and 0xFF).toByte() }
        return CanFrame(Clock.epoch(), arbId, data)
    }

    override fun run(sink: Sink) {
        sink.accept(LinkStatus(LinkState.UP, "simulator (${cfg.scenario})"))
        val start = Clock.monotonic()
        t0 = start
        var last = start
        val due = PERIODS.keys.associateWith { start }.toMutableMap()
        var noiseDue = start
        var frames = 0L
        while (!stopping) {
            val now = Clock.monotonic()
            val s = values(now - start, now - last)
            last = now
            for ((name, period) in PERIODS) {
                if (now >= due[name]!!) {
                    due[name] = max(due[name]!! + period, now - period)
                    sink.accept(encode(name, s))
                    frames++
                }
            }
            if (noise.isNotEmpty() && now >= noiseDue) {
                noiseDue = now + 0.1
                for (arb in noise) {
                    sink.accept(noiseFrame(arb))
                    frames++
                }
            }
            stat("frames", frames)
            val nextDue = minOf(due.values.min(), noiseDue)
            val wait = nextDue - Clock.monotonic()
            if (wait > 0 && waitStop(wait)) break
        }
        sink.accept(LinkStatus(LinkState.DOWN, "stopped"))
    }

    companion object {
        val GEAR_RAW = mapOf("P" to 0, "R" to 1, "N" to 2, "D" to 3)
        val TURN_VALUES = listOf("OFF", "LEFT", "RIGHT", "HAZARD")
        val REQUIRED_MESSAGES = listOf("STEERING", "PEDALS", "TRANSMISSION", "ENGINE", "BODY")
        val PERIODS = linkedMapOf("STEERING" to 0.01, "PEDALS" to 0.02, "TRANSMISSION" to 0.1, "ENGINE" to 0.02, "BODY" to 0.05)
        const val BLINK_PERIOD_S = 0.66 // đèn xi-nhan ~1,5 Hz

        private val TRUE = setOf("1", "true", "on", "yes")
        private val FALSE = setOf("0", "false", "off", "no")

        private fun asBool(key: String, v: JsonElement): Any {
            val p = v as? JsonPrimitive ?: throw IllegalArgumentException("sim_set: '$key' cần true/false, nhận $v")
            if (!p.isString) {
                p.booleanOrNull?.let { return it }
                p.doubleOrNull?.let { if (it == 0.0 || it == 1.0) return it == 1.0 }
            } else {
                val s = p.content.trim().lowercase()
                if (s in TRUE) return true
                if (s in FALSE) return false
            }
            throw IllegalArgumentException("sim_set: '$key' cần true/false, nhận $v")
        }

        private fun asFloat(lo: Double, hi: Double): (String, JsonElement) -> Any = { key, v ->
            val p = v as? JsonPrimitive
            val f = if (p != null && !p.isString && p.booleanOrNull == null) p.doubleOrNull else null
            if (f == null) throw IllegalArgumentException("sim_set: '$key' cần một số, nhận $v")
            if (!f.isFinite() || f < lo || f > hi) throw IllegalArgumentException("sim_set: '$key' phải trong [$lo, $hi], nhận $v")
            f
        }

        private fun asEnum(values: Collection<String>): (String, JsonElement) -> Any = { key, v ->
            val s = ((v as? JsonPrimitive)?.content ?: v.toString()).uppercase()
            if (s !in values) throw IllegalArgumentException("sim_set: '$key' phải là một trong ${values.joinToString("/")}, nhận $v")
            s
        }

        val OVERRIDABLE: Map<String, (String, JsonElement) -> Any> = linkedMapOf<String, (String, JsonElement) -> Any>(
            "steer_deg" to asFloat(-900.0, 900.0),
            "accel_pct" to asFloat(0.0, 100.0),
            "brake_on" to ::asBool,
            "brake_pct" to asFloat(0.0, 100.0),
            "gear" to asEnum(GEAR_RAW.keys),
            "parking_brake" to ::asBool,
            "speed_kph" to asFloat(0.0, 250.0),
            "turn_signal" to asEnum(TURN_VALUES),
            "seatbelt_on" to ::asBool,
            "door_open" to ::asBool,
        )

        /**
         * Giá trị vật lý theo thời gian (chu kỳ 60 s) — xe SỐ TỰ ĐỘNG, đúng thao tác thực tế:
         *  0–1,5 s cửa mở · 0–2,5 s ở P · đạp phanh 1,8–3 s rồi chuyển P->N · cài dây an toàn từ 3 s
         *  5–15 đánh lái ±450° · 15–21 đạp/nhả phanh · 21–30 nhấp ga · 30–35 giữ lái phải 90°
         *  35–41 giữ phanh, vào D 36–39 s (interlock: gear_not_allowed:D) rồi về N
         *  41–44 xi-nhan trái · 44–47 phải · 47–49 khẩn cấp · 49–50,5 nhả phanh tay · từ 50 s rung nhẹ vô-lăng
         */
        fun demoScenario(time: Double): MutableMap<String, Any> {
            val t = ((time % 60.0) + 60.0) % 60.0
            val s = linkedMapOf<String, Any>(
                "steer_deg" to 0.0, "accel_pct" to 0.0, "brake_on" to false, "brake_pct" to 0.0,
                "gear" to if (t < 2.5) "P" else "N", "parking_brake" to !(t >= 49.0 && t < 50.5), "speed_kph" to 0.0,
                "turn_signal" to "OFF", "seatbelt_on" to (t >= 3.0), "door_open" to (t < 1.5),
            )
            if (t >= 1.8 && t < 3.0) { // số tự động: phải đạp phanh mới ra khỏi P
                s["brake_on"] = true
                s["brake_pct"] = 50.0
            }
            when {
                t >= 5 && t < 15 -> s["steer_deg"] = 450.0 * sin(2 * PI * (t - 5) / 10.0)
                t >= 15 && t < 21 -> {
                    val on = (t - 15).toInt() % 2 == 0
                    s["brake_on"] = on
                    s["brake_pct"] = if (on) 45.0 else 0.0
                }
                t >= 21 && t < 30 -> s["accel_pct"] = max(0.0, 35.0 * sin(PI * (t - 21) / 1.5))
                t >= 30 && t < 35 -> s["steer_deg"] = -90.0
                t >= 35 && t < 41 -> {
                    s["brake_on"] = true
                    s["brake_pct"] = 60.0
                    s["gear"] = if (t >= 36 && t < 39) "D" else "N"
                }
                t >= 41 && t < 44 -> s["turn_signal"] = "LEFT"
                t >= 44 && t < 47 -> s["turn_signal"] = "RIGHT"
                t >= 47 && t < 49 -> s["turn_signal"] = "HAZARD"
                t >= 50 -> s["steer_deg"] = 8.0 * sin(2 * PI * t / 3.0)
            }
            return s
        }
    }
}
