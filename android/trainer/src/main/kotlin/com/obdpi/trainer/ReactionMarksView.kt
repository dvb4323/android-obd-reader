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

/** One kilometre stone per cue: its number while it is still to come, then a tick with the time, or a cross. */
class ReactionMarksView(context: Context, attrs: AttributeSet) : View(context, attrs) {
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

    internal var series = ReactionSeries()
        set(value) {
            if (field == value && contentDescription != null) return
            field = value
            contentDescription = context.seriesProgress(value)
            invalidate()
        }

    override fun onMeasure(widthSpec: Int, heightSpec: Int) {
        val across = STONE_WIDTH * REACTION_TRIES + STONE_GAP * (REACTION_TRIES - 1)
        val scale = min(MeasureSpec.getSize(heightSpec) / STONE_HEIGHT, MeasureSpec.getSize(widthSpec) / across)
        setMeasuredDimension((across * scale).toInt(), (STONE_HEIGHT * scale).toInt())
    }

    override fun onDraw(canvas: Canvas) {
        canvas.scale(height / STONE_HEIGHT, height / STONE_HEIGHT)
        repeat(REACTION_TRIES) { index ->
            val done = index < series.triesMs.size
            val time = series.triesMs.getOrNull(index)
            fill.color = context.getColor(R.color.scene_panel)
            canvas.drawPath(stone, fill)
            val mark = context.getColor(if (time != null) R.color.accent else R.color.scene_stop)
            if (done) {
                canvas.save()
                canvas.clipRect(0f, 0f, STONE_WIDTH, 14f)
                fill.color = mark
                canvas.drawPath(stone, fill)
                canvas.restore()
                line.color = mark
                line.strokeWidth = 4.5f
                canvas.drawPath(if (time != null) tick else cross, line)
            }
            line.color = context.getColor(R.color.ink)
            line.strokeWidth = 2f
            line.pathEffect = if (done) null else dashes
            canvas.drawPath(stone, line)
            line.pathEffect = null

            val label = when {
                !done -> (index + 1).toString()
                time == null -> ""
                else -> context.fixedSeconds(shownMs(Exercise.BRAKE_REACTION, time))
            }
            val left = if (done) 32f else 0f
            text.color = context.getColor(R.color.ink)
            text.textSize = 21f
            text.textSize = 21f * min(1f, (STONE_WIDTH - left - 6) / text.measureText(label))
            canvas.drawText(label, (left + STONE_WIDTH - if (done) 4 else 0) / 2, if (done) 40f else 34f, text)
            canvas.translate(STONE_WIDTH + STONE_GAP, 0f)
        }
    }
}
