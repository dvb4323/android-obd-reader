package com.obdpi.trainer

import android.content.Context
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.Path
import android.util.AttributeSet
import android.view.View
import kotlin.math.min

// One stone with its number and the road below it.
private const val HEIGHT = 84f
private const val PLACE = 48f
private const val STONE_HALF = 18f
private const val STONE_FOOT = 48f
private const val PLACES = 8

/** The latest sessions as numbered kilometre stones along a road, with a tick for a pass and a cross for a miss. */
class JourneyView(context: Context, attrs: AttributeSet) : View(context, attrs) {
    private val fill = Paint(Paint.ANTI_ALIAS_FLAG)
    private val line = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeCap = Paint.Cap.ROUND
        strokeJoin = Paint.Join.ROUND
    }
    private val text = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        textAlign = Paint.Align.CENTER
        textSize = 14f
        color = context.getColor(R.color.ink)
        typeface = resources.getFont(R.font.be_vietnam_pro_semibold)
    }
    private val stone = Path().apply {
        val top = STONE_HALF - 1
        addRoundRect(-STONE_HALF, 2f, STONE_HALF, STONE_FOOT, floatArrayOf(top, top, top, top, 2f, 2f, 2f, 2f), Path.Direction.CW)
    }
    private val tick = Path().apply { moveTo(-7f, 34f); lineTo(-2f, 40f); lineTo(8f, 28f) }
    private val cross = Path().apply { moveTo(-6f, 28f); lineTo(6f, 40f); moveTo(6f, 28f); lineTo(-6f, 40f) }

    internal var sessions = emptyList<ProgressPoint>()
        set(value) { field = value.takeLast(PLACES); invalidate() }

    override fun onDraw(canvas: Canvas) {
        val scale = min(height / HEIGHT, width / (PLACE * PLACES))
        canvas.translate(0f, (height - HEIGHT * scale) / 2)
        canvas.scale(scale, scale)
        val across = width / scale
        fill.color = context.getColor(R.color.scene_road)
        canvas.drawRoundRect(0f, 72f, across, 82f, 3f, 3f, fill)
        fill.color = context.getColor(R.color.scene_marking)
        val place = across / PLACES
        repeat(PLACES) { canvas.drawRect(place * (it + 0.3f), 76f, place * (it + 0.7f), 78f, fill) }
        canvas.translate(place / 2, 0f)
        for (session in sessions) {
            val mark = context.getColor(if (session.passed) R.color.accent else R.color.scene_stop)
            fill.color = context.getColor(R.color.scene_panel)
            canvas.drawPath(stone, fill)
            canvas.save()
            canvas.clipRect(-STONE_HALF, 0f, STONE_HALF, 21f)
            fill.color = mark
            canvas.drawPath(stone, fill)
            canvas.restore()
            line.color = mark
            line.strokeWidth = 4.5f
            canvas.drawPath(if (session.passed) tick else cross, line)
            line.color = context.getColor(R.color.ink)
            line.strokeWidth = 2f
            canvas.drawPath(stone, line)
            canvas.drawText(session.number.toString(), 0f, 65f, text)
            canvas.translate(place, 0f)
        }
    }
}
