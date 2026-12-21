package com.obdpi.trainer

import android.app.Activity
import android.content.Context
import android.content.pm.PackageManager
import android.view.View
import java.text.NumberFormat
import java.util.Locale

private fun decimals(min: Int, max: Int) = NumberFormat.getNumberInstance(Locale.forLanguageTag("vi-VN")).apply {
    minimumFractionDigits = min
    maximumFractionDigits = max
}

private val fixed = decimals(2, 2)
private val short = decimals(0, 2)

/** Measured time, always two decimals. */
internal fun Context.measuredSeconds(exercise: Exercise, ms: Long): String =
    getString(R.string.result_seconds, fixedSeconds(shownMs(exercise, ms)))

internal fun fixedSeconds(ms: Long): String = fixed.format(ms / 1000.0)

/** Limits and targets, without trailing zeros. */
internal fun plainSeconds(ms: Long): String = short.format(ms / 1000.0)

internal fun Context.recordText(record: PracticeRecord): String {
    val passes = getString(R.string.record_passed, record.passed, record.completed)
    val best = record.bestAverageMs ?: return passes
    return getString(R.string.record_best_average, passes, measuredSeconds(Exercise.BRAKE_REACTION, best))
}

/** "Đã xong 2/5 lần · Đạp sớm 1 lần" while practising. */
internal fun Context.seriesProgress(series: ReactionSeries): String =
    withFalseStarts(getString(R.string.series_done, series.triesMs.size, REACTION_TRIES), series)

/** "Đạp kịp 4/5 lần · Đạp sớm 1 lần" afterwards. */
internal fun Context.seriesSummary(series: ReactionSeries): String? = withFalseStarts(
    if (series.triesMs.isEmpty()) null else getString(R.string.series_in_time, series.inTime, series.triesMs.size), series,
).ifEmpty { null }

private fun Context.withFalseStarts(text: String?, series: ReactionSeries): String = listOfNotNull(
    text, if (series.falseStarts == 0) null else getString(R.string.series_early, series.falseStarts),
).joinToString(" · ")

/** Every cue in order, so a slow start or a late lapse is visible behind the average. */
internal fun Context.seriesTimes(series: ReactionSeries): String? =
    if (series.triesMs.isEmpty()) null else getString(R.string.series_times, series.triesMs.joinToString(" · ") {
        if (it == null) getString(R.string.series_missed) else fixedSeconds(shownMs(Exercise.BRAKE_REACTION, it))
    })

internal fun Context.spreadText(series: ReactionSeries): String? =
    series.spreadMs?.let { getString(R.string.series_spread_value, fixedSeconds(it)) }

/** Android Automotive floats its Back control over the start edge without reporting an inset. */
internal fun Activity.clearAutomotiveBack() {
    if (!packageManager.hasSystemFeature(PackageManager.FEATURE_AUTOMOTIVE)) return
    val page = findViewById<View>(R.id.page_content) ?: return
    val clearance = resources.getDimensionPixelSize(R.dimen.automotive_back_clearance)
    page.setPaddingRelative(maxOf(page.paddingStart, clearance), page.paddingTop, page.paddingEnd, page.paddingBottom)
}
