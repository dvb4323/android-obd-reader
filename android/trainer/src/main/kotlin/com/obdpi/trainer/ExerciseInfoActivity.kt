package com.obdpi.trainer

import android.app.Activity
import android.os.Bundle
import android.widget.Button
import android.widget.TextView

/** Read-only destinations reachable from the chooser, before any attempt exists. */
class ExerciseInfoActivity : Activity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.exercise_info)
        val exercise = Exercise.entries.find { it.name == intent.getStringExtra(EXTRA_EXERCISE) }
        val heading = exercise?.title ?: R.string.history
        setTitle(heading)
        findViewById<TextView>(R.id.info_title).setText(heading)
        findViewById<TextView>(R.id.info_heading).setText(if (exercise == null) R.string.history_empty else R.string.instructions)
        findViewById<TextView>(R.id.info_body).setText(exercise?.instructions ?: R.string.history_help)
        findViewById<Button>(R.id.back).apply {
            if (exercise != null) setText(R.string.prep_back)
            setOnClickListener { finish() }
        }
    }

    companion object {
        internal const val EXTRA_EXERCISE = "exercise"
    }
}
