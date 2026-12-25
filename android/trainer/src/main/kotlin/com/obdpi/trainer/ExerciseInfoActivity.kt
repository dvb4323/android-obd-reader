package com.obdpi.trainer

import android.app.Activity
import android.os.Bundle
import android.widget.Button
import android.widget.TextView

/** Exercise instructions reachable from preparation. */
class ExerciseInfoActivity : Activity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val exercise = Exercise.entries.find { it.name == intent.getStringExtra(EXTRA_EXERCISE) }
        if (exercise == null) {
            finish()
            return
        }
        setContentView(R.layout.exercise_info)
        setTitle(exercise.title)
        findViewById<TextView>(R.id.info_title).setText(exercise.title)
        findViewById<TextView>(R.id.info_heading).setText(R.string.instructions)
        findViewById<TextView>(R.id.info_body).setText(exercise.instructions)
        findViewById<Button>(R.id.back).apply {
            setText(R.string.prep_back)
            setOnClickListener { finish() }
        }
    }

    companion object {
        internal const val EXTRA_EXERCISE = "exercise"
    }
}
