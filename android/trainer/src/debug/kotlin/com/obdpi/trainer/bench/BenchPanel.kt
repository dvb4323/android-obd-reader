package com.obdpi.trainer.bench

import android.annotation.SuppressLint
import android.app.Activity
import android.content.res.ColorStateList
import android.view.Gravity
import android.view.MotionEvent
import android.view.View
import android.view.ViewGroup.LayoutParams.MATCH_PARENT
import android.view.ViewGroup.LayoutParams.WRAP_CONTENT
import android.widget.Button
import android.widget.FrameLayout
import android.widget.HorizontalScrollView
import android.widget.LinearLayout
import android.widget.SeekBar
import android.widget.TextView
import com.obdpi.trainer.Exercise
import com.obdpi.trainer.PracticeActivity
import com.obdpi.trainer.PreparationActivity
import com.obdpi.trainer.R
import com.obdpi.trainer.steerText

/** Pedals and car conditions for [TestBench], docked under the screen being tested. */
@SuppressLint("ViewConstructor")
internal class BenchPanel(private val activity: Activity, private val app: BenchApp) : HorizontalScrollView(activity) {
    private val controls = LinearLayout(activity).apply { gravity = Gravity.CENTER_VERTICAL }

    init {
        tag = TAG
        isFillViewport = true
        addView(controls)
        if (app.enabled) showControls() else {
            controls.addView(button(R.string.bench_enable) { app.setEnabled(true, activity) })
        }
    }

    // The accelerator is dragged sideways like this strip scrolls. Without the delay the pedal claims the drag on
    // the first touch, so it also reacts to a press without any movement.
    override fun shouldDelayChildPressedState() = false

    fun attachTo(content: FrameLayout) {
        val screen = content.getChildAt(0)
        val docked = app.enabled
        content.addView(this, FrameLayout.LayoutParams(
            if (docked) MATCH_PARENT else WRAP_CONTENT, WRAP_CONTENT, Gravity.BOTTOM or Gravity.END,
        ))
        // Shrink the screen instead of covering it, so nothing under test is hidden.
        if (docked) addOnLayoutChangeListener { _, _, top, _, bottom, _, _, _, _ ->
            val params = screen.layoutParams as FrameLayout.LayoutParams
            if (params.bottomMargin != bottom - top) {
                params.bottomMargin = bottom - top
                screen.post { screen.layoutParams = params }
            }
        }
    }

    private fun showControls() {
        setBackgroundColor(activity.getColor(R.color.rule))
        // Clear of the floating Back control on Android Automotive.
        controls.setPadding(dp(88), dp(4), dp(8), dp(4))

        // The strip is short on a phone, so it holds what the exercise is practised with.
        if (activity.intent.getStringExtra(PreparationActivity.EXTRA_EXERCISE) == Exercise.STEERING.name) addSteering() else addPedals()

        controls.addView(button(gearText()) {
            app.shift(if (app.gear == "N") "D" else "N")
            (it as Button).setText(gearText())
        })
        controls.addView(button(parkText()) {
            app.pullParkingBrake(!app.parkingBrake)
            (it as Button).setText(parkText())
        })
        controls.addView(button(R.string.bench_drop) { app.dropConnection() })
        if (activity !is PracticeActivity) {
            controls.addView(button(R.string.bench_disable) { app.setEnabled(false, activity) })
        }
    }

    private fun addPedals() {
        controls.addView(brakePedal(), LinearLayout.LayoutParams(dp(170), dp(56)))
        val label = label(activity.getString(R.string.bench_accel, 0))
        controls.addView(acceleratorPedal(label), LinearLayout.LayoutParams(dp(180), dp(56), 1f))
    }

    private fun addSteering() {
        val label = label(activity.steerText(app.steering.toDouble()))
        controls.addView(steeringWheel(label), LinearLayout.LayoutParams(dp(220), dp(56), 1f))
    }

    private fun label(value: String) = TextView(activity).apply {
        setTextColor(activity.getColor(R.color.ink))
        text = value
        controls.addView(this, LinearLayout.LayoutParams(dp(72), WRAP_CONTENT).apply { marginStart = dp(12) })
    }

    // Press and hold on purpose: the exercise is about how long the pedal stays down.
    @SuppressLint("ClickableViewAccessibility")
    private fun brakePedal() = button(R.string.bench_brake) {}.apply {
        backgroundTintList = ColorStateList.valueOf(activity.getColor(R.color.warm))
        setTextColor(activity.getColor(R.color.ground))
        setOnTouchListener { view, event ->
            when (event.actionMasked) {
                MotionEvent.ACTION_DOWN -> {
                    // A finger drifting sideways must not turn into a scroll and release the pedal.
                    view.parent.requestDisallowInterceptTouchEvent(true)
                    view.isPressed = true
                    app.brake(true)
                }
                MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> { view.isPressed = false; app.brake(false) }
            }
            true
        }
    }

    private fun acceleratorPedal(label: TextView) = SeekBar(activity).apply {
        max = 100
        setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
            override fun onProgressChanged(bar: SeekBar, value: Int, fromUser: Boolean) {
                label.text = activity.getString(R.string.bench_accel, value)
                app.accelerator(value)
            }
            override fun onStartTrackingTouch(bar: SeekBar) = Unit
            // The pedal springs back when the foot comes off.
            override fun onStopTrackingTouch(bar: SeekBar) { bar.progress = 0 }
        })
    }

    /** To the left on the slider is to the left on the wheel. */
    private fun steeringWheel(label: TextView) = SeekBar(activity).apply {
        max = 2 * STEER_REACH
        progress = STEER_REACH - app.steering
        contentDescription = activity.getString(R.string.wheel)
        setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
            override fun onProgressChanged(bar: SeekBar, value: Int, fromUser: Boolean) {
                app.steer(STEER_REACH - value)
                label.text = activity.steerText(app.steering.toDouble())
            }
            override fun onStartTrackingTouch(bar: SeekBar) = Unit
            override fun onStopTrackingTouch(bar: SeekBar) = Unit
        })
    }

    private fun gearText() = if (app.gear == "N") R.string.bench_gear_n else R.string.bench_gear_d
    private fun parkText() = if (app.parkingBrake) R.string.bench_park_on else R.string.bench_park_off

    private fun button(label: Int, onClick: (View) -> Unit) = Button(activity).apply {
        setText(label)
        isAllCaps = false
        letterSpacing = 0f
        setPadding(dp(18), 0, dp(18), 0)
        backgroundTintList = ColorStateList.valueOf(activity.getColor(R.color.panel))
        setTextColor(activity.getColor(R.color.ink))
        setOnClickListener(onClick)
    }

    private fun dp(value: Int) = (value * resources.displayMetrics.density).toInt()

    companion object {
        const val TAG = "bench-panel"
        private const val STEER_REACH = 150
    }
}
