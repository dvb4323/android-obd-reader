package com.obdpi.trainer

import android.content.Context
import android.graphics.Canvas
import android.graphics.DashPathEffect
import android.graphics.Paint
import android.graphics.Path
import android.util.AttributeSet
import android.view.View
import kotlin.math.min

// One kilometre stone, in units of its own height.
private const val STONE_HEIGHT = 52f
private const val STONE_WIDTH = 92f
private const val STONE_GAP = 8f

/** [passed] is null while the step is still to come. */
internal data class Milestone(val label: String, val passed: Boolean?)

/** One kilometre stone per cue: its number while it is still to come, then a tick with the time, or a cross. */
internal fun Context.milestones(series: ReactionSeries) = List(REACTION_TRIES) { index ->
    val time = series.triesMs.getOrNull(index)
    when {
        index >= series.triesMs.size -> Milestone((index + 1).toString(), null)
        time == null -> Milestone("", false)
        else -> Milestone(fixedSeconds(shownMs(Exercise.BRAKE_REACTION, time)), true)
    }
}

/** One stone per second of the brake hold, ticked up to the longest hold. */
internal fun Context.milestones(longestHoldMs: Long) = List((BRAKE_HOLD_MS / 1000).toInt()) { index ->
    val second = index + 1
    Milestone(getString(R.string.result_seconds, second.toString()), if (longestHoldMs >= second * 1000) true else null)
}

/** One stone per wheel position, ticked once it was held. */
internal fun Context.milestones(steering: SteeringScore) = STEER_TARGETS.mapIndexed { index, target ->
    val label = if (target > 0) R.string.steer_step_left else if (target < 0) R.string.steer_step_right else R.string.steer_step_centre
    Milestone(getString(label), if (index < steering.stepsMs.size) true else null)
}

/** A row of kilometre stones that shows how far the learner got. */
class MilestonesView(context: Context, attrs: AttributeSet) : View(context, attrs) {
    private val fill = Paint(Paint.ANTI_ALIAS_FLAG)
    private val line = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeCap = Paint.Cap.ROUND
        strokeJoin = Paint.Join.ROUND
    }
    private val dashes = DashPathEffect(floatArrayOf(6f, 6f), 0f)
    private val text = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        textAlign = Paint.Align.CENTER
        typeface = resources.getFont(R.font.be_vietnam_pro_extrabold)
    }
    private val stone = Path().apply {
        addRoundRect(1.5f, 1.5f, STONE_WIDTH - 1.5f, STONE_HEIGHT - 1.5f, floatArrayOf(20f, 20f, 20f, 20f, 5f, 5f, 5f, 5f), Path.Direction.CW)
    }
    private val tick = Path().apply { moveTo(12f, 33f); lineTo(17f, 39f); lineTo(27f, 27f) }
    private val cross = Path().apply { moveTo(39f, 24f); lineTo(53f, 38f); moveTo(53f, 24f); lineTo(39f, 38f) }

    internal var stones = emptyList<Milestone>()
        set(value) {
            if (field == value) return
            if (field.size != value.size) requestLayout()
            field = value
            invalidate()
        }

    override fun onMeasure(widthSpec: Int, heightSpec: Int) {
        val across = STONE_WIDTH * stones.size + STONE_GAP * (stones.size - 1)
        val scale = min(MeasureSpec.getSize(heightSpec) / STONE_HEIGHT, MeasureSpec.getSize(widthSpec) / across)
        setMeasuredDimension((across * scale).toInt(), (STONE_HEIGHT * scale).toInt())
    }

    override fun onDraw(canvas: Canvas) {
        canvas.scale(height / STONE_HEIGHT, height / STONE_HEIGHT)
        for ((label, passed) in stones) {
            val done = passed != null
            fill.color = context.getColor(R.color.scene_panel)
            canvas.drawPath(stone, fill)
            val mark = context.getColor(if (passed == true) R.color.accent else R.color.scene_stop)
            if (done) {
                canvas.save()
                canvas.clipRect(0f, 0f, STONE_WIDTH, 14f)
                fill.color = mark
                canvas.drawPath(stone, fill)
                canvas.restore()
                line.color = mark
                line.strokeWidth = 4.5f
                canvas.drawPath(if (passed == true) tick else cross, line)
            }
            line.color = context.getColor(R.color.ink)
            line.strokeWidth = 2f
            line.pathEffect = if (done) null else dashes
            canvas.drawPath(stone, line)
            line.pathEffect = null

            val left = if (done) 32f else 0f
            text.color = context.getColor(R.color.ink)
            text.textSize = 21f
            text.textSize = 21f * min(1f, (STONE_WIDTH - left - 12) / text.measureText(label).coerceAtLeast(1f))
            canvas.drawText(label, (left + STONE_WIDTH - if (done) 4 else 0) / 2, if (done) 40f else 34f, text)
            canvas.translate(STONE_WIDTH + STONE_GAP, 0f)
        }
    }
}
