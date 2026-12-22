package com.obdpi.trainer

import android.content.Context
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.Path
import android.util.AttributeSet
import android.util.TypedValue
import android.view.View

/** Shows the pedal position on a 0–100% track with the exercise's target band marked, and labelled when tall enough. */
class AcceleratorBandView(context: Context, attrs: AttributeSet) : View(context, attrs) {
    private val paint = Paint(Paint.ANTI_ALIAS_FLAG)
    private val labels = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = context.getColor(R.color.ink)
        textAlign = Paint.Align.CENTER
        textSize = TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_SP, 20f, resources.displayMetrics)
    }
    private val marker = Path()
    private val trackColor = context.getColor(R.color.rule)
    private val bandColor = context.getColor(R.color.accent)
    private val pointerColor = context.getColor(R.color.ink)
    private val edgeColor = context.getColor(R.color.ground)

    var position = 0.0
        set(value) {
            if (field != value) {
                field = value
                invalidate()
            }
        }

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        if (height >= labels.textSize * 2.4f) drawLabelled(canvas) else drawCompact(canvas)
    }

    private fun drawCompact(canvas: Canvas) {
        val pointer = height / 2f
        val track = height / 3f
        fun x(percent: Float) = pointer + (width - 2 * pointer).coerceAtLeast(0f) * percent / 100
        drawTrack(canvas, height / 2f, track, ::x)
        paint.color = edgeColor
        canvas.drawCircle(x(clamped()), height / 2f, pointer, paint)
        paint.color = pointerColor
        canvas.drawCircle(x(clamped()), height / 2f, pointer * 0.75f, paint)
    }

    private fun drawLabelled(canvas: Canvas) {
        val labelSpace = labels.textSize * 1.4f
        val arrow = (height - labelSpace) * 0.36f
        val track = (height - labelSpace - arrow) / 2f
        val mid = arrow + track
        fun x(percent: Float) = arrow + (width - 2 * arrow).coerceAtLeast(0f) * percent / 100
        drawTrack(canvas, mid, track, ::x)
        for (limit in listOf(ACCEL_TARGET_MIN, ACCEL_TARGET_MAX)) {
            canvas.drawText(context.getString(R.string.practice_accel_value, limit), x(limit.toFloat()), height - labels.descent(), labels)
        }

        // The arrow sits above the track and its line crosses it, so the band stays readable underneath.
        val at = x(clamped())
        val half = arrow * 0.7f
        paint.color = edgeColor
        canvas.drawRect(at - half * 0.4f, arrow, at + half * 0.4f, mid + track, paint)
        paint.color = pointerColor
        canvas.drawRect(at - half * 0.2f, arrow * 0.8f, at + half * 0.2f, mid + track, paint)
        marker.rewind()
        marker.moveTo(at - half, 0f)
        marker.lineTo(at + half, 0f)
        marker.lineTo(at, arrow)
        marker.close()
        canvas.drawPath(marker, paint)
    }

    private fun drawTrack(canvas: Canvas, mid: Float, half: Float, x: (Float) -> Float) {
        paint.color = trackColor
        canvas.drawRoundRect(x(0f), mid - half, x(100f), mid + half, half / 2, half / 2, paint)
        paint.color = bandColor
        canvas.drawRect(x(ACCEL_TARGET_MIN.toFloat()), mid - half, x(ACCEL_TARGET_MAX.toFloat()), mid + half, paint)
    }

    private fun clamped() = position.coerceIn(0.0, 100.0).toFloat()
}
