package com.obdpi.trainer

import android.content.Intent
import android.os.Bundle
import android.view.View
import android.view.ViewGroup
import android.widget.ImageView
import android.widget.TextView

/** One road per exercise with a milestone for each of the learner's latest sessions. */
class HistoryActivity : SavedActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        showPage(R.layout.history, getString(R.string.history))
        val learner = currentLearnerId
        load({ store -> learner?.let(store::learnerName) to store.list(learner) }) { (name, attempts) ->
            showPageTitle(getString(R.string.history_learner, name ?: getString(R.string.learner_guest)))
            if (attempts.isEmpty()) showState(R.string.history_empty, R.string.history_help, R.string.choose) { finish() }
            else Exercise.entries.forEach { addRoad(it, attempts) }
        }
    }

    private fun addRoad(exercise: Exercise, attempts: List<AttemptSummary>) {
        val roads = findViewById<ViewGroup>(R.id.history_roads)
        val road = layoutInflater.inflate(R.layout.history_road, roads, false)
        val sessions = sessions(exercise, attempts)
        road.findViewById<ImageView>(R.id.road_icon).setImageResource(exercise.symbol)
        road.findViewById<TextView>(R.id.road_exercise).setText(exercise.title)

        val tried = attempts.any { it.exercise == exercise }
        val passes = getString(R.string.record_passed, sessions.count { it.passed }, sessions.size)
        road.findViewById<JourneyView>(R.id.road_journey).apply {
            this.sessions = sessions
            contentDescription = passes
        }
        val trend = trend(exercise, sessions)
        road.findViewById<TextView>(R.id.road_trend).apply {
            text = when {
                !tried -> getString(R.string.history_none_for_exercise)
                sessions.isEmpty() -> getString(R.string.road_none_finished)
                trend == null -> passes
                else -> getString(if (trend > 0) R.string.road_better else if (trend < 0) R.string.road_worse else R.string.road_same)
            }
            if (trend != null && trend > 0) setTextColor(getColor(R.color.accent))
        }
        road.findViewById<TextView>(R.id.road_latest).apply {
            text = sessions.lastOrNull()?.let { sessionText(exercise, it) }
            visibility = if (text.isEmpty()) View.GONE else View.VISIBLE
        }
        road.isEnabled = tried
        road.setOnClickListener {
            startActivity(Intent(this, AttemptsActivity::class.java).putExtra(AttemptsActivity.EXERCISE, exercise.name))
        }
        roads.addView(road)
    }
}
