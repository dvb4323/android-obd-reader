package com.obdpi.trainer

import android.content.Intent
import android.content.pm.PackageManager
import android.content.res.ColorStateList
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.util.TypedValue
import android.view.View
import android.view.ViewGroup
import android.view.ViewTreeObserver
import android.widget.Button
import android.widget.ProgressBar
import android.widget.TextView
import com.obdpi.client.VehicleClient
import com.obdpi.client.VehicleSnapshot
import java.util.UUID
import kotlin.math.ceil
import kotlin.math.floor
import kotlin.math.roundToInt
import kotlin.random.Random
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch

class PracticeActivity : TrainerActivity() {
    private lateinit var session: PracticeSession
    private lateinit var root: View
    private lateinit var title: TextView
    private lateinit var end: Button
    private lateinit var cue: TextView
    private lateinit var value: TextView
    private lateinit var detail: TextView
    private lateinit var elapsed: TextView
    private lateinit var resume: Button

    // The brake exercises count down on a bar, holding the accelerator plays on the road.
    private var goal: TextView? = null
    private var progress: ProgressBar? = null
    private var scene: RoadSceneView? = null
    private var brakePedal: BrakePedalView? = null
    private var accelPedal: AcceleratorPedalView? = null
    private var timeline: BandTimelineView? = null
    private val handler = Handler(Looper.getMainLooper())
    private var client: VehicleClient? = null
    private var samples: Job? = null
    private var enteredAt = 0L
    private var nextCueAt = 0L
    private var cuePending = false
    private var cueGeneration = 0
    private var cueLit = false

    private val numbers by lazy { decimals(0, 2) }
    private val tenths by lazy { decimals(1, 1) }

    private val tick = object : Runnable {
        override fun run() {
            if (client == null || session.phase == PracticePhase.FINISHED) return
            evaluate()
            handler.postDelayed(this, 40)
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val exercise = Exercise.entries.find { it.name == intent.getStringExtra(PreparationActivity.EXTRA_EXERCISE) }
        if (exercise == null) {
            finish()
            return
        }
        @Suppress("DEPRECATION")
        val retained = lastNonConfigurationInstance as? PracticeSession
        session = retained ?: PracticeSession(
            exercise,
            attemptId = savedInstanceState?.getString(ATTEMPT_ID) ?: UUID.randomUUID().toString(),
            startedAtMs = savedInstanceState?.getLong(STARTED_AT, System.currentTimeMillis()) ?: System.currentTimeMillis(),
            initialActiveMs = savedInstanceState?.getLong(ACTIVE_TIME) ?: 0L,
            initialPauseCount = savedInstanceState?.getInt(PAUSE_COUNT) ?: 0,
            initialScore = decodeScore(exercise, savedInstanceState?.getString(SCORE)),
        )
        if (retained == null && savedInstanceState != null) {
            val savedOutcome = PracticeOutcome.entries.find { it.name == savedInstanceState.getString(OUTCOME) }
            session.finish(
                savedOutcome ?: PracticeOutcome.INTERRUPTED, savedInstanceState.getLong(MEASUREMENT),
                savedInstanceState.getInt(OUTCOME_REASON).takeIf { it != 0 },
            )
        }

        setContentView(if (exercise == Exercise.ACCEL_HOLD) R.layout.practice_road else R.layout.practice)
        root = findViewById(R.id.practice_root)
        title = findViewById(R.id.practice_title)
        title.setText(exercise.title)
        goal = findViewById(R.id.practice_goal)
        goal?.setText(exercise.simulatorGoal)
        cue = findViewById(R.id.practice_cue)
        value = findViewById(R.id.practice_value)
        detail = findViewById(R.id.practice_detail)
        elapsed = findViewById(R.id.practice_pause_elapsed)
        progress = findViewById(R.id.practice_progress)
        scene = findViewById(R.id.practice_scene)
        brakePedal = findViewById(R.id.practice_brake)
        if (packageManager.hasSystemFeature(PackageManager.FEATURE_AUTOMOTIVE)) {
            // The system floats its Back control over the left edge.
            (brakePedal?.layoutParams as? ViewGroup.MarginLayoutParams)?.marginStart =
                resources.getDimensionPixelSize(R.dimen.automotive_back_width)
        }
        accelPedal = findViewById(R.id.practice_accel)
        timeline = findViewById(R.id.practice_timeline)
        resume = findViewById(R.id.practice_resume)
        end = findViewById(R.id.practice_end)
        end.setOnClickListener { endAttempt() }
        resume.setOnClickListener {
            val gateway = client ?: return@setOnClickListener
            if (session.phase == PracticePhase.PAUSED && readiness(gateway, gateway.latest()).blocker == null) {
                arm(SystemClock.elapsedRealtime())
                evaluate()
            }
        }
        val initialStatus = if (session.phase == PracticePhase.PAUSED) {
            PreparationStatus(R.string.source_stale, blocker = R.string.source_stale)
        } else PreparationStatus(R.string.source_wait)
        render(SystemClock.elapsedRealtime(), null, initialStatus)
    }

    override fun onResume() {
        super.onResume()
        if (!::session.isInitialized) return
        if (session.phase == PracticePhase.FINISHED) {
            showResult()
            return
        }
        enteredAt = SystemClock.elapsedRealtime()
        val gateway = GatewayEndpoint.connect()
        client = gateway
        samples = CoroutineScope(Dispatchers.Main.immediate).launch {
            gateway.statePackets.collect { evaluate(it) }
        }
        tick.run()
    }

    override fun onPause() {
        if (::session.isInitialized) session.pause(R.string.practice_background, SystemClock.elapsedRealtime())
        cueGeneration++
        cuePending = false
        handler.removeCallbacks(tick)
        samples?.cancel()
        samples = null
        client?.close()
        client = null
        super.onPause()
    }

    @Suppress("OVERRIDE_DEPRECATION", "DEPRECATION")
    override fun onRetainNonConfigurationInstance(): Any? = if (::session.isInitialized) session else null

    override fun onSaveInstanceState(outState: Bundle) {
        super.onSaveInstanceState(outState)
        if (::session.isInitialized) {
            outState.putString(OUTCOME, session.outcome?.name)
            outState.putInt(OUTCOME_REASON, session.outcomeReason ?: 0)
            outState.putLong(MEASUREMENT, session.measuredMs)
            outState.putString(ATTEMPT_ID, session.attemptId)
            outState.putLong(STARTED_AT, session.startedAtMs)
            outState.putLong(ACTIVE_TIME, session.activeDurationMs(SystemClock.elapsedRealtime()))
            outState.putInt(PAUSE_COUNT, session.pauseCount)
            outState.putString(SCORE, session.score?.encode())
        }
    }

    @Suppress("DEPRECATION", "OVERRIDE_DEPRECATION")
    override fun onBackPressed() = endAttempt()

    private fun readiness(gateway: VehicleClient, sample: VehicleSnapshot?) =
        preparationStatus(session.exercise, gateway.connection.value, gateway.hello.value, sample, hasReceivedData = true)

    private fun arm(now: Long) {
        session.arm()
        nextCueAt = now + cueDelay()
    }

    private fun cueDelay(): Long = if (session.exercise == Exercise.BRAKE_REACTION) {
        Random.nextLong(CUE_DELAY_MIN_MS, CUE_DELAY_MAX_MS + 1)
    } else 0

    private fun evaluate(packet: VehicleSnapshot? = null) {
        val gateway = client ?: return
        if (isFinishing || session.phase == PracticePhase.FINISHED) return
        val now = SystemClock.elapsedRealtime()
        val sample = gateway.latest()
        val status = readiness(gateway, sample)
        val blocker = status.blocker
        val needsInitialPosition = blocker == R.string.prep_release_brake || blocker == R.string.prep_release_accel
        val sourceChanged = status.source in otherSources
        when {
            sourceChanged -> session.finish(PracticeOutcome.INTERRUPTED, reason = R.string.result_source_changed, now = now)
            session.phase == PracticePhase.CONNECTING -> {
                if (blocker == null) arm(now)
                else if (sample != null || now - enteredAt >= 1_500L) session.pause(blocker, now)
            }
            session.phase == PracticePhase.AWAIT_CUE -> {
                if (needsInitialPosition) {
                    nextCueAt = now + cueDelay()
                    cueGeneration++
                    cuePending = false
                    session.falseStart(now)
                } else if (blocker != null) {
                    session.pause(blocker, now)
                }
            }
            session.phase == PracticePhase.BETWEEN -> {
                // The brake is still down from the last answer, so it has to come up before the next wait starts.
                if (blocker != null && !needsInitialPosition) session.pause(blocker, now)
                else if (blocker == null && session.readyForNextCue(now)) arm(now)
            }
            session.phase == PracticePhase.RUNNING -> {
                if (sample != null && canMeasure(blocker)) {
                    if (packet != null && !session.hasProcessed(packet)) {
                        val packetStatus = readiness(gateway, packet)
                        if (packetStatus.source in otherSources) {
                            session.finish(
                                PracticeOutcome.INTERRUPTED, reason = R.string.result_source_changed,
                                now = packet.receivedAtMs,
                            )
                        } else if (canMeasure(packetStatus.blocker)) {
                            session.accept(packet)
                        } else {
                            session.pause(packetStatus.blocker ?: R.string.source_stale, packet.receivedAtMs)
                        }
                    }
                    if (session.hasProcessed(sample)) session.tick(now)
                } else {
                    session.pause(blocker ?: R.string.source_stale, now)
                }
            }
            else -> Unit
        }
        if (session.phase == PracticePhase.FINISHED) {
            showResult()
            return
        }
        val showCue = session.phase == PracticePhase.AWAIT_CUE && blocker == null && now >= nextCueAt
        render(now, sample, status, showCue)
        if (showCue && !cuePending) confirmCueAfterDraw()
    }

    private fun canMeasure(blocker: Int?) =
        blocker == null || blocker == R.string.prep_release_brake ||
            blocker == R.string.prep_release_accel || blocker == R.string.prep_high_rpm

    private fun confirmCueAfterDraw() {
        cuePending = true
        val generation = ++cueGeneration
        cue.viewTreeObserver.addOnPreDrawListener(object : ViewTreeObserver.OnPreDrawListener {
            override fun onPreDraw(): Boolean {
                cue.viewTreeObserver.removeOnPreDrawListener(this)
                cue.post {
                    if (generation == cueGeneration && session.phase == PracticePhase.AWAIT_CUE) {
                        cuePending = false
                        val gateway = client ?: return@post
                        val baseline = gateway.latest()
                        if (baseline != null && readiness(gateway, baseline).blocker == null) {
                            session.cueShown(SystemClock.elapsedRealtime(), baseline)
                        }
                        evaluate()
                    }
                }
                return true
            }
        })
        cue.invalidate()
    }

    private fun render(
        now: Long,
        sample: VehicleSnapshot?,
        status: PreparationStatus,
        showCue: Boolean = false,
    ) {
        val active = session.phase == PracticePhase.RUNNING
        val paused = session.phase == PracticePhase.PAUSED
        val awaiting = session.phase == PracticePhase.AWAIT_CUE && !showCue
        val resumeReady = paused && status.blocker == null
        val waitingForData = status.blocker == R.string.prep_reconnecting || status.blocker == R.string.source_stale
        val reaction = session.exercise == Exercise.BRAKE_REACTION
        val accelerator = session.exercise == Exercise.ACCEL_HOLD
        val accel = sample?.accelPct
        val between = session.phase == PracticePhase.BETWEEN
        val feedback = session.feedback
        val inPosition = active && when (session.exercise) {
            Exercise.BRAKE_HOLD -> sample?.brakeOn == true
            Exercise.ACCEL_HOLD -> accel != null && inAccelBand(accel)
            Exercise.BRAKE_REACTION -> false
        }
        val liveCue = when (session.exercise) {
            Exercise.BRAKE_HOLD -> R.string.practice_cue_hold
            Exercise.BRAKE_REACTION -> R.string.practice_cue_brake
            Exercise.ACCEL_HOLD ->
                if (accel == null || accel < ACCEL_TARGET_MIN) R.string.practice_more_accel else R.string.practice_less_accel
        }
        val headline = when {
            paused -> R.string.practice_paused
            inPosition -> R.string.practice_keep
            active || showCue -> liveCue
            session.phase == PracticePhase.CONNECTING -> R.string.practice_connecting
            between && feedback == ReactionFeedback.IN_TIME -> R.string.practice_in_time
            between && feedback == ReactionFeedback.MISSED -> R.string.practice_too_slow
            between -> R.string.practice_too_early
            else -> R.string.practice_await
        }
        // The reaction cue lights the whole screen so it registers even when the learner isn't reading the text.
        lightCue(reaction && (active || showCue))
        val color = when {
            cueLit -> R.color.ground
            accelerator && (showCue || active && !inPosition) -> if (session.scoring) R.color.scene_stop else R.color.ink
            active || showCue || between && feedback == ReactionFeedback.IN_TIME -> R.color.accent
            paused || between -> R.color.warm
            else -> R.color.ink
        }
        cue.showText(getString(headline))
        val cueColor = getColor(color)
        if (cue.currentTextColor != cueColor) cue.setTextColor(cueColor)

        val metric = when {
            active && session.exercise == Exercise.BRAKE_HOLD -> getString(R.string.result_seconds, tenthsHeld())
            between && feedback == ReactionFeedback.IN_TIME ->
                session.series.triesMs.lastOrNull()?.let { measuredSeconds(session.exercise, it) }
            resumeReady -> getString(R.string.prep_ready)
            paused -> {
                val original = session.pauseReason
                val reason = if (waitingForData && original in recoveryPauseReasons) original else status.blocker
                getString(reason ?: R.string.practice_sample_gap)
            }
            else -> null
        }
        val valueColor = getColor(if (resumeReady) R.color.accent else R.color.ink)
        if (value.currentTextColor != valueColor) value.setTextColor(valueColor)
        value.setTextSize(TypedValue.COMPLEX_UNIT_PX, resources.getDimension(
            if (paused) R.dimen.practice_pause_size else R.dimen.practice_value_size,
        ))
        value.accessibilityLiveRegion = if (paused) View.ACCESSIBILITY_LIVE_REGION_POLITE else View.ACCESSIBILITY_LIVE_REGION_NONE
        value.showText(metric)
        val guidance = when {
            active && accelerator && !session.scoring ->
                getString(R.string.practice_reach_frame) + getString(R.string.separator) + secondsLeft(session.remainingMs(now))
            active && accelerator -> secondsLeft(session.targetMs - session.heldMs)
            active && session.resetHold -> getString(R.string.practice_try_hold_again)
            active && !reaction -> getString(status.pedal)
            resumeReady -> getString(R.string.practice_resume_ready)
            paused && status.blocker == R.string.prep_reconnecting -> getString(R.string.source_reconnecting)
            paused && status.blocker == R.string.prep_link_down -> getString(R.string.practice_check_source)
            paused && waitingForData && session.pauseReason in recoveryPauseReasons -> getString(R.string.source_stale)
            between && status.blocker == R.string.prep_release_brake -> getString(R.string.practice_release_and_wait)
            between && feedback == ReactionFeedback.FALSE_START ->
                getString(R.string.practice_early_limit, REACTION_FALSE_STARTS)
            between && feedback == ReactionFeedback.MISSED -> getString(R.string.practice_watch_screen)
            between -> getString(R.string.practice_next_cue)
            awaiting -> status.blocker?.let(::getString)
            else -> null
        }
        detail.showText(guidance)
        if (reaction) goal?.showText(seriesProgress(session.series))
        // A reaction session counts cues, so its seconds of open cues would mean nothing to the learner.
        elapsed.showText(if (paused && !reaction) getString(R.string.practice_pause_elapsed, seconds(session.pausedActiveMs)) else null)
        progress?.let {
            it.visibility = if (active) View.VISIBLE else View.GONE
            it.max = session.targetMs.toInt()
            it.progress = if (reaction) session.remainingMs(now).toInt() else session.heldMs.toInt()
        }
        renderRoad(sample, paused)
        resume.visibility = if (paused) View.VISIBLE else View.GONE
        resume.isEnabled = resumeReady
    }

    private fun renderRoad(sample: VehicleSnapshot?, paused: Boolean) {
        // Without a reading everything stays where it last was, and the pedals say so.
        val accel = sample?.accelPct
        val braking = sample?.brakeOn
        scene?.let {
            it.running = !paused
            it.alpha = if (paused) 0.3f else 1f
            if (accel != null) it.accel = accel
            if (braking != null) it.braking = braking
        }
        brakePedal?.let {
            it.alpha = if (braking == null) 0.5f else 1f
            if (braking != null) it.isDown = braking
            it.state = getString(
                when (braking) {
                    null -> R.string.pedal_no_data
                    true -> R.string.pedal_pressed
                    false -> R.string.pedal_released
                },
            )
        }
        accelPedal?.let {
            it.alpha = if (accel == null) 0.5f else 1f
            if (accel != null) it.position = accel
            it.state = if (accel == null) getString(R.string.pedal_no_data) else getString(R.string.practice_accel_value, shownPercent(accel))
        }
        timeline?.let {
            it.visibility = if (paused) View.GONE else View.VISIBLE
            it.update(session.heldMs, session.measuredMs)
        }
    }

    private fun lightCue(on: Boolean) {
        if (cueLit == on) return
        cueLit = on
        root.setBackgroundColor(getColor(if (on) R.color.accent else R.color.ground))
        for (view in listOfNotNull(title, goal, end)) {
            if (view.tag == null) view.tag = view.textColors
            view.setTextColor(if (on) ColorStateList.valueOf(getColor(R.color.ground)) else view.tag as ColorStateList)
        }
        progress?.progressTintList = if (on) ColorStateList.valueOf(getColor(R.color.ground)) else null
        progress?.progressBackgroundTintList = if (on) ColorStateList.valueOf(getColor(R.color.cue_track)) else null
    }

    private fun secondsLeft(ms: Long): String = getString(R.string.practice_remaining, ((ms + 999) / 1000).toString())

    private fun tenthsHeld(): String = tenths.format(session.heldMs / 100 / 10.0)

    /** Whole percents that never round a pedal outside the band onto its limit. */
    private fun shownPercent(accel: Double): Int = when {
        accel < ACCEL_TARGET_MIN -> floor(accel).toInt()
        accel > ACCEL_TARGET_MAX -> ceil(accel).toInt()
        else -> accel.roundToInt()
    }

    private fun seconds(ms: Long) = numbers.format(ms / 1000.0)

    private fun TextView.showText(text: String?) {
        visibility = if (text == null) View.GONE else View.VISIBLE
        if (this.text != text) this.text = text.orEmpty()
    }

    private fun endAttempt() {
        if (!::session.isInitialized || isFinishing) return
        session.end(SystemClock.elapsedRealtime())
        showResult()
    }

    private fun showResult() {
        if (isFinishing) return
        val outcome = session.outcome ?: return
        val reason = session.outcomeReason?.let { reasonCode(it) ?: getString(it) }
            ?: reasonCode(session.exercise, outcome, scored = session.score != null)
        val result = PracticeResult(
            session.attemptId, session.exercise, outcome, reason,
            session.measuredMs.takeIf { it > 0 }, session.activeDurationMs(SystemClock.elapsedRealtime()),
            session.pauseCount, session.startedAtMs, System.currentTimeMillis(),
            session.score, intent.getStringExtra(PreparationActivity.EXTRA_LEARNER),
        )
        startActivity(Intent(this, ResultActivity::class.java).putExtra(ResultActivity.EXTRA_RESULT, result.toBundle()))
        finish()
    }

    companion object {
        private const val OUTCOME = "practiceOutcome"
        private const val OUTCOME_REASON = "practiceOutcomeReason"
        private const val MEASUREMENT = "practiceMeasurement"
        private const val ATTEMPT_ID = "practiceAttemptId"
        private const val STARTED_AT = "practiceStartedAt"
        private const val ACTIVE_TIME = "practiceActiveTime"
        private const val PAUSE_COUNT = "practicePauseCount"
        private const val SCORE = "practiceScore"
        private val otherSources = setOf(R.string.source_replay, R.string.source_elm, R.string.source_can)
        private val recoveryPauseReasons = setOf(R.string.practice_background, R.string.practice_sample_gap)
    }
}
