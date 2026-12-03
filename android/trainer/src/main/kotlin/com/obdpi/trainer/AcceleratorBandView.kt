package com.obdpi.trainer

import android.content.Context
import android.graphics.Canvas
import android.graphics.Paint
import android.util.AttributeSet
import android.view.View

/** Shows the pedal position on a 0–100% track with the exercise's target band marked. */
class AcceleratorBandView(context: Context, attrs: AttributeSet) : View(context, attrs) {
    private val paint = Paint(Paint.ANTI_ALIAS_FLAG)
    private val trackColor = context.getColor(R.color.rule)
    private val bandColor = context.getColor(R.color.accent)
    private val pointerColor = context.getColor(R.color.ink)

    var position = 0.0
        set(value) {
            if (field != value) {
                field = value
                invalidate()
            }
        }

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        val radius = height / 3f
        val mid = height / 2f
        val trackWidth = (width - 2 * radius).coerceAtLeast(0f)
        fun x(percent: Float) = radius + trackWidth * percent / 100
        paint.color = trackColor
        canvas.drawRoundRect(x(0f), mid - radius, x(100f), mid + radius, radius, radius, paint)
        paint.color = bandColor
        canvas.drawRect(x(ACCEL_TARGET_MIN.toFloat()), mid - radius, x(ACCEL_TARGET_MAX.toFloat()), mid + radius, paint)
        paint.color = pointerColor
        canvas.drawCircle(x(position.coerceIn(0.0, 100.0).toFloat()), mid, radius, paint)
    }
}
