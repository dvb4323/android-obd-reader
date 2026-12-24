package com.obdpi.trainer

import kotlin.math.hypot
import kotlin.math.sqrt
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.double
import kotlinx.serialization.json.int
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.long
import kotlinx.serialization.json.put

/** How long the accelerator position is scored once it first reaches the target band. */
internal const val ACCEL_SCORED_MS = 10_000L
internal const val ACCEL_REACH_MS = 5_000L
/** Share of the scored time to spend in the band. */
internal const val ACCEL_PASS_PERCENT = 80
private const val ACCEL_TARGET = (ACCEL_TARGET_MIN + ACCEL_TARGET_MAX) / 2.0

internal fun inAccelBand(percent: Double) = percent >= ACCEL_TARGET_MIN && percent <= ACCEL_TARGET_MAX

/** The rules an attempt was judged by. Attempts under older rules stay readable but aren't compared with new ones. */
internal fun ruleVersion(exercise: Exercise) = when (exercise) {
    Exercise.BRAKE_HOLD, Exercise.STEERING -> 1
    Exercise.BRAKE_REACTION, Exercise.ACCEL_HOLD -> 2
}

/** What one attempt measured beyond pass or fail. */
internal sealed interface PracticeScore {
    fun encode(): String
}

/** [releases] counts times the brake came up before the hold was complete. */
internal data class BrakeHoldScore(val releases: Int) : PracticeScore {
    override fun encode() = buildJsonObject { put("releases", releases) }.toString()
}

/** Pedal control over [scoredMs], starting when the pedal first reached the band [reachMs] after the cue. */
internal data class AccelScore(
    val reachMs: Long,
    val scoredMs: Long,
    val inBandMs: Long,
    val meanPercent: Double,
    /** Standard deviation of the position: how much the pedal wandered, wherever it was held. */
    val spreadPercent: Double,
    val exits: Int,
    /** When it was in the band, as a [BandSlots.pattern]. Empty for attempts saved before this was kept. */
    val pattern: String = "",
) : PracticeScore {
    /** Rounded down, so 79,9 % never reads as the 80 % needed to pass. */
    val bandPercent get() = if (scoredMs == 0L) 0 else (inBandMs * 100 / scoredMs).toInt()

    /** Root mean square distance from the middle of the band. Combines a wrong position with an unsteady one. */
    val errorPercent get() = hypot(meanPercent - ACCEL_TARGET, spreadPercent)
    val passed get() = scoredMs >= ACCEL_SCORED_MS && inBandMs * 100 >= scoredMs * ACCEL_PASS_PERCENT

    override fun encode() = buildJsonObject {
        put("reach_ms", reachMs)
        put("scored_ms", scoredMs)
        put("in_band_ms", inBandMs)
        put("mean_pct", meanPercent)
        put("spread_pct", spreadPercent)
        put("exits", exits)
        put("pattern", pattern)
    }.toString()
}

/** Adds up a scored hold. Each position counts for the time until the next sample, so uneven samples don't skew it. */
internal class AccelTracker(private val reachMs: Long, startedAt: Long, private var position: Double) {
    private val endsAt = startedAt + ACCEL_SCORED_MS
    private var lastAt = startedAt
    private var scoredMs = 0L
    private var inBandMs = 0L
    private var sum = 0.0
    private var squares = 0.0
    private var exits = 0
    private val slots = BandSlots()

    val done get() = lastAt >= endsAt

    fun add(at: Long, percent: Double) {
        val until = minOf(at, endsAt)
        val ms = until - lastAt
        scoredMs += ms
        if (inAccelBand(position)) {
            inBandMs += ms
            if (!inAccelBand(percent) && at < endsAt) exits++
        }
        slots.update(scoredMs, inBandMs)
        // Relative to the target keeps the squares small and the subtraction below accurate.
        val offset = position - ACCEL_TARGET
        sum += offset * ms
        squares += offset * offset * ms
        lastAt = until
        position = percent
    }

    fun score(): AccelScore? {
        if (scoredMs == 0L) return null
        val mean = sum / scoredMs
        val spread = sqrt((squares / scoredMs - mean * mean).coerceAtLeast(0.0))
        return AccelScore(reachMs, scoredMs, inBandMs, ACCEL_TARGET + mean, spread, exits, slots.pattern)
    }
}

/** Null when nothing was scored, for attempts saved before scores existed, and for unreadable data. */
internal fun decodeScore(exercise: Exercise?, text: String?): PracticeScore? {
    if (exercise == null || text == null) return null
    return try {
        val json = Json.parseToJsonElement(text).jsonObject
        when (exercise) {
            Exercise.BRAKE_HOLD -> BrakeHoldScore(json.value("releases").int)
            Exercise.BRAKE_REACTION -> ReactionSeries.from(json)
            Exercise.ACCEL_HOLD -> AccelScore(
                json.value("reach_ms").long, json.value("scored_ms").long, json.value("in_band_ms").long,
                json.value("mean_pct").double, json.value("spread_pct").double, json.value("exits").int,
                json["pattern"]?.jsonPrimitive?.content.orEmpty(),
            )
            Exercise.STEERING -> SteeringScore(
                json.getValue("steps_ms").jsonArray.map { it.jsonPrimitive.long }, json.value("exits").int,
            )
        }
    } catch (_: IllegalArgumentException) {
        null
    } catch (_: NoSuchElementException) {
        null
    }
}

private fun JsonObject.value(key: String) = getValue(key).jsonPrimitive
