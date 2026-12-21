package com.obdpi.trainer

import android.app.Activity
import android.content.Intent
import android.content.pm.PackageManager
import android.database.sqlite.SQLiteException
import android.os.Bundle
import android.util.Log
import android.view.View
import android.view.ViewGroup
import android.widget.BaseAdapter
import android.widget.Button
import android.widget.FrameLayout
import android.widget.ListView
import android.widget.RadioButton
import android.widget.RadioGroup
import android.widget.TextView
import java.text.NumberFormat
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.MainScope
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.json.JSONException
import org.json.JSONObject

class HistoryActivity : Activity() {
    private val scope = MainScope()
    private val locale = Locale.forLanguageTag("vi-VN")
    private val time = SimpleDateFormat("HH:mm · dd/MM/yyyy", locale)
    private val day = SimpleDateFormat("dd/MM", locale)
    private val numbers = NumberFormat.getNumberInstance(locale).apply { maximumFractionDigits = 2 }
    private lateinit var list: ListView
    private lateinit var state: View
    private var listPosition = 0
    private var listOffset = 0
    private var filter: Exercise? = null

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.history)
        list = findViewById(R.id.history_list)
        state = findViewById(R.id.history_state)
        if (packageManager.hasSystemFeature(PackageManager.FEATURE_AUTOMOTIVE)) {
            // The floating system Back control overlaps the start edge without a window inset.
            val clearance = resources.getDimensionPixelSize(R.dimen.history_automotive_start_inset) -
                resources.getDimensionPixelSize(R.dimen.history_start_inset)
            for (content in listOf(list, findViewById<View>(R.id.history_attempt))) {
                content.layoutParams = (content.layoutParams as FrameLayout.LayoutParams).apply {
                    marginStart = clearance.coerceAtLeast(0)
                }
            }
            findViewById<View>(R.id.history_record).apply {
                setPaddingRelative(paddingStart + clearance.coerceAtLeast(0), paddingTop, paddingEnd, paddingBottom)
            }
            findViewById<View>(R.id.history_progress).apply {
                setPaddingRelative(paddingStart + clearance.coerceAtLeast(0), paddingTop, paddingEnd, paddingBottom)
            }
        }
        listPosition = savedInstanceState?.getInt(LIST_POSITION) ?: 0
        listOffset = savedInstanceState?.getInt(LIST_OFFSET) ?: 0
        filter = Exercise.entries.find { it.name == savedInstanceState?.getString(FILTER) }
        val id = intent.getStringExtra(ATTEMPT_ID)
        val title = if (id == null) R.string.history else R.string.history_detail
        setTitle(title)
        findViewById<TextView>(R.id.history_title).setText(title)
        findViewById<View>(R.id.history_back).apply {
            if (id != null) contentDescription = getText(R.string.history_back)
            setOnClickListener { finish() }
        }
        load()
    }

    private fun load() {
        showState(R.string.history_loading)
        val id = intent.getStringExtra(ATTEMPT_ID)
        scope.launch {
            try {
                if (id == null) {
                    val name = getString(R.string.history_learner, currentLearnerName())
                    setTitle(name)
                    findViewById<TextView>(R.id.history_title).text = name
                    val learner = currentLearnerId
                    val attempts = readAttempts { it.list(learner) }
                    if (attempts.isEmpty()) {
                        showState(R.string.history_empty, R.string.history_help, R.string.choose) { finish() }
                    } else {
                        showFilters(attempts)
                        showList(attempts)
                        list.setSelectionFromTop(listPosition, listOffset)
                    }
                } else {
                    val attempt = readAttempts { it.find(id) }
                    if (attempt == null) {
                        showState(R.string.history_missing, action = R.string.history_back) { finish() }
                    } else {
                        showAttempt(attempt)
                    }
                }
            } catch (error: SQLiteException) {
                Log.w("TrainerHistory", "Could not read saved attempts", error)
                showState(R.string.history_error, action = R.string.history_retry) { load() }
            }
        }
    }

    private fun showFilters(attempts: List<AttemptSummary>) {
        val group = findViewById<RadioGroup>(R.id.history_filter_group)
        group.setOnCheckedChangeListener(null)
        group.removeAllViews()
        for (exercise in listOf(null) + Exercise.entries) {
            val button = layoutInflater.inflate(R.layout.history_filter, group, false) as RadioButton
            button.id = View.generateViewId()
            button.isSaveEnabled = false
            button.setText(exercise?.title ?: R.string.history_all)
            button.tag = exercise
            group.addView(button)
            if (exercise == filter) group.check(button.id)
        }
        group.setOnCheckedChangeListener { _, id ->
            filter = group.findViewById<View>(id).tag as Exercise?
            showList(attempts)
        }
        findViewById<View>(R.id.history_filters).visibility = View.VISIBLE
    }

    private fun showList(attempts: List<AttemptSummary>) {
        val exercise = filter
        val shown = if (exercise == null) attempts else attempts.filter { it.exercise == exercise }
        val record = exercise?.let { practiceRecord(it, attempts) }
        showOptional(R.id.history_record, record?.let { recordText(exercise, it) })
        showProgress(exercise, attempts)
        if (shown.isEmpty()) {
            list.visibility = View.GONE
            showState(R.string.history_none_for_exercise)
            return
        }
        list.adapter = AttemptAdapter(shown)
        list.setOnItemClickListener { _, _, position, _ ->
            startActivity(Intent(this, HistoryActivity::class.java).putExtra(ATTEMPT_ID, shown[position].id))
        }
        state.visibility = View.GONE
        list.visibility = View.VISIBLE
    }

    private fun showProgress(exercise: Exercise?, attempts: List<AttemptSummary>) {
        val progress = exercise?.let { progress(it, attempts) }
        findViewById<View>(R.id.history_progress).visibility = if (progress == null) View.GONE else View.VISIBLE
        if (progress == null) return
        val title = getString(when (exercise) {
            Exercise.BRAKE_HOLD -> R.string.progress_brake_hold
            Exercise.BRAKE_REACTION -> R.string.progress_brake_reaction
            Exercise.ACCEL_HOLD -> R.string.progress_accel_hold
        })
        findViewById<TextView>(R.id.progress_title).text = title
        showOptional(R.id.progress_goal, progress.goal?.let { getString(R.string.progress_goal, it.toInt()) })
        val missing = progress.points.count { it.value == null }
        showOptional(R.id.progress_missing, if (missing == 0) null else getString(R.string.progress_missing, missing))
        val measured = progress.points.filter { it.value != null }
        val picked = findViewById<TextView>(R.id.progress_picked)
        findViewById<ProgressView>(R.id.progress_chart).apply {
            contentDescription = "$title. " + getString(
                R.string.progress_description, describe(exercise, measured.first()), describe(exercise, measured.last()),
            )
            show(progress, ::axisNumber) { picked.text = describe(exercise, it) }
        }
    }

    private fun describe(exercise: Exercise, point: ProgressPoint): String = getString(
        R.string.progress_picked, point.number, day.format(Date(point.endedAtMs)),
        progressValueText(exercise, point.value ?: 0.0),
        getString(if (point.passed) R.string.practice_passed else R.string.practice_failed),
    )

    private suspend fun <T> readAttempts(query: (AttemptStore) -> T): T = withContext(Dispatchers.IO) {
        AttemptStore(applicationContext).use(query)
    }

    private fun showState(message: Int, description: Int? = null, action: Int? = null, onAction: () -> Unit = {}) {
        state.visibility = View.VISIBLE
        findViewById<TextView>(R.id.history_message).setText(message)
        findViewById<TextView>(R.id.history_description).apply {
            visibility = if (description == null) View.GONE else View.VISIBLE
            description?.let(::setText)
        }
        findViewById<Button>(R.id.history_action).apply {
            visibility = if (action == null) View.GONE else View.VISIBLE
            action?.let(::setText)
            setOnClickListener { onAction() }
        }
    }

    private fun showAttempt(attempt: SavedAttempt) {
        val summary = attempt.summary
        val parameters = try {
            JSONObject(attempt.parameters)
        } catch (_: JSONException) {
            JSONObject()
        }
        val hold = parameters.duration("hold_ms")
        val min = parameters.opt("accel_min_pct") as? Int
        val max = parameters.opt("accel_max_pct") as? Int
        val scored = parameters.duration("scored_ms")
        val share = parameters.opt("pass_pct") as? Int
        val goal = when (summary.exercise) {
            Exercise.BRAKE_HOLD -> hold?.let { getString(R.string.result_min_hold, seconds(it)) }
            Exercise.BRAKE_REACTION -> parameters.duration("reaction_limit_ms")?.let {
                val pass = parameters.opt("pass_tries") as? Int
                val tries = parameters.opt("tries") as? Int
                if (pass != null && tries != null) getString(R.string.series_goal, pass, tries, seconds(it))
                else getString(R.string.result_reaction_limit, seconds(it))
            }
            Exercise.ACCEL_HOLD -> if (scored != null && share != null && min != null && max != null) {
                getString(R.string.accel_goal, min, max, share, seconds(scored))
            } else if (hold != null && min != null && max != null && min in 0..max && max <= 100) {
                getString(R.string.result_accel_goal, min, max, seconds(hold))
            } else null
            null -> null
        }

        setTitle(exerciseTitle(summary))
        findViewById<TextView>(R.id.history_title).setText(exerciseTitle(summary))
        showOutcome(findViewById(R.id.history_outcome), summary.outcome)
        findViewById<TextView>(R.id.history_meta).text = metadata(summary)
        val score = summary.score?.let(::scoreText)
        findViewById<TextView>(R.id.history_measurement_label).setText(score?.columns?.first()?.first ?: when {
            summary.exercise == null -> R.string.history_measurement
            summary.exercise == Exercise.BRAKE_REACTION -> R.string.result_reaction_time
            summary.exercise == Exercise.ACCEL_HOLD && summary.ruleVersion > 1 -> R.string.accel_in_band
            else -> R.string.result_longest_hold
        })
        findViewById<TextView>(R.id.history_measurement).text = score?.columns?.first()?.second ?: measurement(summary) ?: getString(R.string.result_no_measurement)
        findViewById<TextView>(R.id.history_goal).text = goal ?: getString(R.string.history_missing_goal)
        showOptional(R.id.history_score, score?.let { text ->
            val figures = text.columns.drop(1).filterNotNull().map { (label, value) -> "${getString(label)}: $value" }
            (listOfNotNull(text.summary) + figures + listOfNotNull(text.detail)).joinToString("\n")
        })
        showOptional(R.id.history_reason, attempt.reason?.takeIf { it.isNotBlank() })
        showOptional(R.id.history_attempt_limit, parameters.duration("attempt_ms")?.let {
            getString(R.string.history_attempt_limit, seconds(it))
        })
        showOptional(R.id.history_rpm_limit, (parameters.opt("rpm_max") as? Int)?.takeIf { it > 0 }?.let {
            getString(R.string.history_rpm_limit, numbers.format(it))
        })
        state.visibility = View.GONE
        findViewById<View>(R.id.history_attempt).visibility = View.VISIBLE
    }

    private fun measurement(attempt: AttemptSummary): String? {
        val exercise = attempt.exercise ?: return null
        return headlineMeasurement(exercise, attempt.measuredMs, attempt.score)
    }

    private fun showOptional(id: Int, value: String?) {
        findViewById<TextView>(id).apply {
            visibility = if (value == null) View.GONE else View.VISIBLE
            text = value
        }
    }

    private fun exerciseTitle(attempt: AttemptSummary) = attempt.exercise?.title ?: R.string.history_unknown_exercise

    private fun metadata(attempt: AttemptSummary): String {
        val source = when (attempt.source) {
            PracticeResult.SOURCE -> R.string.source_sim
            "replay" -> R.string.source_replay
            "elm" -> R.string.source_elm
            "socketcan" -> R.string.source_can
            else -> R.string.source_unknown
        }
        return getString(R.string.history_date_source, time.format(Date(attempt.endedAtMs)), getString(source))
    }

    private fun showOutcome(view: TextView, outcome: PracticeOutcome?) {
        view.setText(when (outcome) {
            PracticeOutcome.PASSED -> R.string.practice_passed
            PracticeOutcome.TIMED_OUT, PracticeOutcome.HIGH_RPM, PracticeOutcome.FALSE_STARTS -> R.string.practice_failed
            PracticeOutcome.ENDED -> R.string.history_ended
            PracticeOutcome.INTERRUPTED -> R.string.history_interrupted
            null -> R.string.history_unknown_outcome
        })
        view.setTextColor(getColor(when (outcome) {
            PracticeOutcome.PASSED -> R.color.accent
            PracticeOutcome.TIMED_OUT, PracticeOutcome.HIGH_RPM, PracticeOutcome.FALSE_STARTS,
            PracticeOutcome.INTERRUPTED -> R.color.warm
            PracticeOutcome.ENDED, null -> R.color.ink
        }))
    }

    private fun JSONObject.duration(key: String): Long? = when (val value = opt(key)) {
        is Int -> value.toLong().takeIf { it > 0 }
        is Long -> value.takeIf { it > 0 }
        else -> null
    }

    private fun seconds(ms: Long): String = numbers.format(ms / 1000.0)

    override fun onSaveInstanceState(outState: Bundle) {
        if (list.visibility == View.VISIBLE) {
            listPosition = list.firstVisiblePosition
            listOffset = list.getChildAt(0)?.top ?: 0
        }
        outState.putInt(LIST_POSITION, listPosition)
        outState.putInt(LIST_OFFSET, listOffset)
        outState.putString(FILTER, filter?.name)
        super.onSaveInstanceState(outState)
    }

    override fun onDestroy() {
        scope.cancel()
        super.onDestroy()
    }

    private inner class AttemptAdapter(private val attempts: List<AttemptSummary>) : BaseAdapter() {
        override fun getCount() = attempts.size
        override fun getItem(position: Int) = attempts[position]
        override fun getItemId(position: Int) = position.toLong()

        override fun getView(position: Int, convertView: View?, parent: ViewGroup): View {
            val row = convertView ?: layoutInflater.inflate(R.layout.history_row, parent, false)
            val attempt = getItem(position)
            row.findViewById<TextView>(R.id.history_row_exercise).setText(exerciseTitle(attempt))
            row.findViewById<TextView>(R.id.history_row_meta).text = metadata(attempt)
            showOutcome(row.findViewById(R.id.history_row_outcome), attempt.outcome)
            row.findViewById<TextView>(R.id.history_row_measurement).apply {
                text = measurement(attempt)
                visibility = if (text.isEmpty()) View.GONE else View.VISIBLE
            }
            return row
        }
    }

    private companion object {
        const val ATTEMPT_ID = "attemptId"
        const val LIST_POSITION = "historyListPosition"
        const val LIST_OFFSET = "historyListOffset"
        const val FILTER = "historyFilter"
    }
}
