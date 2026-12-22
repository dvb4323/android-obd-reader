package com.obdpi.trainer

import android.content.Context
import android.graphics.Canvas
import android.graphics.Paint
import android.util.AttributeSet
import android.view.View

private const val SLOT_MS = 250L
private const val SECONDS = 10

/** Splits the scored hold into quarter seconds and tells which were spent in the target band. */
internal class BandSlots {
    private val scored = LongArray((ACCEL_SCORED_MS / SLOT_MS).toInt())
    private val inBand = LongArray(scored.size)
    private var scoredMs = 0L
    private var inBandMs = 0L

    val count get() = scored.size

    /** Null until the slot has been reached. */
    operator fun get(slot: Int): Boolean? = if (scored[slot] == 0L) null else inBand[slot] * 2 >= scored[slot]

    /** Takes the running totals of the attempt. Returns whether anything changed. */
    fun update(scoredMs: Long, inBandMs: Long): Boolean {
        if (scoredMs == this.scoredMs) return false
        if (scoredMs < this.scoredMs) {
            scored.fill(0)
            inBand.fill(0)
            this.scoredMs = 0
            this.inBandMs = 0
        }
        if (scoredMs > this.scoredMs) {
            val slot = (this.scoredMs / SLOT_MS).toInt().coerceAtMost(count - 1)
            scored[slot] += scoredMs - this.scoredMs
            inBand[slot] += inBandMs - this.inBandMs
        }
        this.scoredMs = scoredMs
        this.inBandMs = inBandMs
        return true
    }
}

/** The ten scored seconds. Time in the band stands tall, time outside it is a low bar in another colour. */
class BandTimelineView(context: Context, attrs: AttributeSet) : View(context, attrs) {
    private val slots = BandSlots()
    private val paint = Paint(Paint.ANTI_ALIAS_FLAG)
    private val density = resources.displayMetrics.density

    fun update(scoredMs: Long, inBandMs: Long) {
        if (slots.update(scoredMs, inBandMs)) invalidate()
    }

    override fun onDraw(canvas: Canvas) {
        val gap = 6 * density
        val line = 2 * density
        val second = (width - gap * (SECONDS - 1)) / SECONDS
        val perSecond = slots.count / SECONDS
        repeat(SECONDS) { index ->
            val left = index * (second + gap)
            paint.color = context.getColor(R.color.ink)
            canvas.drawRoundRect(left, 0f, left + second, height.toFloat(), 3 * line, 3 * line, paint)
            paint.color = context.getColor(R.color.scene_panel)
            canvas.drawRoundRect(left + line, line, left + second - line, height - line, 2 * line, 2 * line, paint)
            val slotWidth = (second - 4 * line) / perSecond
            repeat(perSecond) { part ->
                val held = slots[index * perSecond + part] ?: return@repeat
                val from = left + 2 * line + part * slotWidth
                paint.color = context.getColor(if (held) R.color.accent else R.color.scene_stop)
                val full = height - 4 * line
                canvas.drawRect(from, 2 * line + if (held) 0f else full * 0.62f, from + slotWidth, 2 * line + full, paint)
            }
        }
    }
}
