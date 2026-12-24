package com.obdpi.trainer

import android.app.Activity
import android.content.Context
import android.content.pm.PackageManager
import android.database.sqlite.SQLiteException
import android.util.Log
import android.view.View
import android.view.ViewGroup
import android.widget.TextView
import java.text.NumberFormat
import java.text.SimpleDateFormat
import java.util.Date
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

/** Says which conditions rest on the instructor's word. Null when the car reported them all. */
internal fun Context.confirmedText(items: Collection<String>): String? =
    listOfNotNull(
        R.string.check_gear.takeIf { "gear" in items }, R.string.check_park.takeIf { "parking_brake" in items },
    ).ifEmpty { null }?.let { labels -> getString(R.string.confirmed_by_instructor, labels.joinToString { getString(it) }) }

/** Limits and targets, without trailing zeros. */
internal fun Context.plainSeconds(ms: Long): String = decimals(0, 2).format(ms / 1000.0)

internal fun Context.recordText(exercise: Exercise, record: PracticeRecord): String {
    val passes = getString(R.string.record_passed, record.passed, record.completed)
    val best = record.best ?: return passes
    return passes + getString(R.string.separator) + when (exercise) {
        Exercise.BRAKE_HOLD -> getString(R.string.record_clean_holds, best)
        Exercise.BRAKE_REACTION -> getString(R.string.record_best_average, measuredSeconds(exercise, best))
        Exercise.ACCEL_HOLD -> getString(R.string.record_best_band, best)
        Exercise.STEERING -> getString(R.string.record_best_steering, measuredSeconds(exercise, best))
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
        is SteeringScore -> ScoreText(
            listOf(
                R.string.steering_total to if (score.passed) measuredSeconds(Exercise.STEERING, score.totalMs) else none,
                R.string.steering_slowest to
                    (score.stepsMs.maxOrNull()?.let { measuredSeconds(Exercise.STEERING, it) } ?: none),
                R.string.steering_exits to getString(R.string.times, score.exits),
            ),
            steeringProgress(score), steeringTimes(score),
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
        passed && score is SteeringScore -> {
            val total = measuredSeconds(result.exercise, score.totalMs)
            if (score.exits == 0) getString(R.string.coach_steering_clean, total)
            else getString(R.string.coach_steering_exits, total, score.exits)
        }
        result.outcome != PracticeOutcome.INTERRUPTED && margin != null && result.measuredMs != null ->
            getString(R.string.coach_hold_short, measuredSeconds(result.exercise, result.measuredMs), fixedSeconds(margin))
        else -> result.reason?.let { reasonText(it) }
    }
}

/** The one figure that stands for an attempt in a list. */
internal fun Context.headlineMeasurement(exercise: Exercise, measuredMs: Long?, score: PracticeScore?): String? =
    if (score is AccelScore) getString(R.string.practice_accel_value, score.bandPercent)
    else if (score is SteeringScore && !score.passed) steeringProgress(score)
    else measuredMs?.let { measuredSeconds(exercise, it) }

/** "Đã xong 2/4 bước" */
internal fun Context.steeringProgress(score: SteeringScore): String =
    getString(R.string.steering_steps_done, score.stepsMs.size, STEER_TARGETS.size)

/** The time of every finished position in order. */
private fun Context.steeringTimes(score: SteeringScore): String? =
    if (score.stepsMs.isEmpty()) null else getString(R.string.steering_times, milestones(score).zip(score.stepsMs)
        .joinToString(getString(R.string.separator)) { (stone, ms) -> "${stone.label} ${fixedSeconds(shownMs(Exercise.STEERING, ms))}" })

/** "84° trái", the way the wheel is described on screen. */
internal fun Context.steerText(degrees: Double): String {
    val shown = shownDegrees(degrees)
    return getString(
        if (shown == 0) R.string.steer_value else if (degrees > 0) R.string.steer_value_left else R.string.steer_value_right, shown,
    )
}

/** What to do with a wheel that isn't at [target] yet. */
internal fun steerCue(target: Int, degrees: Double): Int = when {
    target == 0 -> R.string.practice_steer_centre
    target > 0 -> if (degrees > target) R.string.practice_steer_back else R.string.practice_steer_left
    else -> if (degrees < target) R.string.practice_steer_back else R.string.practice_steer_right
}

/** Each exercise shows what it is practised with: the pedals or the steering wheel. */
internal fun showControls(exercise: Exercise, brake: View, accelerator: View, wheel: View) {
    val steering = exercise == Exercise.STEERING
    brake.visibility = if (steering) View.GONE else View.VISIBLE
    accelerator.visibility = if (steering) View.GONE else View.VISIBLE
    wheel.visibility = if (steering) View.VISIBLE else View.GONE
}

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
    Exercise.BRAKE_REACTION, Exercise.STEERING -> getString(R.string.result_seconds, decimals(2, 2).format(value))
    Exercise.ACCEL_HOLD -> getString(R.string.practice_accel_value, value.toInt())
}

/** The latest session of an exercise in a line. */
internal fun Context.sessionText(exercise: Exercise, session: ProgressPoint): String {
    val value = session.value
    return getString(R.string.road_latest, when {
        value == null || (!session.passed && exercise != Exercise.ACCEL_HOLD) -> getString(R.string.road_missed)
        exercise == Exercise.ACCEL_HOLD -> getString(R.string.road_band, value.toInt())
        exercise == Exercise.BRAKE_REACTION || exercise == Exercise.STEERING -> progressValueText(exercise, value)
        value == 0.0 -> getString(R.string.road_clean)
        else -> getString(R.string.road_releases, value.toInt())
    })
}

internal fun Context.dateAndSource(attempt: AttemptSummary): String {
    val source = sourceNames[attempt.source] ?: R.string.source_unknown
    val time = SimpleDateFormat(getString(R.string.date_time), locale)
    return getString(R.string.history_date_source, time.format(Date(attempt.endedAtMs)), getString(source))
}

internal fun TextView.showOutcome(outcome: PracticeOutcome?) {
    setText(when (outcome) {
        PracticeOutcome.PASSED -> R.string.practice_passed
        PracticeOutcome.TIMED_OUT, PracticeOutcome.HIGH_RPM, PracticeOutcome.FALSE_STARTS -> R.string.practice_failed
        PracticeOutcome.ENDED -> R.string.history_ended
        PracticeOutcome.INTERRUPTED -> R.string.history_interrupted
        null -> R.string.history_unknown_outcome
    })
    setTextColor(context.getColor(when (outcome) {
        PracticeOutcome.PASSED -> R.color.accent
        PracticeOutcome.TIMED_OUT, PracticeOutcome.HIGH_RPM, PracticeOutcome.FALSE_STARTS -> R.color.scene_stop
        PracticeOutcome.INTERRUPTED -> R.color.warm
        PracticeOutcome.ENDED, null -> R.color.ink
    }))
}

/** An attempt as one picture: stones for the brake and steering exercises, the ten seconds for the accelerator. */
internal fun Activity.showPicture(exercise: Exercise, measuredMs: Long?, score: PracticeScore?) {
    val stones = when (exercise) {
        Exercise.BRAKE_HOLD -> milestones(measuredMs ?: 0)
        Exercise.BRAKE_REACTION -> milestones(score as? ReactionSeries ?: ReactionSeries())
        Exercise.ACCEL_HOLD -> emptyList()
        Exercise.STEERING -> milestones(score as? SteeringScore ?: SteeringScore())
    }
    findViewById<MilestonesView>(R.id.result_marks).apply {
        this.stones = stones
        contentDescription = when (score) {
            is ReactionSeries -> seriesProgress(score)
            is SteeringScore -> steeringProgress(score)
            else -> null
        }
        visibility = if (stones.isEmpty()) View.GONE else View.VISIBLE
    }
    val pattern = (score as? AccelScore)?.pattern.orEmpty()
    findViewById<BandTimelineView>(R.id.result_timeline).apply {
        this.pattern = pattern
        visibility = if (pattern.isEmpty()) View.GONE else View.VISIBLE
    }
}

internal fun Activity.showOptional(id: Int, value: String?) = findViewById<TextView>(id).run {
    visibility = if (value == null) View.GONE else View.VISIBLE
    text = value
}

/** Opens a screen of tiles in front of a still road. */
internal fun Activity.showPage(layout: Int, title: String) {
    setContentView(layout)
    findViewById<RoadSceneView>(R.id.page_scene).apply {
        showsSun = false
        running = false
    }
    showPageTitle(title)
    findViewById<View>(R.id.page_close).setOnClickListener { finish() }
    clearAutomotiveBack()
}

internal fun Activity.showPageTitle(title: String) {
    setTitle(title)
    findViewById<TextView>(R.id.page_title).text = title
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
