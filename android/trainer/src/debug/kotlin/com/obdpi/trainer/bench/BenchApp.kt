package com.obdpi.trainer.bench

import android.app.Activity
import android.app.Application
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.util.Log
import android.view.KeyEvent
import android.view.Window
import android.widget.FrameLayout
import android.widget.Toast
import com.obdpi.client.VehicleClient
import com.obdpi.trainer.ChooseExerciseActivity
import com.obdpi.trainer.GatewayEndpoint
import com.obdpi.trainer.PracticeActivity
import com.obdpi.trainer.PreparationActivity
import com.obdpi.trainer.R
import com.obdpi.trainer.withDisplaySettings
import java.io.File
import java.util.concurrent.Executors

/** Debug builds only: owns the [TestBench] and puts its controls on the screens that read the car. */
class BenchApp : Application(), Application.ActivityLifecycleCallbacks {
    private val worker = Executors.newSingleThreadExecutor { Thread(it, "trainer-bench") }
    private val main = Handler(Looper.getMainLooper())
    private val prefs by lazy { getSharedPreferences("bench", MODE_PRIVATE) }
    private val bench by lazy { TestBench(File(filesDir, "bench/config/mock.yaml")) }

    // Kept here so the panel shows the same car after moving between screens.
    internal var gear = "N"
        private set
    internal var parkingBrake = true
        private set
    internal var steering = 0
        private set
    internal val enabled get() = prefs.getBoolean(ENABLED, false)

    override fun onCreate() {
        super.onCreate()
        registerActivityLifecycleCallbacks(this)
        if (enabled) startBench()
    }

    internal fun setEnabled(on: Boolean, activity: Activity) {
        prefs.edit().putBoolean(ENABLED, on).apply()
        main.removeCallbacksAndMessages(null)
        if (on) startBench() else {
            GatewayEndpoint.url = VehicleClient.DEFAULT_URL
            worker.execute(bench::stop)
        }
        activity.recreate()
    }

    private fun startBench() {
        GatewayEndpoint.url = "ws://127.0.0.1:${TestBench.PORT}"
        worker.execute {
            try {
                copyAsset("mock.yaml", "config")
                copyAsset("sim_vehicle.dbc", "dbc")
                bench.start()
            } catch (error: Exception) {
                Log.e("TrainerBench", "Could not start the test source", error)
                main.post {
                    val text = withDisplaySettings().getString(R.string.bench_failed, error.message)
                    Toast.makeText(this, text, Toast.LENGTH_LONG).show()
                }
            }
        }
    }

    private fun copyAsset(name: String, folder: String) {
        val target = File(filesDir, "bench/$folder/$name")
        target.parentFile?.mkdirs()
        assets.open(name).use { input -> target.outputStream().use(input::copyTo) }
    }

    internal fun brake(pressed: Boolean) = send("brake_on" to pressed)

    internal fun accelerator(percent: Int) = send("accel_pct" to percent)

    /** Stays where it was put, like the wheel of a parked car. Positive is left. */
    internal fun steer(degrees: Int) {
        steering = degrees
        send("steer_deg" to degrees)
    }

    internal fun shift(to: String) {
        gear = to
        send("gear" to to)
    }

    internal fun pullParkingBrake(pulled: Boolean) {
        parkingBrake = pulled
        send("parking_brake" to pulled)
    }

    /** Drops the connection the way a stopped gateway does, then brings it back. */
    internal fun dropConnection() {
        worker.execute(bench::stop)
        main.postDelayed({ if (enabled) startBench() }, 3_000)
    }

    private fun send(value: Pair<String, Any>) {
        if (enabled) worker.execute { bench.set(value) }
    }

    override fun onActivityStarted(activity: Activity) {
        if (activity !is ChooseExerciseActivity && activity !is PreparationActivity && activity !is PracticeActivity) return
        val content = activity.findViewById<FrameLayout>(android.R.id.content) ?: return
        if (content.childCount == 0 || content.findViewWithTag<BenchPanel>(BenchPanel.TAG) != null) return
        BenchPanel(activity, this).attachTo(content)
        val window = activity.window
        window.callback = PedalKeys(window.callback)
    }

    override fun onActivityPaused(activity: Activity) {
        brake(false)
        accelerator(0)
    }

    override fun onActivityCreated(activity: Activity, savedInstanceState: Bundle?) = Unit
    override fun onActivityResumed(activity: Activity) = Unit
    override fun onActivityStopped(activity: Activity) = Unit
    override fun onActivitySaveInstanceState(activity: Activity, outState: Bundle) = Unit
    override fun onActivityDestroyed(activity: Activity) = Unit

    /** Space is the brake. Holding a digit presses the accelerator to that many tens of percent. */
    private inner class PedalKeys(private val original: Window.Callback) : Window.Callback by original {
        override fun dispatchKeyEvent(event: KeyEvent): Boolean {
            val digit = event.keyCode - KeyEvent.KEYCODE_0
            val brakeKey = event.keyCode == KeyEvent.KEYCODE_SPACE
            if (!enabled || (!brakeKey && digit !in 1..9)) return original.dispatchKeyEvent(event)
            if (event.repeatCount == 0) {
                val down = event.action == KeyEvent.ACTION_DOWN
                if (brakeKey) brake(down) else accelerator(if (down) digit * 10 else 0)
            }
            return true
        }
    }

    private companion object {
        const val ENABLED = "enabled"
    }
}
