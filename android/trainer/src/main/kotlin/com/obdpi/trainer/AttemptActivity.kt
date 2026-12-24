package com.obdpi.trainer

import android.os.Bundle
import android.view.View
import android.view.ViewGroup
import android.widget.TextView
import org.json.JSONException
import org.json.JSONObject

/** One attempt: its picture, every figure behind it, and the limits it was judged by at the time. */
class AttemptActivity : SavedActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        showPage(R.layout.attempt, getString(R.string.history_detail))
        val id = intent.getStringExtra(ATTEMPT_ID).orEmpty()
        load({ it.find(id) }) { attempt ->
            val exercise = attempt?.summary?.exercise
            if (exercise == null) showState(R.string.history_missing, action = R.string.history_back) { finish() }
            else show(exercise, attempt)
        }
    }

    private fun show(exercise: Exercise, attempt: SavedAttempt) {
        val summary = attempt.summary
        val parameters = try {
            JSONObject(attempt.parameters)
        } catch (_: JSONException) {
            JSONObject()
        }
        showPageTitle(getString(exercise.title))
        showOptional(R.id.page_note, dateAndSource(summary))
        findViewById<TextView>(R.id.history_outcome).showOutcome(summary.outcome)
        showPicture(exercise, summary.measuredMs, summary.score)
        showOptional(R.id.history_reason, attempt.reason?.takeIf { it.isNotBlank() }?.let { reasonText(it) })

        val score = summary.score?.let(::scoreText)
        val main = score?.columns?.first() ?: Pair(
            when {
                exercise == Exercise.BRAKE_REACTION -> R.string.result_reaction_time
                exercise == Exercise.STEERING -> R.string.steering_total
                exercise == Exercise.ACCEL_HOLD && summary.ruleVersion > 1 -> R.string.accel_in_band
                else -> R.string.result_longest_hold
            },
            headlineMeasurement(exercise, summary.measuredMs, summary.score) ?: getString(R.string.result_no_measurement),
        )
        addFigure(main.first, main.second)
        addFigure(R.string.history_saved_goal, goal(exercise, parameters) ?: getString(R.string.history_missing_goal))
        score?.columns?.drop(1)?.filterNotNull()?.forEach { (label, value) -> addFigure(label, value) }
        showOptional(R.id.history_notes, listOfNotNull(
            score?.summary,
            score?.detail,
            parameters.duration("attempt_ms")?.let { getString(R.string.history_attempt_limit, plainSeconds(it)) },
            (parameters.opt("rpm_max") as? Int)?.takeIf { it > 0 }
                ?.let { getString(R.string.history_rpm_limit, decimals(0, 0).format(it)) },
            parameters.optJSONArray(CONFIRMED_BY_INSTRUCTOR)?.let { items ->
                confirmedText((0 until items.length()).map(items::getString))
            },
        ).joinToString("\n").ifEmpty { null })
        findViewById<View>(R.id.history_attempt).visibility = View.VISIBLE
    }

    private fun addFigure(label: Int, value: String) {
        val figures = findViewById<ViewGroup>(R.id.history_figures)
        val row = layoutInflater.inflate(R.layout.history_figure, figures, false)
        row.findViewById<TextView>(R.id.figure_label).setText(label)
        row.findViewById<TextView>(R.id.figure_value).text = value
        figures.addView(row)
    }

    /** The goal as it was when the attempt was made. */
    private fun goal(exercise: Exercise, parameters: JSONObject): String? {
        val hold = parameters.duration("hold_ms")
        return when (exercise) {
            Exercise.BRAKE_HOLD -> hold?.let { getString(R.string.result_min_hold, plainSeconds(it)) }
            Exercise.BRAKE_REACTION -> parameters.duration("reaction_limit_ms")?.let {
                val pass = parameters.opt("pass_tries") as? Int
                val tries = parameters.opt("tries") as? Int
                if (pass != null && tries != null) getString(R.string.series_goal, pass, tries, plainSeconds(it))
                else getString(R.string.result_reaction_limit, plainSeconds(it))
            }
            Exercise.STEERING -> {
                val angle = parameters.opt("steer_deg") as? Int
                val tolerance = parameters.opt("steer_tolerance_deg") as? Int
                if (angle == null || tolerance == null || hold == null) null
                else getString(R.string.steering_goal, angle, tolerance, plainSeconds(hold))
            }
            Exercise.ACCEL_HOLD -> {
                val min = parameters.opt("accel_min_pct") as? Int
                val max = parameters.opt("accel_max_pct") as? Int
                val scored = parameters.duration("scored_ms")
                val share = parameters.opt("pass_pct") as? Int
                if (min == null || max == null) null
                else if (scored != null && share != null) getString(R.string.accel_goal, min, max, share, plainSeconds(scored))
                else hold?.let { getString(R.string.result_accel_goal, min, max, plainSeconds(it)) }
            }
        }
    }

    private fun JSONObject.duration(key: String): Long? = (opt(key) as? Number)?.toLong()?.takeIf { it > 0 }

    internal companion object {
        const val ATTEMPT_ID = "attemptId"
    }
}
