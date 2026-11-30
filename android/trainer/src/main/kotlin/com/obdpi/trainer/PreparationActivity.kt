package com.obdpi.trainer

import android.app.Activity
import android.content.Intent
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.view.View
import android.widget.TextView
import com.obdpi.client.VehicleClient
import java.text.NumberFormat
import java.util.Locale

class PreparationActivity : Activity() {
    private lateinit var exercise: Exercise
    private lateinit var source: TextView
    private lateinit var goal: TextView
    private lateinit var pedal: TextView
    private lateinit var readiness: TextView
    private lateinit var reason: TextView

    private val handler = Handler(Looper.getMainLooper())
    private var client: VehicleClient? = null
    private var displayed: PreparationStatus? = null
    private var hasReceivedData = false
    private val pedalFormat = NumberFormat.getNumberInstance(Locale.forLanguageTag("vi-VN")).apply {
        maximumFractionDigits = 1
    }

    // Recheck even when the stream falls silent so a stale sample can't leave the screen ready.
    private val refresh = object : Runnable {
        override fun run() {
            val gateway = client ?: return
            val sample = gateway.latest()
            if (sample != null) hasReceivedData = true
            val status = preparationStatus(exercise, gateway.connection.value, gateway.hello.value, sample, hasReceivedData)
            if (status != displayed) render(status)
            handler.postDelayed(this, 200)
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val selected = Exercise.entries.find { it.name == intent.getStringExtra(EXTRA_EXERCISE) }
        if (selected == null) {
            finish()
            return
        }
        exercise = selected
        setContentView(R.layout.preparation)
        source = findViewById(R.id.prep_source)
        goal = findViewById(R.id.prep_goal)
        pedal = findViewById(R.id.prep_pedal)
        readiness = findViewById(R.id.prep_readiness)
        reason = findViewById(R.id.prep_reason)
        findViewById<TextView>(R.id.prep_title).setText(exercise.title)
        findViewById<TextView>(R.id.prep_summary).setText(exercise.summary)
        findViewById<View>(R.id.prep_back).setOnClickListener { finish() }
        findViewById<View>(R.id.prep_instructions).setOnClickListener {
            startActivity(Intent(this, ExerciseInfoActivity::class.java)
                .putExtra(ExerciseInfoActivity.EXTRA_EXERCISE, exercise.name))
        }
        render(PreparationStatus(R.string.source_wait))
    }

    override fun onStart() {
        super.onStart()
        if (!::exercise.isInitialized) return
        client = VehicleClient(clock = SystemClock::elapsedRealtime).start()
        refresh.run()
    }

    override fun onStop() {
        handler.removeCallbacks(refresh)
        client?.close()
        client = null
        super.onStop()
    }

    private fun render(status: PreparationStatus) {
        val previous = displayed
        displayed = status
        if (previous?.source != status.source || previous.linkDown != status.linkDown) {
            val sourceName = getString(status.source)
            val detail = if (status.linkDown) getString(R.string.source_down, sourceName) else sourceName
            source.text = getString(R.string.source_description, detail)
            goal.visibility = if (status.source == R.string.source_sim) View.VISIBLE else View.GONE
            goal.setText(exercise.simulatorGoal)
        }
        if (previous?.pedal != status.pedal || previous.pedalPercent != status.pedalPercent) {
            val percent = status.pedalPercent
            pedal.text = if (percent != null) {
                getString(status.pedal, pedalFormat.format(percent))
            } else getString(status.pedal)
        }
        if (previous == null || previous.blocker != status.blocker) {
            val ready = status.blocker == null
            readiness.setText(if (ready) R.string.prep_ready else R.string.prep_waiting)
            readiness.setTextColor(getColor(if (ready) R.color.accent else R.color.warm))
            reason.setText(status.blocker ?: R.string.prep_ready_detail)
        }
    }

    companion object {
        internal const val EXTRA_EXERCISE = "exercise"
    }
}
