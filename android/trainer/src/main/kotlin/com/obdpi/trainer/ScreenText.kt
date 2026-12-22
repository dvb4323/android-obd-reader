package com.obdpi.trainer

import android.app.Activity
import android.content.Context
import android.content.pm.PackageManager
import android.database.sqlite.SQLiteException
import android.util.Log
import android.view.View
import android.view.ViewGroup
import java.text.NumberFormat
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

/** Numbers as the language on screen writes them, with between [min] and [max] decimals. */
internal fun Context.decimals(min: Int, max: Int): NumberFormat = NumberFormat.getNumberInstance(locale).apply {
    minimumFractionDigits = min
    maximumFractionDigits = max
}

/** Measured time, always two decimals. */
internal fun Context.measuredSeconds(exercise: Exercise, ms: Long): String =
    getString(R.string.result_seconds, fixedSeconds(shownMs(exercise, ms)))

internal fun Context.fixedSeconds(ms: Long): String = decimals(2, 2).format(ms / 1000.0)

/** Limits and targets, without trailing zeros. */
internal fun Context.plainSeconds(ms: Long): String = decimals(0, 2).format(ms / 1000.0)

internal fun Context.recordText(exercise: Exercise, record: PracticeRecord): String {
    val passes = getString(R.string.record_passed, record.passed, record.completed)
    val best = record.best ?: return passes
    return passes + getString(R.string.separator) + when (exercise) {
        Exercise.BRAKE_HOLD -> getString(R.string.record_clean_holds, best)
        Exercise.BRAKE_REACTION -> getString(R.string.record_best_average, measuredSeconds(exercise, best))
        Exercise.ACCEL_HOLD -> getString(R.string.record_best_band, best)
    }
}

/**
 * A score as the learner reads it: up to three labelled figures, then a line or two of context.
 * A null column keeps what the screen already shows there.
 */
internal class ScoreText(val columns: List<Pair<Int, String>?>, val summary: String?, val detail: String?)

internal fun Context.scoreText(score: PracticeScore): ScoreText {
    val none = getString(R.string.score_none)
    val tenth = decimals(1, 1)
    return when (score) {
        is BrakeHoldScore -> ScoreText(
            listOf(null, null, R.string.hold_releases to getString(R.string.times, score.releases)), null, null,
        )
        is ReactionSeries -> ScoreText(
            listOf(
                R.string.series_average to (score.averageMs?.let { measuredSeconds(Exercise.BRAKE_REACTION, it) } ?: none),
                R.string.series_best to (score.bestMs?.let { measuredSeconds(Exercise.BRAKE_REACTION, it) } ?: none),
                R.string.series_spread to
                    (score.spreadMs?.let { getString(R.string.series_spread_value, fixedSeconds(it)) } ?: none),
            ),
            seriesSummary(score), seriesTimes(score),
        )
        is AccelScore -> ScoreText(
            listOf(
                R.string.accel_in_band to getString(R.string.practice_accel_value, score.bandPercent),
                R.string.accel_error to getString(R.string.percent, tenth.format(score.errorPercent)),
                R.string.accel_spread to getString(R.string.accel_spread_value, tenth.format(score.spreadPercent)),
            ),
            getString(R.string.accel_average, tenth.format(score.meanPercent)) + getString(R.string.separator) +
                if (score.exits == 0) getString(R.string.accel_no_exits) else getString(R.string.accel_exits, score.exits),
            getString(R.string.accel_reached, measuredSeconds(Exercise.BRAKE_REACTION, score.reachMs)),
        )
    }
}

/** What the attempt means for the next one, in a line. Null when the outcome says it all. */
internal fun Context.coaching(result: PracticeResult): String? {
    val score = result.score
    val passed = result.outcome == PracticeOutcome.PASSED
    val judged = passed || result.outcome == PracticeOutcome.TIMED_OUT
    val margin = marginMs(result.exercise, result.outcome, result.measuredMs)
    return when {
        judged && score is AccelScore && score.scoredMs >= ACCEL_SCORED_MS ->
            getString(R.string.coach_accel, score.bandPercent, getString(accelAdvice(score)))
        // For reactions the measurement is the average of the cues answered in time.
        passed && score is ReactionSeries && result.measuredMs != null -> getString(
            R.string.coach_reaction, measuredSeconds(result.exercise, result.measuredMs),
            travelMetres(shownMs(result.exercise, result.measuredMs)),
        )
        passed && score is BrakeHoldScore ->
            if (score.releases == 0) getString(R.string.coach_hold_clean) else getString(R.string.coach_hold_released, score.releases)
        result.outcome != PracticeOutcome.INTERRUPTED && margin != null && result.measuredMs != null ->
            getString(R.string.coach_hold_short, measuredSeconds(result.exercise, result.measuredMs), fixedSeconds(margin))
        else -> result.reason?.let { reasonText(it) }
    }
}

/** The one figure that stands for an attempt in a list. */
internal fun Context.headlineMeasurement(exercise: Exercise, measuredMs: Long?, score: PracticeScore?): String? =
    if (score is AccelScore) getString(R.string.accel_band_share, score.bandPercent)
    else measuredMs?.let { measuredSeconds(exercise, it) }

/** "Đã xong 2/5 lần · Đạp sớm 1 lần" while practising. */
internal fun Context.seriesProgress(series: ReactionSeries): String =
    withFalseStarts(getString(R.string.series_done, series.triesMs.size, REACTION_TRIES), series)

/** "Đạp kịp 4/5 lần · Đạp sớm 1 lần" afterwards. */
private fun Context.seriesSummary(series: ReactionSeries): String? = withFalseStarts(
    if (series.triesMs.isEmpty()) null else getString(R.string.series_in_time, series.inTime, series.triesMs.size), series,
).ifEmpty { null }

private fun Context.withFalseStarts(text: String?, series: ReactionSeries): String = listOfNotNull(
    text, if (series.falseStarts == 0) null else getString(R.string.series_early, series.falseStarts),
).joinToString(getString(R.string.separator))

/** Every cue in order, so a slow start or a late lapse is visible behind the average. */
private fun Context.seriesTimes(series: ReactionSeries): String? =
    if (series.triesMs.isEmpty()) null else getString(R.string.series_times, series.triesMs.joinToString(getString(R.string.separator)) {
        if (it == null) getString(R.string.series_missed) else fixedSeconds(shownMs(Exercise.BRAKE_REACTION, it))
    })

/** A progress value as the learner reads it elsewhere: "0,54 giây", "84%" or "2 lần". */
internal fun Context.progressValueText(exercise: Exercise, value: Double): String = when (exercise) {
    Exercise.BRAKE_HOLD -> getString(R.string.times, value.toInt())
    Exercise.BRAKE_REACTION -> getString(R.string.result_seconds, decimals(2, 2).format(value))
    Exercise.ACCEL_HOLD -> getString(R.string.practice_accel_value, value.toInt())
}

internal fun Context.axisNumber(value: Double): String = decimals(0, 2).format(value)

/** The name of whoever is practising. */
internal suspend fun Context.currentLearnerName(): String {
    val name = currentLearnerId?.let { id ->
        withContext(Dispatchers.IO) {
            try {
                AttemptStore(applicationContext).use { it.learnerName(id) }
            } catch (error: SQLiteException) {
                Log.w("TrainerLearners", "Could not read the learner's name", error)
                null
            }
        }
    }
    return name ?: getString(R.string.learner_guest)
}

/** Android Automotive floats its Back control over the start edge without reporting an inset. */
internal fun Activity.clearAutomotiveBack() {
    if (!packageManager.hasSystemFeature(PackageManager.FEATURE_AUTOMOTIVE)) return
    val page = findViewById<View>(R.id.page_content) ?: return
    val clearance = resources.getDimensionPixelSize(R.dimen.automotive_back_clearance)
    page.setPaddingRelative(maxOf(page.paddingStart, clearance), page.paddingTop, page.paddingEnd, page.paddingBottom)
}

/** The same for the brake pedal, which otherwise stands right at that edge. */
internal fun Activity.clearAutomotiveBack(pedal: BrakePedalView) {
    if (!packageManager.hasSystemFeature(PackageManager.FEATURE_AUTOMOTIVE)) return
    (pedal.layoutParams as ViewGroup.MarginLayoutParams).marginStart =
        resources.getDimensionPixelSize(R.dimen.automotive_back_width)
}
