package com.obdpi.core

import com.obdpi.core.config.StateConfig

/**
 * Trạng thái xe hiện tại + phát sinh event (bản Kotlin của src/obdpi/state.py).
 *
 * Mỗi tín hiệu có giá trị, thời điểm nhận, nguồn và cờ `valid` (còn tươi hay đã cũ). Chỉ được gọi trên thread
 * engine của [Gateway] -> không cần lock.
 */
class VehicleStateStore(
    val cfg: StateConfig,
    val interlock: SafetyInterlock,
    val linkType: String,
    private val clock: () -> Double = Clock::monotonic,
) {
    private class Entry(val value: Any?, val recvM: Double, val source: String, val ts: Double, val maxAge: Double?)

    var linkState: LinkState = LinkState.DOWN
        private set
    var linkDetail: String = ""
        private set
    var vehicleInfo: Map<String, Any?> = emptyMap()
        private set

    /** Hồ sơ xe đang dùng {"id", "name"} — kèm trong vehicle_info (key "profile"). */
    var vehicleProfile: Map<String, Any?> = emptyMap()
        private set

    private val vals = LinkedHashMap<String, Entry>()
    private val listeners = mutableListOf<(Map<String, Any?>) -> Unit>()
    private var seq = 0L
    private var lastSteer: Pair<Double, Double>? = null
    private var rateEma: Double? = null
    private var explicitRateM = -1e9
    private var turnDirect = false // DBC map thẳng `turn_signal` -> không tự suy ra từ turn_left/right
    private var lastInterlock: Boolean? = null

    // ------------------------------------------------------------------ events

    fun addListener(fn: (Map<String, Any?>) -> Unit) {
        listeners += fn
    }

    private fun emit(name: String, data: Map<String, Any?> = emptyMap()) {
        val evt = linkedMapOf<String, Any?>("v" to CONTRACT_VERSION, "type" to "event", "name" to name, "ts" to Clock.epoch())
        evt.putAll(data)
        for (fn in listeners) fn(evt)
    }

    // ------------------------------------------------------------------ inputs

    fun apply(u: SignalUpdate) {
        val nowM = clock()
        val value = Contract.coerce(u.name, u.value)
        val prev = vals[u.name]
        vals[u.name] = Entry(value, nowM, u.source, u.ts, u.maxAge)

        when {
            u.name == "steer_rate_dps" -> explicitRateM = nowM
            u.name == "steer_deg" && value is Double -> deriveSteerRate(value, u.ts, nowM)
            u.name == "turn_signal" && u.source != "derived" -> turnDirect = true
            (u.name == "turn_left" || u.name == "turn_right") && !turnDirect -> deriveTurnSignal(u.ts)
        }

        if (prev != null && prev.value != value) emitChange(u.name, prev.value, value)
    }

    private fun emitChange(name: String, old: Any?, new: Any?) {
        FROM_TO_EVENTS[name]?.let { return emit(it, linkedMapOf("from" to old, "to" to new)) }
        TOGGLE_EVENTS[name]?.let { (on, off) ->
            if (new != null) emit(if (new == true) on else off)
            return
        }
        TO_EVENTS[name]?.let { emit(it, linkedMapOf("to" to new)) }
    }

    private fun deriveSteerRate(v: Double, ts: Double, nowM: Double) {
        if (nowM - explicitRateM < 1.0) {
            lastSteer = v to ts
            return
        }
        lastSteer?.let { (pv, pts) ->
            val dt = ts - pts
            if (dt > 0 && dt < 0.5) {
                val inst = (v - pv) / dt
                val a = cfg.steerRateAlpha
                val ema = rateEma?.let { a * inst + (1 - a) * it } ?: inst
                rateEma = ema
                vals["steer_rate_dps"] = Entry(Math.round(ema * 10.0) / 10.0, nowM, "derived", ts, null)
            }
        }
        lastSteer = v to ts
    }

    /** turn_left + turn_right (thường là 2 bit đèn trong cùng message) -> turn_signal OFF/LEFT/RIGHT/HAZARD. */
    private fun deriveTurnSignal(ts: Double) {
        val left = value("turn_left").first == true
        val right = value("turn_right").first == true
        val turn = when {
            left && right -> "HAZARD"
            left -> "LEFT"
            right -> "RIGHT"
            else -> "OFF"
        }
        apply(SignalUpdate("turn_signal", turn, ts, "derived"))
    }

    fun setLink(st: LinkStatus) {
        val changed = st.state != linkState // chỉ phát event khi đổi trạng thái, không spam theo detail
        linkState = st.state
        linkDetail = st.detail
        if (changed) emit("link_changed", linkedMapOf("state" to st.state.wire, "detail" to st.detail))
    }

    fun setVehicleProfile(profile: Map<String, Any?>) {
        vehicleProfile = LinkedHashMap(profile)
        vehicleInfo = LinkedHashMap(vehicleInfo).apply { put("profile", vehicleProfile) }
    }

    fun setVehicleInfo(info: VehicleInfo) {
        vehicleInfo = if (vehicleProfile.isEmpty()) info.toMap() else LinkedHashMap(info.toMap()).apply { put("profile", vehicleProfile) }
        emit("vehicle_info", linkedMapOf("vehicle" to vehicleInfo))
    }

    // ------------------------------------------------------------------ outputs

    private fun limit(name: String, e: Entry): Double {
        cfg.staleOverrides[name]?.let { return it }
        if (e.source.startsWith("pid:") || e.source.startsWith("uds:")) return maxOf(cfg.pollStaleS, e.maxAge ?: 0.0)
        return e.maxAge?.takeIf { it > 0 } ?: cfg.staleS
    }

    /** (giá trị, còn tươi?) */
    fun value(name: String): Pair<Any?, Boolean> {
        val e = vals[name] ?: return null to false
        return e.value to (clock() - e.recvM <= limit(name, e))
    }

    fun ageS(name: String): Double? = vals[name]?.let { Math.round((clock() - it.recvM) * 1000.0) / 1000.0 }

    /** Giá trị + valid của tín hiệu chuẩn, KHÔNG tăng seq và không đánh giá interlock. */
    fun coreView(): LinkedHashMap<String, Any?> {
        val out = LinkedHashMap<String, Any?>()
        val valid = LinkedHashMap<String, Boolean>()
        for (name in Contract.CORE_NAMES) {
            val (v, ok) = value(name)
            out[name] = v
            valid[name] = ok
        }
        val rpm = out["rpm"] as? Double
        val running: Boolean? = if (valid["rpm"] == true && rpm != null) rpm >= cfg.engineRunningRpm else null
        out["engine_running"] = running
        valid["engine_running"] = running != null
        out["valid"] = valid
        out["link"] = linkedMapOf("type" to linkType, "state" to linkState.wire, "detail" to linkDetail)
        return out
    }

    /** Bản tin `state` theo hợp đồng v1 (docs/CONTRACT.md). */
    fun snapshot(): Map<String, Any?> {
        seq++
        val out = LinkedHashMap<String, Any?>()
        out["v"] = CONTRACT_VERSION
        out["type"] = "state"
        out["seq"] = seq
        out["ts"] = Math.round(Clock.epoch() * 1000.0) / 1000.0
        val view = coreView()
        val link = view.remove("link")
        out.putAll(view)

        val extra = LinkedHashMap<String, Any?>()
        val extraValid = LinkedHashMap<String, Boolean>()
        for (name in vals.keys) {
            if (name !in CORE_SET) {
                val (v, ok) = value(name)
                extra[name] = v
                extraValid[name] = ok
            }
        }
        out["extra"] = extra
        out["extra_valid"] = extraValid
        out["link"] = link

        val res = interlock.evaluate(out)
        out["interlock"] = res.toMap() + ("manual" to interlock.manual())
        if (res.ok != lastInterlock) {
            lastInterlock = res.ok
            emit("interlock_changed", linkedMapOf("ok" to res.ok, "reasons" to res.reasons))
        }
        return out
    }

    companion object {
        private val CORE_SET = Contract.CORE_NAMES.toSet()

        // Event khi tín hiệu rời rạc đổi giá trị (không phát cho giá trị đầu tiên nhận được).
        val FROM_TO_EVENTS = mapOf("gear" to "gear_changed", "turn_signal" to "turn_signal_changed")
        val TOGGLE_EVENTS = mapOf("brake_on" to ("brake_pressed" to "brake_released"))
        val TO_EVENTS = mapOf("parking_brake" to "parking_brake_changed", "seatbelt_on" to "seatbelt_changed", "door_open" to "door_changed")
    }
}
