package com.obdpi.trainer

import android.content.Context
import android.graphics.Canvas
import android.graphics.Paint
import android.util.AttributeSet

/**
 * A steering wheel of [radius] around ([x], [y]), turned like the one in the car. The mark at its top has to be
 * inside the green arc of [target], which is exactly the band that counts.
 */
internal fun Context.drawSteeringWheel(
    canvas: Canvas, line: Paint, x: Float, y: Float, radius: Float, degrees: Double, target: Int?,
) {
    fun arc(color: Int, width: Float, at: Float, from: Float, sweep: Float) {
        line.color = getColor(color)
        line.strokeWidth = radius * width
        canvas.drawArc(x - at, y - at, x + at, y + at, from, sweep, false, line)
    }
    line.style = Paint.Style.STROKE
    line.strokeCap = Paint.Cap.BUTT
    // The canvas counts clockwise from the right, the car counterclockwise from the top.
    if (target != null) {
        arc(R.color.scene_target, 0.16f, radius * 1.2f, -90f - target - STEER_TOLERANCE, 2f * STEER_TOLERANCE)
    }
    canvas.save()
    canvas.rotate(-degrees.toFloat(), x, y)
    line.color = getColor(R.color.scene_metal)
    line.strokeWidth = radius * 0.2f
    canvas.drawLine(x - radius * 0.9f, y, x + radius * 0.9f, y, line)
    canvas.drawLine(x, y, x, y + radius * 0.9f, line)
    arc(R.color.scene_rubber, 0.2f, radius * 0.9f, 0f, 360f)
    arc(R.color.accent, 0.2f, radius * 0.9f, -97f, 14f)
    line.style = Paint.Style.FILL
    line.color = getColor(R.color.scene_rubber)
    canvas.drawCircle(x, y, radius * 0.3f, line)
    canvas.restore()
}

/** The steering wheel in the place of the pedals, with its angle below. */
class SteeringWheelView(context: Context, attrs: AttributeSet) : PedalView(context, attrs, R.string.wheel) {
    private val line = Paint(Paint.ANTI_ALIAS_FLAG)
    private var degrees = 0.0

    /** Where the wheel should be, null when nothing is asked. */
    var target: Int? = null
        set(value) { if (field != value) { field = value; invalidate() } }

    /** The latest reading. Without one the wheel stays where it last was, and says so. */
    fun show(reading: Double?) {
        alpha = if (reading == null) 0.5f else 1f
        if (reading != null && reading != degrees) {
            degrees = reading
            invalidate()
        }
        state = if (reading == null) context.getString(R.string.pedal_no_data) else context.steerText(reading)
    }

    override fun drawPedal(canvas: Canvas) = context.drawSteeringWheel(canvas, line, 98f, 160f, 70f, degrees, target)
}
