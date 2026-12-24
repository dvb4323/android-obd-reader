package com.obdpi.trainer

import android.content.Intent
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.util.TypedValue
import android.view.View
import android.view.ViewTreeObserver
import android.widget.Button
import android.widget.ImageView
import android.widget.TextView
import com.obdpi.client.VehicleClient
import com.obdpi.client.VehicleSnapshot
import java.util.UUID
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
    private lateinit var pauseIcon: ImageView
    private lateinit var resume: Button
    private lateinit var scene: RoadSceneView
    private lateinit var brakePedal: BrakePedalView
    private lateinit var accelPedal: AcceleratorPedalView
    private lateinit var wheel: SteeringWheelView
    private lateinit var timeline: BandTimelineView
    private lateinit var marks: MilestonesView
    private var sounds: HoldSounds? = null
    private var releasedEarly = false
    private var shownSeries: ReactionSeries? = null
    private var shownSteps = -1
    private val handler = Handler(Looper.getMainLooper())
    private var client: VehicleClient? = null
    private var samples: Job? = null
    private var enteredAt = 0L
    private var nextCueAt = 0L
    private var cuePending = false
    private var cueGeneration = 0
    private var cueLit = false

    private val leave = Runnable { showResult() }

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
            source = savedInstanceState?.getString(SOURCE),
        )
        savedInstanceState?.getStringArrayList(CONFIRMED)?.let(session.confirmed::addAll)
        if (retained == null && savedInstanceState != null) {
            val savedOutcome = PracticeOutcome.entries.find { it.name == savedInstanceState.getString(OUTCOME) }
            session.finish(
                savedOutcome ?: PracticeOutcome.INTERRUPTED, savedInstanceState.getLong(MEASUREMENT),
                savedInstanceState.getInt(OUTCOME_REASON).takeIf { it != 0 },
            )
        }

        setContentView(R.layout.practice_road)
        root = findViewById(R.id.practice_root)
        title = findViewById(R.id.practice_title)
        title.setText(exercise.title)
        cue = findViewById(R.id.practice_cue)
        value = findViewById(R.id.practice_value)
        detail = findViewById(R.id.practice_detail)
        pauseIcon = findViewById(R.id.practice_pause_icon)
        scene = findViewById(R.id.practice_scene)
        scene.exercise = exercise
        // The steering instructions are long enough to run across it.
        scene.showsSun = exercise != Exercise.STEERING
        brakePedal = findViewById(R.id.practice_brake)
        clearAutomotiveBack(brakePedal)
        accelPedal = findViewById(R.id.practice_accel)
        accelPedal.showsBand = exercise == Exercise.ACCEL_HOLD
        wheel = findViewById(R.id.practice_wheel)
        showControls(exercise, brakePedal, accelPedal, wheel)
        timeline = findViewById(R.id.practice_timeline)
        marks = findViewById(R.id.practice_marks)
        if (exercise == Exercise.BRAKE_HOLD && displaySettings.sound) sounds = HoldSounds(this)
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
        handler.removeCallbacks(leave)
        samples?.cancel()
        samples = null
        client?.close()
        client = null
        super.onPause()
    }

    override fun onDestroy() {
        sounds?.close()
        super.onDestroy()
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
            outState.putString(SOURCE, session.source)
            outState.putStringArrayList(CONFIRMED, ArrayList(session.confirmed))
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
        val needsInitialPosition = blocker == R.string.prep_release_brake || blocker == R.string.prep_release_accel ||
            blocker == R.string.prep_centre_wheel
        if (session.source == null) session.source = sourceNames.entries.find { it.value == status.source }?.key
        sample?.interlock?.manual?.confirmed?.let(session.confirmed::addAll)
        val sourceChanged = isOtherSource(status)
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
                        if (isOtherSource(packetStatus)) {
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
            if (session.outcome != PracticeOutcome.PASSED && session.series.triesMs.size < REACTION_TRIES) {
                showResult()
                return
            }
            // Leaves the last stripe, second or time on screen for a moment before the result replaces it.
            render(now, sample, status)
            sounds?.heldLongEnough()
            handler.postDelayed(leave, DONE_MS)
            return
        }
        if (session.resetHold && !releasedEarly) sounds?.releasedEarly()
        releasedEarly = session.resetHold
        val showCue = session.phase == PracticePhase.AWAIT_CUE && blocker == null && now >= nextCueAt
        render(now, sample, status, showCue)
        if (showCue && !cuePending) confirmCueAfterDraw()
    }

    private fun isOtherSource(status: PreparationStatus) =
        status.source in sourceNames.values && status.source != sourceNames[session.source]

    private fun canMeasure(blocker: Int?) =
        blocker == null || blocker == R.string.prep_release_brake ||
            blocker == R.string.prep_release_accel || blocker == R.string.prep_high_rpm ||
            blocker == R.string.prep_centre_wheel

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
        val finished = session.phase == PracticePhase.FINISHED
        val awaiting = session.phase == PracticePhase.AWAIT_CUE && !showCue
        val resumeReady = paused && status.blocker == null
        val waitingForData = status.blocker == R.string.prep_reconnecting || status.blocker == R.string.source_stale
        val reaction = session.exercise == Exercise.BRAKE_REACTION
        val accelerator = session.exercise == Exercise.ACCEL_HOLD
        val steering = session.exercise == Exercise.STEERING
        val accel = sample?.accelPct
        val steer = sample?.steerDeg
        val steerTarget = STEER_TARGETS.getOrNull(session.steering.stepsMs.size)
        val between = session.phase == PracticePhase.BETWEEN
        val feedback = session.feedback
        val inPosition = active && when (session.exercise) {
            Exercise.BRAKE_HOLD -> sample?.brakeOn == true
            Exercise.ACCEL_HOLD -> accel != null && inAccelBand(accel)
            Exercise.BRAKE_REACTION -> false
            Exercise.STEERING -> steer != null && steerTarget != null && inSteerBand(steerTarget, steer)
        }
        val liveCue = when (session.exercise) {
            Exercise.BRAKE_HOLD -> R.string.practice_cue_hold
            Exercise.BRAKE_REACTION -> R.string.practice_cue_brake
            Exercise.ACCEL_HOLD ->
                if (accel == null || accel < ACCEL_TARGET_MIN) R.string.practice_more_accel else R.string.practice_less_accel
            Exercise.STEERING -> steerCue(steerTarget ?: 0, steer ?: 0.0)
        }
        val reactionMs = session.series.triesMs.lastOrNull().takeIf { between && feedback == ReactionFeedback.IN_TIME }
        val headline = when {
            finished -> R.string.practice_done
            paused -> R.string.practice_paused
            inPosition -> R.string.practice_keep
            active || showCue -> liveCue
            session.phase == PracticePhase.CONNECTING -> R.string.practice_connecting
            between && feedback == ReactionFeedback.MISSED -> R.string.practice_too_slow
            between -> R.string.practice_too_early
            else -> R.string.practice_await
        }
        // The reaction cue floods the whole screen so it registers even when the learner isn't reading the text.
        lightCue(reaction && (active || showCue))
        val color = when {
            cueLit -> R.color.cue_ink
            showCue || active && !inPosition -> if (session.scoring || session.resetHold) R.color.scene_stop else R.color.ink
            active || reactionMs != null || session.outcome == PracticeOutcome.PASSED -> R.color.accent
            paused || between -> R.color.warm
            else -> R.color.ink
        }
        cue.showText(reactionMs?.let { measuredSeconds(session.exercise, it) } ?: getString(headline))
        val cueColor = getColor(color)
        if (cue.currentTextColor != cueColor) cue.setTextColor(cueColor)

        val reason = when {
            resumeReady -> getString(R.string.prep_ready)
            paused -> {
                val original = session.pauseReason
                val shown = if (waitingForData && original in recoveryPauseReasons) original else status.blocker
                getString(shown ?: R.string.practice_sample_gap)
            }
            else -> null
        }
        val readyColor = getColor(if (resumeReady) R.color.accent else R.color.ink)
        if (value.currentTextColor != readyColor) value.setTextColor(readyColor)
        value.showText(reason)
        val guidance = when {
            active && steering -> secondsLeft(session.remainingMs(now))
            active && accelerator && !session.scoring ->
                getString(R.string.practice_reach_frame) + getString(R.string.separator) + secondsLeft(session.remainingMs(now))
            active && (accelerator || inPosition) -> secondsLeft(session.targetMs - session.heldMs)
            active && !reaction && session.remainingMs(now) <= HURRY_MS ->
                getString(R.string.practice_finish_in, wholeSeconds(session.remainingMs(now)))
            active && session.resetHold -> getString(R.string.practice_released_early)
            active && !reaction -> getString(R.string.practice_let_cross)
            resumeReady -> getString(R.string.practice_resume_ready)
            paused && status.blocker == R.string.prep_reconnecting -> getString(R.string.source_reconnecting)
            paused && status.blocker == R.string.prep_confirm -> getString(R.string.practice_confirm_again)
            paused && status.blocker == R.string.prep_link_down -> getString(R.string.practice_check_source)
            paused && waitingForData && session.pauseReason in recoveryPauseReasons -> getString(R.string.source_stale)
            between && status.blocker == R.string.prep_release_brake -> getString(R.string.practice_release_and_wait)
            between && feedback == ReactionFeedback.FALSE_START ->
                getString(R.string.practice_early_limit, REACTION_FALSE_STARTS)
            between && feedback == ReactionFeedback.MISSED -> getString(R.string.practice_watch_screen)
            between -> getString(R.string.practice_next_cue)
            awaiting && reaction -> getString(R.string.practice_foot_ready)
            else -> null
        }
        detail.showText(guidance)
        val picture = if (resumeReady) R.drawable.ic_need_ready else status.blocker?.let(::blockerIcon)
        pauseIcon.visibility = if (!paused) View.GONE else if (picture == null) View.INVISIBLE else View.VISIBLE
        if (paused && picture != null) {
            pauseIcon.setImageResource(picture)
            pauseIcon.setColorFilter(getColor(if (resumeReady) R.color.accent else R.color.warm))
        }
        renderRoad(sample, paused)
        resume.visibility = if (paused) View.VISIBLE else View.GONE
        resume.isEnabled = resumeReady
    }

    private fun renderRoad(sample: VehicleSnapshot?, paused: Boolean) {
        // Without a reading everything stays where it last was, and the pedals say so.
        val accel = sample?.accelPct
        val braking = sample?.brakeOn
        scene.running = !paused
        scene.alpha = if (paused) 0.3f else 1f
        scene.held = (session.heldMs / session.targetMs.toFloat()).coerceAtMost(1f)
        if (accel != null) scene.accel = accel
        if (braking != null) scene.braking = braking

        brakePedal.show(braking)
        accelPedal.show(accel)
        wheel.show(sample?.steerDeg)
        wheel.target = STEER_TARGETS.getOrNull(session.steering.stepsMs.size)

        timeline.visibility = if (paused || session.exercise != Exercise.ACCEL_HOLD) View.GONE else View.VISIBLE
        timeline.pattern = (session.score as? AccelScore)?.pattern.orEmpty()
        marks.visibility = when {
            paused || session.exercise != Exercise.BRAKE_REACTION && session.exercise != Exercise.STEERING -> View.GONE
            cueLit -> View.INVISIBLE
            else -> View.VISIBLE
        }
        if (session.exercise == Exercise.STEERING) {
            if (session.steering.stepsMs.size != shownSteps) showSteps()
        } else if (session.series != shownSeries) showSeries()
    }

    private fun showSteps() {
        shownSteps = session.steering.stepsMs.size
        marks.stones = milestones(session.steering)
        marks.contentDescription = steeringProgress(session.steering)
    }

    private fun showSeries() {
        shownSeries = session.series
        marks.stones = milestones(session.series)
        marks.contentDescription = seriesProgress(session.series)
    }

    private fun lightCue(on: Boolean) {
        if (cueLit == on) return
        cueLit = on
        root.setBackgroundColor(getColor(if (on) R.color.cue else R.color.ground))
        scene.visibility = if (on) View.INVISIBLE else View.VISIBLE
        title.setTextColor(getColor(if (on) R.color.cue_ink else R.color.ink))
        cue.setTextSize(TypedValue.COMPLEX_UNIT_PX, resources.getDimension(R.dimen.road_cue_size) * if (on) 1.4f else 1f)
    }

    private fun secondsLeft(ms: Long): String = getString(R.string.practice_remaining, wholeSeconds(ms))

    private fun wholeSeconds(ms: Long) = ((ms + 999) / 1000).toString()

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
            session.source ?: PracticeResult.UNKNOWN_SOURCE,
            session.score, intent.getStringExtra(PreparationActivity.EXTRA_LEARNER), session.confirmed.toSet(),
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
        private const val SOURCE = "practiceSource"
        private const val CONFIRMED = "practiceConfirmed"
        private const val DONE_MS = 900L
        /** The attempt is about to run out, which matters more than the story on the road. */
        private const val HURRY_MS = 5_000L
        private val recoveryPauseReasons = setOf(R.string.practice_background, R.string.practice_sample_gap)
    }
}
