package com.obdpi.trainer

import android.content.Context
import android.graphics.Canvas
import android.graphics.Paint
import android.util.AttributeSet
import android.view.View
import kotlin.math.ceil
import kotlin.math.floor
import kotlin.math.min
import kotlin.math.roundToInt

private const val PANEL_WIDTH = 196f
private const val PANEL_HEIGHT = 404f

/** A pedal that moves with the learner's foot, with its name and state below. Drawn on a 196 x 404 panel. */
abstract class PedalView(context: Context, attrs: AttributeSet, name: Int) : View(context, attrs) {
    private val name = context.getString(name)
    protected val fill = Paint(Paint.ANTI_ALIAS_FLAG)
    private val text = Paint(Paint.ANTI_ALIAS_FLAG).apply { textAlign = Paint.Align.CENTER }
    private val bold = resources.getFont(R.font.be_vietnam_pro_extrabold)
    private val regular = resources.getFont(R.font.be_vietnam_pro_semibold)

    var state = ""
        set(value) {
            if (field == value) return
            field = value
            contentDescription = context.getString(R.string.label_value, name, value)
            invalidate()
        }

    override fun onMeasure(widthSpec: Int, heightSpec: Int) {
        val most = PANEL_HEIGHT * resources.displayMetrics.density
        val scale = min(
            min(most, MeasureSpec.getSize(heightSpec).toFloat()) / PANEL_HEIGHT, MeasureSpec.getSize(widthSpec) / PANEL_WIDTH,
        )
        setMeasuredDimension((PANEL_WIDTH * scale).toInt(), (PANEL_HEIGHT * scale).toInt())
    }

    override fun onDraw(canvas: Canvas) {
        canvas.scale(width / PANEL_WIDTH, height / PANEL_HEIGHT)
        box(canvas, R.color.scene_panel, 0f, 0f, PANEL_WIDTH, PANEL_HEIGHT, 28f)
        drawPedal(canvas)
        label(canvas, name, 338f, 34f, bold, R.color.ink)
        label(canvas, state, 376f, 27f, regular, R.color.muted)
    }

    protected abstract fun drawPedal(canvas: Canvas)

    protected fun box(canvas: Canvas, color: Int, left: Float, top: Float, right: Float, bottom: Float, radius: Float, alpha: Float = 1f) {
        fill.color = context.getColor(color)
        fill.alpha = (alpha * 255).toInt()
        canvas.drawRoundRect(left, top, right, bottom, radius, radius, fill)
    }

    protected fun ribs(canvas: Canvas, left: Float, right: Float, top: Float, count: Int) {
        fill.color = 0x47FFFFFF
        repeat(count) { canvas.drawRoundRect(left, top + it * 21, right, top + it * 21 + 7, 3.5f, 3.5f, fill) }
    }

    private fun label(canvas: Canvas, value: String, y: Float, size: Float, font: android.graphics.Typeface, color: Int) {
        text.typeface = font
        text.color = context.getColor(color)
        text.textSize = size
        text.textSize = size * min(1f, (PANEL_WIDTH - 16) / text.measureText(value).coerceAtLeast(1f))
        canvas.drawText(value, PANEL_WIDTH / 2, y, text)
    }
}

/** The car only reports the brake as pressed or not, so this pedal has two positions. */
class BrakePedalView(context: Context, attrs: AttributeSet) : PedalView(context, attrs, R.string.pedal_brake) {
    var isDown = false
        set(value) { if (field != value) { field = value; invalidate() } }

    /** The latest reading. Without one the pedal stays where it last was, and says so. */
    fun show(braking: Boolean?) {
        alpha = if (braking == null) 0.5f else 1f
        if (braking != null) isDown = braking
        state = context.getString(
            when (braking) {
                null -> R.string.pedal_no_data
                true -> R.string.pedal_pressed
                false -> R.string.pedal_released
            },
        )
    }

    override fun drawPedal(canvas: Canvas) {
        box(canvas, R.color.scene_metal, 84f, 0f, 112f, 170f, 0f)
        canvas.save()
        if (isDown) {
            canvas.translate(0f, 42f)
            canvas.scale(1f, 0.8f)
        }
        box(canvas, if (isDown) R.color.scene_stop else R.color.scene_rubber, 24f, 128f, 172f, 232f, 20f)
        ribs(canvas, 44f, 152f, 146f, 4)
        canvas.restore()
    }
}

class AcceleratorPedalView(context: Context, attrs: AttributeSet) : PedalView(context, attrs, R.string.pedal_accel) {
    var position = 0.0
        set(value) { if (field != value) { field = value; invalidate() } }

    /** Marks the 15–25% band and ends the gauge at 40%, so the band is large enough to aim for. */
    var showsBand = false
        set(value) { if (field != value) { field = value; invalidate() } }

    /** The latest reading. Without one the pedal stays where it last was, and says so. */
    fun show(percent: Double?) {
        alpha = if (percent == null) 0.5f else 1f
        if (percent != null) position = percent
        state = if (percent == null) context.getString(R.string.pedal_no_data)
        else context.getString(R.string.practice_accel_value, shownPercent(percent))
    }

    /** Whole percents that never round a pedal outside the band onto its limit. */
    private fun shownPercent(accel: Double): Int = when {
        accel < ACCEL_TARGET_MIN -> floor(accel).toInt()
        accel > ACCEL_TARGET_MAX -> ceil(accel).toInt()
        else -> accel.roundToInt()
    }

    override fun drawPedal(canvas: Canvas) {
        val gaugeMax = if (showsBand) 40.0 else 100.0
        val pressed = (position / gaugeMax).coerceIn(0.0, 1.0).toFloat()
        box(canvas, R.color.scene_metal, 70f, 0f, 92f, 110f, 0f)
        canvas.save()
        canvas.translate(0f, pressed * 62)
        canvas.scale(1f, 1 - pressed * 0.24f)
        box(canvas, R.color.scene_rubber, 40f, 58f, 122f, 252f, 22f)
        if (pressed > 0) box(canvas, R.color.accent, 40f, 58f, 122f, 252f, 22f, 0.35f + pressed * 0.65f)
        ribs(canvas, 56f, 106f, 78f, 8)
        canvas.restore()

        box(canvas, R.color.scene_gauge_line, 144f, 38f, 166f, 254f, 11f)
        box(canvas, R.color.scene_gauge, 146f, 40f, 164f, 252f, 9f)
        fun level(percent: Double) = 252 - (212 * percent / gaugeMax).toFloat()
        if (pressed > 0) box(canvas, R.color.accent, 146f, level(pressed * gaugeMax), 164f, 252f, 9f)
        if (showsBand) for (limit in listOf(ACCEL_TARGET_MIN, ACCEL_TARGET_MAX)) {
            val at = level(limit.toDouble())
            box(canvas, R.color.ink, 138f, at - 2.5f, 172f, at + 2.5f, 2.5f)
        }
    }
}
