package com.obdpi.trainer

import android.database.sqlite.SQLiteException
import android.os.Bundle
import android.util.Log
import android.view.View
import android.widget.LinearLayout
import android.widget.Toast
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.MainScope
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/** Choosing who practises. Every attempt, record and history belongs to that person. Settings manages the list. */
class LearnersActivity : TrainerActivity() {
    private val scope = MainScope()

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.learners)
        setTitle(R.string.learners)
        findViewById<View>(R.id.learner_back).setOnClickListener { finish() }
        clearAutomotiveBack()
        scope.launch {
            val learners = try {
                withContext(Dispatchers.IO) { AttemptStore(applicationContext).use { it.learners() } }
            } catch (error: SQLiteException) {
                Log.w("TrainerLearners", "Could not read learners", error)
                Toast.makeText(this@LearnersActivity, R.string.learner_error, Toast.LENGTH_LONG).show()
                return@launch
            }
            show(learners)
        }
    }

    private fun show(learners: List<LearnerSummary>) {
        val rows = findViewById<LinearLayout>(R.id.learner_rows)
        val current = currentLearnerId
        for (summary in learners.byName()) {
            val id = summary.learner?.id
            val chosen = id == current
            addLearnerRow(rows, summary, R.drawable.ic_check_met).apply {
                isSelected = chosen
                findViewById<View>(R.id.learner_icon).apply {
                    contentDescription = getString(R.string.learner_chosen)
                    visibility = if (chosen) View.VISIBLE else View.INVISIBLE
                }
                setOnClickListener {
                    currentLearnerId = id
                    finish()
                }
            }
        }
    }

    override fun onDestroy() {
        scope.cancel()
        super.onDestroy()
    }
}
