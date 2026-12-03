package com.obdpi.trainer

import android.app.Activity
import android.content.Intent
import android.database.sqlite.SQLiteException
import android.os.Bundle
import android.util.Log
import android.view.View
import android.widget.TextView
import java.text.NumberFormat
import java.util.Locale
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.MainScope
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

class ResultActivity : Activity() {
    private val scope = MainScope()
    private lateinit var result: PracticeResult
    private lateinit var retry: View
    private lateinit var choose: View
    private lateinit var saveRetry: View
    private lateinit var saveMessage: TextView
    private var saving = false
    private var saved = false

    private val numbers = NumberFormat.getNumberInstance(Locale.forLanguageTag("vi-VN")).apply {
        maximumFractionDigits = 3
    }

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
        saveRetry = findViewById(R.id.result_save_retry)
        saveMessage = findViewById(R.id.result_save_message)

        val title = findViewById<TextView>(R.id.result_title)
        title.text = getString(R.string.result_title, getString(attempt.exercise.title))
        val outcome = findViewById<TextView>(R.id.result_outcome)
        outcome.setText(when (attempt.outcome) {
            PracticeOutcome.PASSED -> R.string.practice_passed
            PracticeOutcome.ENDED -> R.string.practice_ended
            PracticeOutcome.INTERRUPTED -> R.string.practice_interrupted
            PracticeOutcome.TIMED_OUT, PracticeOutcome.HIGH_RPM -> R.string.practice_failed
        })
        outcome.setTextColor(getColor(when (attempt.outcome) {
            PracticeOutcome.PASSED -> R.color.accent
            PracticeOutcome.ENDED -> R.color.ink
            else -> R.color.warm
        }))

        val measurement = attempt.measuredMs
        findViewById<TextView>(R.id.result_measurement).text = if (measurement == null) {
            getString(R.string.result_no_measurement)
        } else getString(R.string.result_seconds, seconds(measurement))
        if (attempt.exercise != Exercise.BRAKE_REACTION) {
            findViewById<TextView>(R.id.result_measurement_label).setText(R.string.result_longest_hold)
        }
        findViewById<TextView>(R.id.result_goal).text = when (attempt.exercise) {
            Exercise.BRAKE_HOLD -> getString(R.string.result_min_hold, seconds(BRAKE_HOLD_MS))
            Exercise.BRAKE_REACTION -> getString(R.string.result_reaction_limit, seconds(BRAKE_REACTION_MS))
            Exercise.ACCEL_HOLD -> getString(R.string.result_accel_goal, ACCEL_TARGET_MIN, ACCEL_TARGET_MAX, seconds(ACCEL_HOLD_MS))
        }

        val reason = findViewById<TextView>(R.id.result_reason)
        reason.visibility = if (attempt.reason == null) View.GONE else View.VISIBLE
        reason.text = attempt.reason.orEmpty()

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
        saveRetry.setOnClickListener { saveAttempt() }
        saved = savedInstanceState?.getBoolean(SAVED) == true
        if (!saved) saveAttempt()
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

    private fun seconds(ms: Long) = numbers.format(ms / 1000.0)

    companion object {
        internal const val EXTRA_RESULT = "practiceResult"
        private const val SAVED = "resultSaved"
    }
}
