package com.obdpi.trainer

import android.content.Context
import android.graphics.Canvas
import android.graphics.Paint
import android.util.AttributeSet
import android.view.View

private const val SLOT_MS = 250L
private const val SECONDS = 10

/** Splits the scored hold into quarter seconds, so the learner can see when it drifted out of the target band. */
internal class BandSlots {
    private val scored = LongArray((ACCEL_SCORED_MS / SLOT_MS).toInt())
    private val inBand = LongArray(scored.size)
    private var scoredMs = 0L
    private var inBandMs = 0L

    /** One character for every slot reached so far: 1 when at least half of it was in the band, otherwise 0. */
    val pattern get() = scored.indices.takeWhile { scored[it] > 0 }
        .joinToString("") { if (inBand[it] * 2 >= scored[it]) "1" else "0" }

    /** Takes the running totals of the attempt. */
    fun update(scoredMs: Long, inBandMs: Long) {
        val slot = (this.scoredMs / SLOT_MS).toInt().coerceAtMost(scored.size - 1)
        scored[slot] += scoredMs - this.scoredMs
        inBand[slot] += inBandMs - this.inBandMs
        this.scoredMs = scoredMs
        this.inBandMs = inBandMs
    }
}

/** The ten scored seconds. Time in the band stands tall, time outside it is a low bar in another colour. */
class BandTimelineView(context: Context, attrs: AttributeSet) : View(context, attrs) {
    private val paint = Paint(Paint.ANTI_ALIAS_FLAG)
    private val density = resources.displayMetrics.density

    private val maxWidth = context.obtainStyledAttributes(attrs, intArrayOf(android.R.attr.maxWidth)).run {
        getDimensionPixelSize(0, Int.MAX_VALUE).also { recycle() }
    }

    /** As wide as it may be, up to `android:maxWidth`, so it fits a narrow screen too. */
    override fun onMeasure(widthSpec: Int, heightSpec: Int) = setMeasuredDimension(
        minOf(getDefaultSize(suggestedMinimumWidth, widthSpec), maxWidth), getDefaultSize(suggestedMinimumHeight, heightSpec),
    )

    /** A [BandSlots.pattern]. */
    var pattern = ""
        set(value) { if (field != value) { field = value; invalidate() } }

    override fun onDraw(canvas: Canvas) {
        val gap = 6 * density
        val line = 2 * density
        val second = (width - gap * (SECONDS - 1)) / SECONDS
        val perSecond = (1000 / SLOT_MS).toInt()
        repeat(SECONDS) { index ->
            val left = index * (second + gap)
            paint.color = context.getColor(R.color.ink)
            canvas.drawRoundRect(left, 0f, left + second, height.toFloat(), 3 * line, 3 * line, paint)
            paint.color = context.getColor(R.color.scene_panel)
            canvas.drawRoundRect(left + line, line, left + second - line, height - line, 2 * line, 2 * line, paint)
            val slotWidth = (second - 4 * line) / perSecond
            repeat(perSecond) { part ->
                val held = (pattern.getOrNull(index * perSecond + part) ?: return@repeat) == '1'
                val from = left + 2 * line + part * slotWidth
                paint.color = context.getColor(if (held) R.color.accent else R.color.scene_stop)
                val full = height - 4 * line
                canvas.drawRect(from, 2 * line + if (held) 0f else full * 0.62f, from + slotWidth, 2 * line + full, paint)
            }
        }
    }
}
