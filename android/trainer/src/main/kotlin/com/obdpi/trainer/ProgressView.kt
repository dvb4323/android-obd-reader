package com.obdpi.trainer

import android.content.Context
import android.graphics.Canvas
import android.graphics.DashPathEffect
import android.graphics.Paint
import android.util.AttributeSet
import android.util.TypedValue
import android.view.MotionEvent
import android.view.View
import kotlin.math.abs

/**
 * One learner's sessions in the order they were done. A pass is a filled dot and a miss is a ring, so the
 * difference doesn't rest on colour. Touching the chart picks the nearest session.
 */
class ProgressView(context: Context, attrs: AttributeSet) : View(context, attrs) {
    private val unit = resources.displayMetrics.density
    private val passedColor = context.getColor(R.color.accent)
    private val missedColor = context.getColor(R.color.scene_stop)
    private val surface = context.getColor(R.color.scene_panel)
    private val fill = Paint(Paint.ANTI_ALIAS_FLAG)
    private val ring = stroke(R.color.scene_stop, 2.5f)
    private val grid = stroke(R.color.rule, 1f)
    private val trend = stroke(R.color.muted, 2f)
    private val picked = stroke(R.color.ink, 2f)
    private val goalLine = stroke(R.color.ink, 1.5f).apply {
        pathEffect = DashPathEffect(floatArrayOf(6 * unit, 5 * unit), 0f)
    }
    private val labels = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = context.getColor(R.color.muted)
        typeface = resources.getFont(R.font.be_vietnam_pro_semibold)
        textSize = TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_SP, 15f, resources.displayMetrics)
    }

    private var progress: Progress? = null
    private var axisLabel: (Double) -> String = { "" }
    private var onPick: (ProgressPoint) -> Unit = {}
    private var selected: ProgressPoint? = null

    /** Shows [progress] with its latest measured session picked. */
    internal fun show(progress: Progress, axisLabel: (Double) -> String, onPick: (ProgressPoint) -> Unit) {
        this.progress = progress
        this.axisLabel = axisLabel
        this.onPick = onPick
        pick(progress.points.last { it.value != null })
    }

    private fun pick(point: ProgressPoint) {
        selected = point
        onPick(point)
        invalidate()
    }

    // The plot leaves room for the axis labels on the left and the session numbers below.
    private fun left(chart: Progress) = ticks(chart).maxOf { labels.measureText(axisLabel(it)) } + 16 * unit
    private fun right() = width - 10 * unit
    private fun top() = 10 * unit
    private fun bottom() = height - labels.textSize * 1.3f - 10 * unit

    private fun ticks(chart: Progress): List<Double> =
        generateSequence(0.0) { it + chart.step }.takeWhile { it <= chart.top + chart.step / 2 }.toList() +
            listOfNotNull(chart.goal)

    private fun x(chart: Progress, index: Int): Float {
        val start = left(chart)
        return start + (right() - start) * index / (chart.points.size - 1)
    }

    private fun y(chart: Progress, value: Double) = bottom() - (bottom() - top()) * (value / chart.top).toFloat()

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        val chart = progress ?: return
        val start = left(chart) - 8 * unit
        labels.textAlign = Paint.Align.RIGHT
        for (tick in ticks(chart)) {
            val at = y(chart, tick)
            canvas.drawLine(start, at, width.toFloat(), at, if (tick == chart.goal) goalLine else grid)
            canvas.drawText(axisLabel(tick), start - 6 * unit, at + labels.textSize * 0.35f, labels)
        }
        val numbers = height - labels.descent()
        canvas.drawText(context.getString(R.string.progress_session, chart.points.last().number), width.toFloat(), numbers, labels)
        labels.textAlign = Paint.Align.LEFT
        canvas.drawText(context.getString(R.string.progress_session, chart.points.first().number), start, numbers, labels)

        val chosen = chart.points.indexOf(selected)
        if (chosen >= 0) canvas.drawLine(x(chart, chosen), top(), x(chart, chosen), bottom(), grid)
        for (index in 1 until chart.points.size) {
            val from = chart.points[index - 1].value ?: continue
            val to = chart.points[index].value ?: continue
            canvas.drawLine(x(chart, index - 1), y(chart, from), x(chart, index), y(chart, to), trend)
        }
        chart.points.forEachIndexed { index, point ->
            val value = point.value ?: return@forEachIndexed
            val atX = x(chart, index)
            val atY = y(chart, value)
            fill.color = surface
            canvas.drawCircle(atX, atY, 8 * unit, fill)
            if (point.passed) {
                fill.color = passedColor
                canvas.drawCircle(atX, atY, 5.5f * unit, fill)
            } else {
                ring.color = missedColor
                canvas.drawCircle(atX, atY, 4.5f * unit, ring)
            }
            if (index == chosen) canvas.drawCircle(atX, atY, 9 * unit, picked)
        }
    }

    override fun onTouchEvent(event: MotionEvent): Boolean {
        val chart = progress ?: return super.onTouchEvent(event)
        when (event.actionMasked) {
            MotionEvent.ACTION_DOWN, MotionEvent.ACTION_MOVE -> {
                val nearest = chart.points.indices.filter { chart.points[it].value != null }
                    .minByOrNull { abs(x(chart, it) - event.x) } ?: return true
                if (chart.points[nearest] != selected) pick(chart.points[nearest])
            }
            MotionEvent.ACTION_UP -> performClick()
        }
        return true
    }

    private fun stroke(colorId: Int, width: Float) = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        color = context.getColor(colorId)
        strokeWidth = width * unit
    }
}
