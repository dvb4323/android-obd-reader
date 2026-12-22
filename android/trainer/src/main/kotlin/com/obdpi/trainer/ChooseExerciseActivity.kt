package com.obdpi.trainer

import android.content.Intent
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.view.View
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.TextView
import com.obdpi.client.VehicleClient
import kotlinx.coroutines.MainScope
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch

class ChooseExerciseActivity : TrainerActivity() {
    private val scope = MainScope()
    private lateinit var source: TextView
    private lateinit var learner: TextView
    private val signalLabels = mutableMapOf<Exercise, TextView>()
    private val handler = Handler(Looper.getMainLooper())
    private var client: VehicleClient? = null
    private var displayed: ChooserStatus? = null

    // Check freshness even when the gateway stops sending messages.
    private val refresh = object : Runnable {
        override fun run() {
            val gateway = client ?: return
            val status = chooserStatus(gateway.connection.value, gateway.hello.value, gateway.latest())
            if (status != displayed) render(status)
            handler.postDelayed(this, 200)
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val shallowLandscape = resources.getBoolean(R.bool.chooser_shallow_landscape)
        setContentView(if (shallowLandscape) R.layout.chooser_shallow else R.layout.chooser)
        source = findViewById(R.id.source)
        learner = findViewById(R.id.learner)
        learner.setOnClickListener { startActivity(Intent(this, LearnersActivity::class.java)) }
        findViewById<View>(R.id.history).setOnClickListener {
            startActivity(Intent(this, HistoryActivity::class.java))
        }
        findViewById<View>(R.id.settings).setOnClickListener {
            startActivity(Intent(this, SettingsActivity::class.java))
        }
        val list = findViewById<LinearLayout>(R.id.exercises)
        val exerciseLayout = if (shallowLandscape) R.layout.exercise_tile else R.layout.exercise_row
        for (exercise in Exercise.entries) {
            val row = layoutInflater.inflate(exerciseLayout, list, false)
            row.findViewById<ImageView>(R.id.symbol)?.setImageResource(exercise.symbol)
            row.findViewById<TextView>(R.id.name).setText(exercise.title)
            row.findViewById<TextView>(R.id.summary).setText(exercise.summary)
            signalLabels[exercise] = row.findViewById(R.id.signal)
            row.setOnClickListener {
                startActivity(Intent(this, PreparationActivity::class.java)
                    .putExtra(PreparationActivity.EXTRA_EXERCISE, exercise.name))
            }
            list.addView(row)
        }
        clearAutomotiveBack()
        render(ChooserStatus())
    }

    override fun onStart() {
        super.onStart()
        client = GatewayEndpoint.connect()
        refresh.run()
        scope.launch {
            val name = currentLearnerName()
            learner.text = name
            learner.contentDescription = getString(R.string.learner_change, name)
        }
    }

    override fun onStop() {
        handler.removeCallbacks(refresh)
        client?.close()
        client = null
        super.onStop()
    }

    override fun onDestroy() {
        scope.cancel()
        super.onDestroy()
    }

    private fun render(status: ChooserStatus) {
        displayed = status
        val sourceName = getString(status.source)
        val detail = if (status.linkDown) getString(R.string.source_down, sourceName) else sourceName
        source.text = getString(R.string.source_description, detail)
        // Before any data arrives the source line says it once; the rows only speak up about their own signal.
        val waiting = status.signals.isEmpty()
        source.setTextColor(getColor(if (waiting) R.color.warm else R.color.muted))
        for ((exercise, label) in signalLabels) {
            label.visibility = if (waiting) View.INVISIBLE else View.VISIBLE
            val signal = status.signals[exercise] ?: R.string.signal_wait
            label.setText(signal)
            val color = if (signal == R.string.signal_ok) R.color.accent else R.color.warm
            label.setTextColor(getColor(color))
        }
    }
}
