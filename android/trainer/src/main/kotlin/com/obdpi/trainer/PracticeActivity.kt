package com.obdpi.trainer

import android.app.Activity
import android.content.Intent
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.view.View
import android.view.ViewTreeObserver
import android.widget.Button
import android.widget.ProgressBar
import android.widget.TextView
import com.obdpi.client.VehicleClient
import com.obdpi.client.VehicleSnapshot
import java.text.NumberFormat
import java.util.Locale
import java.util.UUID
import kotlin.random.Random
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch

class PracticeActivity : Activity() {
    private lateinit var session: PracticeSession
    private lateinit var cue: TextView
    private lateinit var value: TextView
    private lateinit var detail: TextView
    private lateinit var elapsed: TextView
    private lateinit var resume: Button
    private lateinit var tracks: View
    private lateinit var progress: ProgressBar
    private lateinit var band: AcceleratorBandView
    private val handler = Handler(Looper.getMainLooper())
    private var client: VehicleClient? = null
    private var samples: Job? = null
    private var enteredAt = 0L
    private var nextCueAt = 0L
    private var cuePending = false
    private var cueGeneration = 0

    private val numbers = NumberFormat.getNumberInstance(Locale.forLanguageTag("vi-VN")).apply {
        maximumFractionDigits = 2
    }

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
        )
        if (retained == null && savedInstanceState != null) {
            val savedOutcome = PracticeOutcome.entries.find { it.name == savedInstanceState.getString(OUTCOME) }
            session.finish(
                savedOutcome ?: PracticeOutcome.INTERRUPTED, savedInstanceState.getLong(MEASUREMENT),
                savedInstanceState.getInt(OUTCOME_REASON).takeIf { it != 0 },
            )
        }

        setContentView(R.layout.practice)
        findViewById<TextView>(R.id.practice_title).setText(exercise.title)
        findViewById<TextView>(R.id.practice_goal).setText(exercise.simulatorGoal)
        cue = findViewById(R.id.practice_cue)
        value = findViewById(R.id.practice_value)
        detail = findViewById(R.id.practice_detail)
        elapsed = findViewById(R.id.practice_pause_elapsed)
        progress = findViewById(R.id.practice_progress)
        tracks = findViewById(R.id.practice_tracks)
        band = findViewById(R.id.practice_band)
        resume = findViewById(R.id.practice_resume)
        findViewById<View>(R.id.practice_end).setOnClickListener { endAttempt() }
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
        val gateway = VehicleClient(clock = SystemClock::elapsedRealtime).start()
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
        Random.nextLong(900, 1501)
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
                } else if (blocker != null) {
                    session.pause(blocker, now)
                }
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
        val resumeReady = paused && status.blocker == null
        val waitingForData = status.blocker == R.string.prep_reconnecting || status.blocker == R.string.source_stale
        val reaction = session.exercise == Exercise.BRAKE_REACTION
        val accelerator = session.exercise == Exercise.ACCEL_HOLD
        val liveCue = when (session.exercise) {
            Exercise.BRAKE_HOLD -> R.string.practice_cue_hold
            Exercise.BRAKE_REACTION -> R.string.practice_cue_brake
            Exercise.ACCEL_HOLD -> R.string.practice_cue_accel
        }
        val headline = when {
            paused -> R.string.practice_paused
            active || showCue -> liveCue
            session.phase == PracticePhase.CONNECTING -> R.string.practice_connecting
            else -> R.string.practice_await
        }
        val color = when {
            active || showCue -> R.color.accent
            paused -> R.color.warm
            else -> R.color.ink
        }
        cue.showText(getString(headline))
        val cueColor = getColor(color)
        if (cue.currentTextColor != cueColor) cue.setTextColor(cueColor)

        val metric = when {
            active && accelerator && sample?.accelPct != null -> getString(R.string.prep_accel_position, numbers.format(sample.accelPct))
            active && reaction -> getString(R.string.practice_remaining, seconds(session.remainingMs(now)))
            active -> getString(status.pedal)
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
        value.setTextSize(if (paused) 20f else 24f)
        value.accessibilityLiveRegion = if (paused) View.ACCESSIBILITY_LIVE_REGION_POLITE else View.ACCESSIBILITY_LIVE_REGION_NONE
        value.showText(metric)
        val guidance = when {
            active && session.resetHold -> getString(R.string.practice_try_hold_again)
            active && !reaction -> getString(R.string.practice_hold_time, seconds(session.heldMs))
            resumeReady -> getString(R.string.practice_resume_ready)
            paused && status.blocker == R.string.prep_reconnecting -> getString(R.string.source_reconnecting)
            paused && status.blocker == R.string.prep_link_down -> getString(R.string.practice_check_source)
            paused && waitingForData && session.pauseReason in recoveryPauseReasons -> getString(R.string.source_stale)
            session.phase == PracticePhase.AWAIT_CUE && !showCue -> status.blocker?.let(::getString)
            else -> null
        }
        detail.showText(guidance)
        elapsed.showText(if (paused) getString(R.string.practice_pause_elapsed, seconds(session.pausedActiveMs)) else null)
        tracks.visibility = if (active) View.VISIBLE else View.GONE
        progress.max = session.targetMs.toInt()
        progress.progress = if (reaction) session.remainingMs(now).toInt() else session.heldMs.toInt()
        band.visibility = if (active && accelerator) View.VISIBLE else View.GONE
        if (active && accelerator) band.position = sample?.accelPct ?: 0.0
        resume.visibility = if (paused) View.VISIBLE else View.GONE
        resume.isEnabled = resumeReady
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
        val reason = session.outcomeReason ?: when (outcome) {
            PracticeOutcome.TIMED_OUT -> R.string.practice_timed_out
            PracticeOutcome.HIGH_RPM -> R.string.prep_high_rpm
            PracticeOutcome.INTERRUPTED -> R.string.practice_interrupted_detail
            else -> null
        }
        val result = PracticeResult(
            session.attemptId, session.exercise, outcome, reason?.let(::getString),
            session.measuredMs.takeIf { it > 0 }, session.activeDurationMs(SystemClock.elapsedRealtime()),
            session.pauseCount, session.startedAtMs, System.currentTimeMillis(),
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
        private val otherSources = setOf(R.string.source_replay, R.string.source_elm, R.string.source_can)
        private val recoveryPauseReasons = setOf(R.string.practice_background, R.string.practice_sample_gap)
    }
}
