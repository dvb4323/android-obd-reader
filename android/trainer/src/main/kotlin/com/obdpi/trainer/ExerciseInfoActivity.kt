package com.obdpi.trainer

import android.os.Bundle
import android.widget.TextView

/** Exercise instructions reachable from preparation. */
class ExerciseInfoActivity : TrainerActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val exercise = Exercise.entries.find { it.name == intent.getStringExtra(EXTRA_EXERCISE) }
        if (exercise == null) {
            finish()
            return
        }
        showPage(R.layout.exercise_info, getString(exercise.title))
        showOptional(R.id.page_note, getString(R.string.instructions))
        findViewById<TextView>(R.id.info_body).setText(exercise.instructions)
    }

    companion object {
        internal const val EXTRA_EXERCISE = "exercise"
    }
}
