package com.obdpi.trainer

import android.content.Intent
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.view.View
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.TextView
import android.widget.Toast
import com.obdpi.client.ConnectionState
import com.obdpi.client.VehicleClient
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.MainScope
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch

/** Names the next thing to do before practice can start. Until then both pedals drive the car as a warm-up. */
class PreparationActivity : TrainerActivity() {
    private val scope = MainScope()
    private lateinit var exercise: Exercise
    private lateinit var meta: TextView
    private lateinit var cue: TextView
    private lateinit var detail: TextView
    private lateinit var startPractice: View
    private lateinit var checkList: LinearLayout
    private lateinit var scene: RoadSceneView
    private lateinit var brakePedal: BrakePedalView
    private lateinit var accelPedal: AcceleratorPedalView
    private lateinit var wheel: SteeringWheelView

    private val handler = Handler(Looper.getMainLooper())
    private var client: VehicleClient? = null
    private var samples: Job? = null
    private var learnerName = ""
    private var displayed: PreparationStatus? = null
    private var displayedChecks: List<PreparationCheck>? = null
    private var hasReceivedData = false

    // Recheck even when the stream falls silent so a stale sample can't leave the screen ready.
    private val refresh = object : Runnable {
        override fun run() {
            update()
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
        meta = findViewById(R.id.prep_meta)
        cue = findViewById(R.id.prep_cue)
        detail = findViewById(R.id.prep_detail)
        checkList = findViewById(R.id.prep_checks)
        scene = findViewById(R.id.prep_scene)
        scene.showsSun = false
        scene.reservedBottom = resources.getDimensionPixelSize(R.dimen.prep_buttons_over_road)
        brakePedal = findViewById(R.id.prep_brake)
        clearAutomotiveBack(brakePedal)
        accelPedal = findViewById(R.id.prep_accel)
        accelPedal.showsBand = exercise == Exercise.ACCEL_HOLD
        wheel = findViewById(R.id.prep_wheel)
        wheel.target = 0
        showControls(exercise, brakePedal, accelPedal, wheel)
        startPractice = findViewById(R.id.prep_start)
        startPractice.setOnClickListener {
            val gateway = client ?: return@setOnClickListener
            val status = preparationStatus(exercise, gateway.connection.value, gateway.hello.value, gateway.latest())
            if (status.blocker == null) {
                startPractice.isEnabled = false
                startActivity(Intent(this, PracticeActivity::class.java)
                    .putExtra(EXTRA_EXERCISE, exercise.name).putExtra(EXTRA_LEARNER, currentLearnerId))
            }
        }
        findViewById<TextView>(R.id.prep_title).setText(exercise.title)
        findViewById<View>(R.id.prep_back).setOnClickListener { finish() }
        findViewById<View>(R.id.prep_instructions).setOnClickListener {
            startActivity(Intent(this, ExerciseInfoActivity::class.java)
                .putExtra(ExerciseInfoActivity.EXTRA_EXERCISE, exercise.name))
        }
        scope.launch {
            learnerName = currentLearnerName()
            displayed?.let(::renderSource)
        }
        hasReceivedData = savedInstanceState?.getBoolean(HAS_RECEIVED_DATA) == true
        val initial = preparationStatus(
            exercise, ConnectionState.DISCONNECTED, null, null, hasReceivedData = hasReceivedData,
        )
        render(initial, preparationChecks(exercise, initial, null))
    }

    override fun onSaveInstanceState(outState: Bundle) {
        super.onSaveInstanceState(outState)
        outState.putBoolean(HAS_RECEIVED_DATA, hasReceivedData)
    }

    override fun onStart() {
        super.onStart()
        if (!::exercise.isInitialized) return
        displayed = null
        val gateway = GatewayEndpoint.connect()
        client = gateway
        // The pedals follow every reading, not just the regular check.
        samples = CoroutineScope(Dispatchers.Main.immediate).launch { gateway.statePackets.collect { update() } }
        refresh.run()
    }

    override fun onStop() {
        handler.removeCallbacks(refresh)
        samples?.cancel()
        samples = null
        client?.close()
        client = null
        super.onStop()
    }

    override fun onDestroy() {
        scope.cancel()
        super.onDestroy()
    }

    private fun update() {
        val gateway = client ?: return
        val sample = gateway.latest()
        if (sample != null) hasReceivedData = true
        val status = preparationStatus(
            exercise, gateway.connection.value, gateway.hello.value, sample, hasReceivedData = hasReceivedData,
        )
        render(status, preparationChecks(exercise, status, sample))
    }

    private fun render(status: PreparationStatus, checks: List<PreparationCheck>) {
        val previous = displayed
        displayed = status
        if (previous?.source != status.source || previous.linkDown != status.linkDown) renderSource(status)
        if (previous == null || previous.blocker != status.blocker || checks != displayedChecks) {
            renderNextStep(status, checks.count { it.state == CheckState.NOT_MET || it.state == CheckState.TO_CONFIRM })
        }
        if (checks != displayedChecks) renderChecks(checks)
        startPractice.isEnabled = status.blocker == null

        brakePedal.show(status.brake)
        accelPedal.show(status.accel)
        wheel.show(status.steer)
        scene.running = status.brake != null || status.accel != null
        status.brake?.let { scene.braking = it }
        status.accel?.let { scene.accel = it }
    }

    private fun renderSource(status: PreparationStatus) {
        val source = getString(status.source)
        meta.text = listOf(learnerName, if (status.linkDown) getString(R.string.source_down, source) else source)
            .filter { it.isNotEmpty() }.joinToString(getString(R.string.separator))
    }

    private fun renderNextStep(status: PreparationStatus, left: Int) {
        val blocker = status.blocker
        val action = blocker?.let(::blockerAction)
        // Pressing a pedal here is trying it out, not a mistake.
        val warmUp = blocker == null || action == R.string.check_brake || action == R.string.check_accel ||
            action == R.string.check_wheel
        cue.text = getString(when {
            blocker == null -> R.string.prep_ready
            blocker == R.string.prep_settling -> blocker
            else -> action ?: R.string.prep_waiting
        }).removeSuffix(".")
        cue.setTextColor(getColor(if (blocker == null) R.color.accent else if (warmUp) R.color.ink else R.color.warm))
        detail.text = when {
            warmUp -> {
                // Short screens have room for one line only.
                val goal = if (status.accepted) getString(exercise.goal) else null
                val hint = if (exercise != Exercise.STEERING && (goal == null || resources.getBoolean(R.bool.prep_shows_hint))) {
                    getString(R.string.prep_warm_up)
                } else null
                listOfNotNull(goal, hint).joinToString("\n")
            }
            action != null -> getString(R.string.prep_left, left)
            blocker == R.string.prep_settling -> null
            blocker == R.string.prep_confirm -> getString(R.string.prep_confirm_how)
            else -> getString(blocker!!)
        }
    }

    private fun renderChecks(checks: List<PreparationCheck>) {
        displayedChecks = checks
        while (checkList.childCount > checks.size) checkList.removeViewAt(checkList.childCount - 1)
        while (checkList.childCount < checks.size) layoutInflater.inflate(R.layout.preparation_tile, checkList)
        checks.forEachIndexed { index, check ->
            val (mark, color, description) = when (check.state) {
                CheckState.MET -> Triple(R.drawable.ic_check_met, R.color.ink, R.string.check_met)
                CheckState.NOT_MET -> Triple(R.drawable.ic_check_not_met, R.color.warm, R.string.check_not_met)
                CheckState.UNKNOWN -> Triple(R.drawable.ic_check_unknown, R.color.muted, R.string.check_unknown)
                CheckState.TO_CONFIRM -> Triple(R.drawable.ic_check_unknown, R.color.warm, R.string.check_to_confirm)
                CheckState.CONFIRMED -> Triple(R.drawable.ic_check_met, R.color.accent, R.string.check_confirmed)
            }
            val tile = checkList.getChildAt(index)
            tile.contentDescription = getString(description, getString(check.label))
            tile.setBackgroundResource(when (check.state) {
                CheckState.NOT_MET, CheckState.TO_CONFIRM -> R.drawable.tile_to_do
                else -> R.drawable.tile
            })
            tile.setOnClickListener(check.manual?.let { item -> View.OnClickListener { confirm(item, check.state == CheckState.TO_CONFIRM) } })
            tile.isClickable = check.manual != null
            tile.findViewById<ImageView>(R.id.tile_mark).setImageResource(mark)
            tile.findViewById<ImageView>(R.id.tile_icon).apply {
                setImageResource(check.icon)
                setColorFilter(getColor(color))
            }
            tile.findViewById<TextView>(R.id.tile_label).apply {
                setText(check.label)
                setTextColor(getColor(color))
            }
        }
    }

    /** The gateway decides. The tile follows its next state, so nothing here pretends the answer. */
    private fun confirm(item: String, on: Boolean) {
        val gateway = client ?: return
        scope.launch {
            val reply = gateway.request("confirm_manual", mapOf("item" to item, "on" to on))
            if (!reply.ok) Toast.makeText(this@PreparationActivity, R.string.prep_confirm_failed, Toast.LENGTH_LONG).show()
        }
    }

    companion object {
        internal const val EXTRA_EXERCISE = "exercise"
        internal const val EXTRA_LEARNER = "learner"
        private const val HAS_RECEIVED_DATA = "hasReceivedData"
    }
}
