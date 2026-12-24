package com.obdpi.trainer

import kotlin.math.abs
import kotlin.math.roundToInt
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put

/** How far to turn to each side. Positive is left, as in the contract. */
internal const val STEER_ANGLE = 90
/** The wheel positions of an attempt, in order. */
internal val STEER_TARGETS = listOf(STEER_ANGLE, 0, -STEER_ANGLE, 0)
/** A starting value: how exact the angle of a real car is, and where its centre lies, hasn't been measured. */
internal const val STEER_TOLERANCE = 15
/** Passing through a position doesn't count, the wheel has to stay there this long. */
internal const val STEER_HOLD_MS = 1_000L
internal const val STEER_ATTEMPT_MS = 30_000L
/** Wider than the centre position itself: the wheel of the checked car read -15 degrees when it was left alone. */
internal const val STEER_START_LIMIT = 30

internal fun inSteerBand(target: Int, degrees: Double) = abs(degrees - target) <= STEER_TOLERANCE

/** Whole degrees without the direction, never rounded onto the limit of a band the wheel is outside of. */
internal fun shownDegrees(degrees: Double): Int {
    val size = abs(degrees)
    val near = size.roundToInt()
    return when {
        near == STEER_TOLERANCE && size > near || near == STEER_ANGLE + STEER_TOLERANCE && size > near -> near + 1
        near == STEER_ANGLE - STEER_TOLERANCE && size < near -> near - 1
        else -> near
    }
}

/** [stepsMs] holds the time each finished position took, hold included. [exits] counts holds that were cut short. */
internal data class SteeringScore(val stepsMs: List<Long> = emptyList(), val exits: Int = 0) : PracticeScore {
    val passed get() = stepsMs.size >= STEER_TARGETS.size
    val totalMs get() = stepsMs.sum()

    override fun encode() = buildJsonObject {
        put("steps_ms", JsonArray(stepsMs.map(::JsonPrimitive)))
        put("exits", exits)
    }.toString()
}

/** Follows the wheel through [STEER_TARGETS], each of which has to be held before the next one counts. */
internal class SteeringTracker(private var stepStartedAt: Long) {
    private var heldSince: Long? = null
    var heldMs = 0L
        private set
    var score = SteeringScore()
        private set

    fun add(at: Long, degrees: Double) {
        val target = STEER_TARGETS.getOrNull(score.stepsMs.size) ?: return
        if (!inSteerBand(target, degrees)) {
            if (heldSince != null) score = score.copy(exits = score.exits + 1)
            heldSince = null
            heldMs = 0
            return
        }
        heldMs = at - (heldSince ?: at.also { heldSince = it })
        if (heldMs < STEER_HOLD_MS) return
        score = score.copy(stepsMs = score.stepsMs + (at - stepStartedAt))
        stepStartedAt = at
        heldSince = null
        heldMs = 0
    }
}
