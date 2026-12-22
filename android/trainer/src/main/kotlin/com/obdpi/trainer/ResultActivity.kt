package com.obdpi.trainer

import android.content.Intent
import android.database.sqlite.SQLiteException
import android.os.Bundle
import android.util.Log
import android.view.View
import android.widget.TextView
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.MainScope
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

class ResultActivity : TrainerActivity() {
    private val scope = MainScope()
    private lateinit var result: PracticeResult
    private lateinit var retry: View
    private lateinit var choose: View
    private lateinit var details: View
    private lateinit var saveRetry: View
    private lateinit var saveMessage: TextView
    private var saving = false
    private var saved = false

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val attempt = intent.getBundleExtra(EXTRA_RESULT)?.let(PracticeResult::fromBundle)
        if (attempt == null) {
            finish()
            return
        }
        result = attempt
        setContentView(R.layout.result)
        retry = findViewById(R.id.result_retry)
        choose = findViewById(R.id.result_choose)
        details = findViewById(R.id.result_details)
        saveRetry = findViewById(R.id.result_save_retry)
        saveMessage = findViewById(R.id.result_save_message)

        findViewById<TextView>(R.id.result_title).setText(attempt.exercise.title)
        scope.launch {
            findViewById<TextView>(R.id.result_meta).text =
                currentLearnerName() + getString(R.string.separator) + getString(R.string.source_sim)
        }
        val outcome = findViewById<TextView>(R.id.result_outcome)
        outcome.setText(when (attempt.outcome) {
            PracticeOutcome.PASSED -> R.string.practice_passed
            PracticeOutcome.ENDED -> R.string.practice_ended
            PracticeOutcome.INTERRUPTED -> R.string.practice_interrupted
            PracticeOutcome.TIMED_OUT, PracticeOutcome.HIGH_RPM, PracticeOutcome.FALSE_STARTS -> R.string.practice_failed
        })
        outcome.setTextColor(getColor(when (attempt.outcome) {
            PracticeOutcome.PASSED -> R.color.accent
            PracticeOutcome.ENDED -> R.color.ink
            PracticeOutcome.INTERRUPTED -> R.color.warm
            else -> R.color.scene_stop
        }))

        val advice = coaching(attempt)
        findViewById<TextView>(R.id.result_advice).apply {
            text = advice
            visibility = if (advice == null) View.GONE else View.VISIBLE
        }
        showPicture(attempt)

        retry.setOnClickListener {
            startActivity(Intent(this, PreparationActivity::class.java)
                .addFlags(Intent.FLAG_ACTIVITY_CLEAR_TOP)
                .putExtra(PreparationActivity.EXTRA_EXERCISE, attempt.exercise.name))
            finish()
        }
        choose.setOnClickListener {
            startActivity(Intent(this, ChooseExerciseActivity::class.java)
                .addFlags(Intent.FLAG_ACTIVITY_CLEAR_TOP or Intent.FLAG_ACTIVITY_SINGLE_TOP))
            finish()
        }
        // Reads the saved attempt, so it opens only once there is one.
        details.setOnClickListener {
            startActivity(Intent(this, HistoryActivity::class.java).putExtra(HistoryActivity.ATTEMPT_ID, attempt.attemptId))
        }
        saveRetry.setOnClickListener { saveAttempt() }
        saved = savedInstanceState?.getBoolean(SAVED) == true
        if (saved) details.isEnabled = true else saveAttempt()
    }

    /** One picture of the attempt. The figures behind it are in the details. */
    private fun showPicture(attempt: PracticeResult) {
        val scene = findViewById<RoadSceneView>(R.id.result_scene)
        scene.showsSun = false
        scene.reservedBottom = resources.getDimensionPixelSize(R.dimen.buttons_over_road)
        // The car drives on after a pass and waits otherwise.
        scene.accel = if (attempt.outcome == PracticeOutcome.PASSED) 18.0 else 0.0

        val stones = when (attempt.exercise) {
            Exercise.BRAKE_HOLD -> milestones(attempt.measuredMs ?: 0)
            Exercise.BRAKE_REACTION -> milestones(attempt.score as? ReactionSeries ?: ReactionSeries())
            Exercise.ACCEL_HOLD -> emptyList()
        }
        findViewById<MilestonesView>(R.id.result_marks).apply {
            this.stones = stones
            contentDescription = (attempt.score as? ReactionSeries)?.let { seriesProgress(it) }
            visibility = if (stones.isEmpty()) View.GONE else View.VISIBLE
        }
        val pattern = (attempt.score as? AccelScore)?.pattern.orEmpty()
        findViewById<BandTimelineView>(R.id.result_timeline).apply {
            this.pattern = pattern
            visibility = if (pattern.isEmpty()) View.GONE else View.VISIBLE
        }
    }

    private fun saveAttempt() {
        if (saving || saved) return
        saving = true
        retry.isEnabled = false
        choose.isEnabled = false
        saveRetry.visibility = View.GONE
        saveMessage.setText(R.string.result_saving)
        saveMessage.visibility = View.VISIBLE
        scope.launch {
            saved = withContext(Dispatchers.IO) {
                try {
                    AttemptStore(applicationContext).use { it.save(result) }
                    true
                } catch (error: SQLiteException) {
                    Log.w("TrainerResult", "Could not save practice attempt", error)
                    false
                }
            }
            saving = false
            retry.isEnabled = true
            choose.isEnabled = true
            saveMessage.visibility = if (saved) View.GONE else View.VISIBLE
            saveMessage.setText(R.string.result_save_failed)
            saveRetry.visibility = if (saved) View.GONE else View.VISIBLE
            details.isEnabled = saved
        }
    }

    override fun onSaveInstanceState(outState: Bundle) {
        outState.putBoolean(SAVED, saved)
        super.onSaveInstanceState(outState)
    }

    @Suppress("OVERRIDE_DEPRECATION", "DEPRECATION")
    override fun onBackPressed() {
        if (!saving) super.onBackPressed()
    }

    override fun onDestroy() {
        scope.cancel()
        super.onDestroy()
    }

    companion object {
        internal const val EXTRA_RESULT = "practiceResult"
        private const val SAVED = "resultSaved"
    }
}
