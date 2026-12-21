package com.obdpi.trainer

import kotlin.math.roundToLong
import kotlin.math.sqrt
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.int
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.long
import kotlinx.serialization.json.put

/** Cues answered or missed in one session. A single reaction varies too much to describe a learner. */
internal const val REACTION_TRIES = 5
/** Cues to answer in time to pass, leaving room for one lapse. */
internal const val REACTION_PASS_TRIES = 4
/** Early presses allowed. One more ends the session, so pressing at random can't pass. */
internal const val REACTION_FALSE_STARTS = 2
/** Faster than anyone reacts to a visual cue, so the press must have started before it. */
internal const val ANTICIPATION_MS = 100L
internal const val CUE_DELAY_MIN_MS = 1_000L
internal const val CUE_DELAY_MAX_MS = 4_000L
/** How long each result stays on screen before the wait for the next cue. */
internal const val REACTION_FEEDBACK_MS = 1_200L

/** One reaction session: a time per cue, null where the cue was missed, plus presses made before a cue. */
internal data class ReactionSeries(val triesMs: List<Long?> = emptyList(), val falseStarts: Int = 0) {
    private val answered = triesMs.filterNotNull()

    val inTime get() = answered.size
    val passed get() = inTime >= REACTION_PASS_TRIES && falseStarts <= REACTION_FALSE_STARTS

    /** Answered cues only: read it together with [inTime], since a missed cue has no time to average. */
    val averageMs: Long? get() = if (answered.isEmpty()) null else answered.average().roundToLong()
    val bestMs: Long? get() = answered.minOrNull()

    /** Sample standard deviation of the answered cues: lower means more consistent. */
    val spreadMs: Long? get() {
        if (answered.size < 2) return null
        val mean = answered.average()
        return sqrt(answered.sumOf { (it - mean) * (it - mean) } / (answered.size - 1)).roundToLong()
    }

    fun encode(): String = buildJsonObject {
        put("tries_ms", buildJsonArray { triesMs.forEach { add(it?.let(::JsonPrimitive) ?: JsonNull) } })
        put("false_starts", falseStarts)
    }.toString()

    companion object {
        /** Null for attempts saved without a series and for unreadable data. */
        fun decode(text: String?): ReactionSeries? = try {
            text?.let(Json::parseToJsonElement)?.jsonObject?.let { json ->
                ReactionSeries(
                    json.getValue("tries_ms").jsonArray.map { if (it is JsonNull) null else it.jsonPrimitive.long },
                    json.getValue("false_starts").jsonPrimitive.int,
                )
            }
        } catch (_: IllegalArgumentException) {
            null
        } catch (_: NoSuchElementException) {
            null
        }
    }
}
