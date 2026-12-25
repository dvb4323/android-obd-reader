package com.obdpi.trainer

import android.app.Activity
import android.app.AlertDialog
import android.database.sqlite.SQLiteException
import android.os.Bundle
import android.util.Log
import android.view.View
import android.view.WindowManager
import android.view.inputmethod.EditorInfo
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.TextView
import android.widget.Toast
import java.text.Collator
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.UUID
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.MainScope
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/** Choosing who practises. Every attempt, record and history belongs to that person. */
class LearnersActivity : Activity() {
    private val scope = MainScope()
    private val locale = Locale.forLanguageTag("vi-VN")
    private val day = SimpleDateFormat("dd/MM/yyyy", locale)
    private lateinit var rows: LinearLayout
    private var learners = emptyList<LearnerSummary>()
    private var dialog: AlertDialog? = null

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.learners)
        rows = findViewById(R.id.learner_rows)
        findViewById<View>(R.id.learner_back).setOnClickListener { finish() }
        findViewById<View>(R.id.learner_add).setOnClickListener { editName(null) }
        clearAutomotiveBack()
        change {}
    }

    /** Applies [action] to the store, then shows the list as it now is. */
    private fun change(done: () -> Unit = {}, action: (AttemptStore) -> Unit) {
        scope.launch {
            try {
                learners = withContext(Dispatchers.IO) {
                    AttemptStore(applicationContext).use {
                        action(it)
                        it.learners()
                    }
                }
            } catch (error: SQLiteException) {
                Log.w("TrainerLearners", "Could not read or change learners", error)
                Toast.makeText(this@LearnersActivity, R.string.learner_error, Toast.LENGTH_LONG).show()
                return@launch
            }
            done()
            if (!isFinishing) show()
        }
    }

    private fun show() {
        val names = Collator.getInstance(locale)
        val current = currentLearnerId
        rows.removeAllViews()
        for (summary in learners.sortedWith { a, b -> names.compare(a.learner?.name.orEmpty(), b.learner?.name.orEmpty()) }) {
            val learner = summary.learner
            val name = learner?.name ?: getString(R.string.learner_guest)
            val chosen = learner?.id == current
            val row = layoutInflater.inflate(R.layout.learner_row, rows, false)
            row.findViewById<TextView>(R.id.learner_name).text = name
            row.findViewById<TextView>(R.id.learner_meta).text = describe(summary)
            row.findViewById<View>(R.id.learner_check).visibility = if (chosen) View.VISIBLE else View.INVISIBLE
            row.findViewById<View>(R.id.learner_choose).apply {
                isSelected = chosen
                setOnClickListener { choose(learner?.id) }
            }
            row.findViewById<View>(R.id.learner_edit).apply {
                if (learner == null) visibility = View.INVISIBLE
                else {
                    contentDescription = getString(R.string.learner_edit_named, name)
                    setOnClickListener { editName(summary) }
                }
            }
            rows.addView(row)
        }
    }

    private fun describe(summary: LearnerSummary): String {
        val last = summary.lastAtMs ?: return getString(
            if (summary.learner == null) R.string.learner_guest_help else R.string.history_empty,
        )
        return getString(R.string.learner_attempts, summary.attempts, day.format(Date(last)))
    }

    private fun choose(id: String?) {
        currentLearnerId = id
        finish()
    }

    /** Adds a learner, or renames the one in [summary]. */
    private fun editName(summary: LearnerSummary?) {
        val learner = summary?.learner
        val content = layoutInflater.inflate(R.layout.learner_name, null)
        val input = content.findViewById<EditText>(R.id.learner_input)
        val problem = content.findViewById<TextView>(R.id.learner_problem)
        input.setText(learner?.name.orEmpty())
        input.setSelection(input.length())
        val editor = AlertDialog.Builder(this)
            .setTitle(if (learner == null) R.string.learner_add else R.string.learner_edit)
            .setView(content)
            .setPositiveButton(R.string.learner_save, null)
            .setNegativeButton(R.string.learner_cancel, null)
            .apply { if (learner != null) setNeutralButton(R.string.learner_delete) { _, _ -> confirmDelete(summary) } }
            .create()
        dialog = editor
        editor.window?.setSoftInputMode(WindowManager.LayoutParams.SOFT_INPUT_STATE_VISIBLE)
        editor.show()
        // Without focus the keyboard stays closed and the first key only moves the focus here.
        input.requestFocus()
        // Set here rather than in the builder, so a name that can't be used keeps the dialog open.
        val save = editor.getButton(AlertDialog.BUTTON_POSITIVE)
        save.setOnClickListener {
            val name = cleanLearnerName(input.text.toString())
            val others = learners.mapNotNull { it.learner }.filter { it.id != learner?.id }.map { it.name }
            val error = learnerNameError(name, others + getString(R.string.learner_guest))
            if (error != null) {
                problem.setText(error)
                problem.visibility = View.VISIBLE
                return@setOnClickListener
            }
            save.isEnabled = false
            editor.dismiss()
            if (learner == null) {
                val added = Learner(UUID.randomUUID().toString(), name)
                change({ choose(added.id) }) { it.addLearner(added) }
            } else change { it.renameLearner(learner.copy(name = name)) }
        }
        input.setOnEditorActionListener { _, action, _ ->
            (action == EditorInfo.IME_ACTION_DONE || action == EditorInfo.IME_NULL).also { if (it && save.isEnabled) save.performClick() }
        }
    }

    private fun confirmDelete(summary: LearnerSummary) {
        val learner = summary.learner ?: return
        dialog = AlertDialog.Builder(this)
            .setTitle(getString(R.string.learner_delete_title, learner.name))
            .setMessage(
                if (summary.attempts == 0) getString(R.string.learner_delete_empty)
                else getString(R.string.learner_delete_attempts, summary.attempts),
            )
            .setPositiveButton(R.string.learner_delete) { _, _ ->
                change({ if (currentLearnerId == learner.id) currentLearnerId = null }) { it.deleteLearner(learner.id) }
            }
            .setNegativeButton(R.string.learner_cancel, null)
            .show()
    }

    override fun onDestroy() {
        dialog?.dismiss()
        scope.cancel()
        super.onDestroy()
    }
}
