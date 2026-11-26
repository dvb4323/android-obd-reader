package com.obdpi.client.sample

import com.obdpi.client.VehicleSnapshot
import kotlin.math.abs

/**
 * VÍ DỤ cách chấm một thử thách bằng dữ liệu của gateway — teammate thay bằng thiết kế của mình
 * (bản Python tương đương: examples/trainer_console.py).
 *
 * Thể hiện 3 quy tắc BẮT BUỘC của hợp đồng v1 (docs/CONTRACT.md):
 *  1. chỉ dùng giá trị khi `isValid(name)` — tín hiệu chưa có/đã cũ thì TẠM DỪNG, không chấm trượt;
 *  2. `interlockOk == false` -> TẠM DỪNG ngay (không tính giờ), hiển thị lý do cho người học;
 *  3. `client.latest() == null` (mất dữ liệu > 0,5 s) -> TẠM DỪNG.
 *
 * ```kotlin
 * val course = listOf(SteerAndHold(90.0), BrakeReaction(), TurnSignalOn("LEFT"))
 * // mỗi 33 ms trên UI: val r = course[i].update(client.latest(), 0.033)
 * ```
 */
enum class Outcome { RUNNING, PAUSED, PASSED, FAILED }

abstract class Challenge(val name: String, val instruction: String, private val timeLimitS: Double) {
    var elapsedS = 0.0
        private set
    var outcome = Outcome.RUNNING
        private set

    /** Lý do đang tạm dừng (để UI hiển thị), null nếu đang chạy. */
    var pauseReason: String? = null
        private set

    /** Các tín hiệu thử thách cần — xe không có thì UI nên ẩn thử thách (quy tắc 4). */
    abstract val requiredSignals: List<String>

    fun update(s: VehicleSnapshot?, dtS: Double): Outcome {
        if (outcome == Outcome.PASSED || outcome == Outcome.FAILED) return outcome
        pauseReason = when {
            s == null -> "mất dữ liệu từ xe"
            !s.interlockOk -> s.interlock.reasons.joinToString().ifEmpty { "interlock" }
            requiredSignals.any { !s.isValid(it) } -> "chưa có tín hiệu ${requiredSignals.filter { !s.isValid(it) }}"
            else -> null
        }
        if (pauseReason != null) return Outcome.PAUSED // không tính giờ khi tạm dừng
        elapsedS += dtS
        val r = judge(s!!, dtS)
        outcome = if (r == Outcome.RUNNING && elapsedS > timeLimitS) Outcome.FAILED else r
        return outcome
    }

    protected abstract fun judge(s: VehicleSnapshot, dtS: Double): Outcome
}

/** Đánh lái tới [targetDeg] (DƯƠNG = trái) trong dung sai và giữ [holdS] giây. */
class SteerAndHold(
    private val targetDeg: Double,
    private val toleranceDeg: Double = 10.0,
    private val holdS: Double = 2.0,
    timeLimitS: Double = 15.0,
) : Challenge(
    "steer_${targetDeg.toInt()}",
    "Đánh lái ${if (targetDeg >= 0) "TRÁI" else "PHẢI"} ${abs(targetDeg).toInt()}° và giữ ${holdS.toInt()} giây",
    timeLimitS,
) {
    private var held = 0.0
    override val requiredSignals = listOf("steer_deg")

    override fun judge(s: VehicleSnapshot, dtS: Double): Outcome {
        held = if (abs(s.steerDeg!! - targetDeg) <= toleranceDeg) held + dtS else 0.0
        return if (held >= holdS) Outcome.PASSED else Outcome.RUNNING
    }
}

/** Phản xạ: đạp phanh trong [reactionLimitS] giây kể từ khi thử thách bắt đầu chạy. */
class BrakeReaction(reactionLimitS: Double = 1.5) :
    Challenge("brake_reaction", "ĐẠP PHANH ngay!", reactionLimitS) {
    override val requiredSignals = listOf("brake_on")
    override fun judge(s: VehicleSnapshot, dtS: Double) = if (s.brakeOn == true) Outcome.PASSED else Outcome.RUNNING
}

/** Bật xi-nhan [side] (LEFT/RIGHT) và giữ [holdS] giây — gateway đã lọc nhấp nháy của đèn. */
class TurnSignalOn(private val side: String = "LEFT", private val holdS: Double = 1.5, timeLimitS: Double = 10.0) :
    Challenge("turn_${side.lowercase()}", "Bật xi-nhan ${if (side == "LEFT") "TRÁI" else "PHẢI"}", timeLimitS) {
    private var held = 0.0
    override val requiredSignals = listOf("turn_signal")

    override fun judge(s: VehicleSnapshot, dtS: Double): Outcome {
        held = if (s.turnSignal == side) held + dtS else 0.0
        return if (held >= holdS) Outcome.PASSED else Outcome.RUNNING
    }
}
