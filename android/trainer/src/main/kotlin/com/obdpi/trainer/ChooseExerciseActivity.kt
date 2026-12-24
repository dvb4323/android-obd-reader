package com.obdpi.trainer

import android.animation.Animator
import android.animation.AnimatorListenerAdapter
import android.animation.ValueAnimator
import android.content.Intent
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.view.View
import android.view.animation.LinearInterpolator
import android.widget.LinearLayout
import android.widget.TextView
import com.obdpi.client.VehicleClient
import kotlin.math.PI
import kotlin.math.sin
import kotlinx.coroutines.MainScope
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch

class ChooseExerciseActivity : TrainerActivity() {
    private val scope = MainScope()
    private lateinit var source: TextView
    private lateinit var learner: TextView
    private val signalLabels = mutableMapOf<Exercise, TextView>()
    private val scenes = mutableListOf<RoadSceneView>()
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

    /** Lets the pictures move one after another, so only one thing on screen asks for attention. */
    private val turns = ValueAnimator.ofFloat(0f, TURN_SECONDS).apply {
        duration = (TURN_SECONDS * 1000).toLong()
        interpolator = LinearInterpolator()
        repeatCount = ValueAnimator.INFINITE
        var turn = 0
        addUpdateListener { act(scenes[turn], it.animatedValue as Float) }
        addListener(object : AnimatorListenerAdapter() {
            override fun onAnimationStart(animation: Animator) = begin()

            override fun onAnimationRepeat(animation: Animator) {
                scenes[turn].running = false
                turn = (turn + 1) % scenes.size
                begin()
            }

            private fun begin() = scenes[turn].run {
                exercise = exercise
                act(this, 0f)
                running = true
            }
        })
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.chooser)
        findViewById<RoadSceneView>(R.id.chooser_scene).apply {
            showsSun = false
            running = false
        }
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
        for (exercise in Exercise.entries) {
            val card = layoutInflater.inflate(R.layout.exercise_card, list, false)
            card.clipToOutline = true
            card.findViewById<TextView>(R.id.name).setText(exercise.title)
            card.findViewById<TextView>(R.id.summary).setText(exercise.summary)
            signalLabels[exercise] = card.findViewById(R.id.signal)
            scenes += card.findViewById<RoadSceneView>(R.id.scene).also {
                it.closeUp = true
                it.showsSun = false
                it.exercise = exercise
                it.running = false
                act(it, STILL_SECONDS)
                it.settle()
            }
            card.setOnClickListener {
                startActivity(Intent(this, PreparationActivity::class.java)
                    .putExtra(PreparationActivity.EXTRA_EXERCISE, exercise.name))
            }
            list.addView(card)
        }
        clearAutomotiveBack()
        render(ChooserStatus())
    }

    /** What the pedals do in a picture, [seconds] into its turn. */
    private fun act(scene: RoadSceneView, seconds: Float) {
        when (scene.exercise) {
            Exercise.BRAKE_HOLD -> {
                scene.braking = seconds > 1.4f
                scene.held = ((seconds - 1.6f) / 3).coerceIn(0f, 1f)
            }
            Exercise.BRAKE_REACTION -> scene.braking = seconds in 2f..3.6f
            Exercise.STEERING -> scene.steer = STEER_ANGLE * sin(seconds / TURN_SECONDS * 2 * PI)
            else -> scene.accel = 20 + 4 * sin(seconds * 1.6)
        }
    }

    override fun onStart() {
        super.onStart()
        client = GatewayEndpoint.connect()
        refresh.run()
        if (ValueAnimator.areAnimatorsEnabled()) turns.start()
        scope.launch {
            val name = currentLearnerName()
            learner.text = name
            learner.contentDescription = getString(R.string.learner_change, name)
        }
    }

    override fun onStop() {
        turns.cancel()
        scenes.forEach { it.running = false }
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
        // Before any data arrives the source line says it once; the cards only speak up about their own problem.
        source.setTextColor(getColor(if (status.signals.isEmpty()) R.color.warm else R.color.ink))
        for ((exercise, label) in signalLabels) {
            val signal = status.signals[exercise]
            label.visibility = if (signal == null || signal == R.string.signal_ok) View.GONE else View.VISIBLE
            signal?.let(label::setText)
        }
    }

    private companion object {
        const val TURN_SECONDS = 5f
        /** A moment of the turn that explains the exercise without moving. */
        const val STILL_SECONDS = 3.4f
    }
}
