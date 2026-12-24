package com.obdpi.trainer

import android.content.Intent
import android.os.Bundle
import android.view.View
import android.view.ViewGroup
import android.widget.BaseAdapter
import android.widget.ListView
import android.widget.TextView
import java.text.SimpleDateFormat
import java.util.Date

/** Every attempt at one exercise, newest first, next to a chart of the comparable ones. */
class AttemptsActivity : SavedActivity() {
    private val day by lazy { SimpleDateFormat(getString(R.string.date_short), locale) }
    private lateinit var list: ListView

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val exercise = Exercise.entries.find { it.name == intent.getStringExtra(EXERCISE) }
        if (exercise == null) {
            finish()
            return
        }
        showPage(R.layout.attempts, getString(exercise.title))
        list = findViewById(R.id.history_list)
        val learner = currentLearnerId
        load({ store -> learner?.let(store::learnerName) to store.list(learner) }) { (name, all) ->
            val attempts = all.filter { it.exercise == exercise }
            val record = practiceRecord(exercise, attempts)?.let { recordText(exercise, it) }
            showOptional(R.id.page_note, listOfNotNull(name ?: getString(R.string.learner_guest), record)
                .joinToString(getString(R.string.separator)))
            if (attempts.isEmpty()) {
                showState(R.string.history_none_for_exercise)
                return@load
            }
            showProgress(exercise, attempts)
            list.adapter = AttemptAdapter(attempts)
            list.setOnItemClickListener { _, _, position, _ ->
                startActivity(Intent(this, AttemptActivity::class.java)
                    .putExtra(AttemptActivity.ATTEMPT_ID, attempts[position].id))
            }
            list.setSelectionFromTop(savedInstanceState?.getInt(POSITION) ?: 0, savedInstanceState?.getInt(OFFSET) ?: 0)
        }
    }

    private fun showProgress(exercise: Exercise, attempts: List<AttemptSummary>) {
        val progress = progress(exercise, attempts) ?: return
        findViewById<View>(R.id.history_progress).visibility = View.VISIBLE
        val title = getString(when (exercise) {
            Exercise.BRAKE_HOLD -> R.string.progress_brake_hold
            Exercise.BRAKE_REACTION -> R.string.progress_brake_reaction
            Exercise.ACCEL_HOLD -> R.string.progress_accel_hold
            Exercise.STEERING -> R.string.progress_steering
        })
        findViewById<TextView>(R.id.progress_title).text = title
        showOptional(R.id.progress_goal, progress.goal?.let { getString(R.string.progress_goal, it.toInt()) })
        val missing = progress.points.count { it.value == null }
        showOptional(R.id.progress_missing, if (missing == 0) null else getString(R.string.progress_missing, missing))
        val measured = progress.points.filter { it.value != null }
        val picked = findViewById<TextView>(R.id.progress_picked)
        findViewById<ProgressView>(R.id.progress_chart).apply {
            contentDescription = getString(
                R.string.progress_description, title, describe(exercise, measured.first()), describe(exercise, measured.last()),
            )
            show(progress, { axisNumber(it) }) { picked.text = describe(exercise, it) }
        }
    }

    private fun describe(exercise: Exercise, point: ProgressPoint): String = getString(
        R.string.progress_picked, point.number, day.format(Date(point.endedAtMs)),
        progressValueText(exercise, point.value ?: 0.0),
        getString(if (point.passed) R.string.practice_passed else R.string.practice_failed),
    )

    override fun onSaveInstanceState(outState: Bundle) {
        outState.putInt(POSITION, list.firstVisiblePosition)
        outState.putInt(OFFSET, list.getChildAt(0)?.top ?: 0)
        super.onSaveInstanceState(outState)
    }

    private inner class AttemptAdapter(private val attempts: List<AttemptSummary>) : BaseAdapter() {
        override fun getCount() = attempts.size
        override fun getItem(position: Int) = attempts[position]
        override fun getItemId(position: Int) = position.toLong()

        override fun getView(position: Int, convertView: View?, parent: ViewGroup): View {
            val row = convertView ?: layoutInflater.inflate(R.layout.history_row, parent, false)
            val attempt = getItem(position)
            row.findViewById<TextView>(R.id.history_row_outcome).showOutcome(attempt.outcome)
            row.findViewById<TextView>(R.id.history_row_meta).text = dateAndSource(attempt)
            row.findViewById<TextView>(R.id.history_row_measurement).text =
                attempt.exercise?.let { headlineMeasurement(it, attempt.measuredMs, attempt.score) }
            return row
        }
    }

    internal companion object {
        const val EXERCISE = "exercise"
        private const val POSITION = "attemptsPosition"
        private const val OFFSET = "attemptsOffset"
    }
}
