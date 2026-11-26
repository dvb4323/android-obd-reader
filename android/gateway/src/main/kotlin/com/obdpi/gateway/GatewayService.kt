package com.obdpi.gateway

import android.app.Notification
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.Build
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.os.PowerManager
import com.obdpi.core.Gateway
import com.obdpi.core.Log
import com.obdpi.core.config.AppConfig
import com.obdpi.core.config.ConfigError
import com.obdpi.core.config.ConfigLoader
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import java.util.concurrent.Executors

/**
 * Foreground service chạy [Gateway] liên tục trên Raspberry Pi (Android) — thay cho systemd service của bản Pi OS.
 *
 *  - START (intent `com.obdpi.gateway.START`, extra `profile` = tên file trong obdpi/config, `replay` = đường dẫn log):
 *    đồng bộ config/DBC, nạp hồ sơ, ghi đè MAC Bluetooth đã chọn, mở ws://0.0.0.0:8765, chạy transport.
 *  - Transport chết vì lỗi không lường trước -> tự khởi động lại gateway (backoff 2 -> 30 s), giống Restart=always.
 *  - Lỗi config -> KHÔNG lặp lại (sửa config rồi Start lại); lỗi khác (cổng bận...) -> thử lại.
 *  - START_STICKY + BootReceiver: hệ thống tự chạy lại service sau khi bị kill / khởi động máy.
 */
class GatewayService : Service() {
    private val worker = Executors.newSingleThreadExecutor { r -> Thread(r, "gateway-control") }
    private val main = Handler(Looper.getMainLooper())
    private var gateway: Gateway? = null
    private var wakeLock: PowerManager.WakeLock? = null
    private var restarts = 0
    private var lastProfile: String? = null
    private var lastReplay: String? = null

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        val prefs = Prefs(this)
        if (intent?.action == ACTION_STOP) {
            prefs.wantRunning = false
            main.removeCallbacksAndMessages(null)
            worker.execute { stopGateway() }
            stopForeground(STOP_FOREGROUND_REMOVE)
            stopSelf()
            return START_NOT_STICKY
        }
        val profile = intent?.getStringExtra(EXTRA_PROFILE) ?: prefs.profile
        val replay = intent?.getStringExtra(EXTRA_REPLAY)
        prefs.profile = profile
        prefs.wantRunning = true
        goForeground(getString(R.string.notif_starting, profile))
        acquireWakeLock()
        restarts = 0
        main.removeCallbacksAndMessages(null)
        worker.execute { startGateway(profile, replay) }
        return START_STICKY
    }

    override fun onDestroy() {
        main.removeCallbacksAndMessages(null)
        worker.execute { stopGateway() }
        worker.shutdown()
        wakeLock?.let { if (it.isHeld) it.release() }
        _status.value = _status.value.copy(running = false)
        super.onDestroy()
    }

    // ------------------------------------------------------------------ gateway lifecycle (thread gateway-control)

    private fun startGateway(profile: String, replay: String?) {
        stopGateway()
        lastProfile = profile
        lastReplay = replay
        try {
            val store = ConfigStore(this)
            store.sync()
            val cfg = ConfigLoader.load(store.configFile(profile))
            applyOverrides(cfg, replay)
            val gw = Gateway(cfg, AndroidLinkFactory(applicationContext), platform = "android")
            gw.extraStatus = {
                mapOf(
                    "android" to linkedMapOf(
                        "profile" to profile,
                        "replay" to replay,
                        "bluetooth_device" to Prefs(this).deviceName,
                        "service_restarts" to restarts,
                        "sdk" to Build.VERSION.SDK_INT,
                        "device" to "${Build.MANUFACTURER} ${Build.MODEL}",
                        "work_dir" to store.root.path,
                    ),
                )
            }
            gw.onFatal = { e -> main.post { scheduleRestart("transport lỗi: ${e.message}") } }
            gw.start()
            gateway = gw
            _status.value = ServiceStatus(true, profile, gw.port, null, restarts, System.currentTimeMillis(), cfg.transport.type)
            updateNotification(getString(R.string.notif_running, gw.port, replay?.substringAfterLast('/') ?: profile))
            Log.i(TAG, "Gateway chạy: hồ sơ $profile, ws://127.0.0.1:${gw.port}")
        } catch (e: Exception) {
            val msg = if (e is ConfigError) "Lỗi config: ${e.message}" else "${e.javaClass.simpleName}: ${e.message}"
            Log.e(TAG, "Không chạy được gateway ($profile): $msg", e)
            _status.value = ServiceStatus(false, profile, null, msg, restarts, 0, null)
            updateNotification(msg)
            if (e !is ConfigError) main.post { scheduleRestart(msg) }
        }
    }

    /** Lựa chọn trên app ghi đè config: MAC Vgate đã chọn; replay = đổi transport, giữ decoder của hồ sơ. */
    private fun applyOverrides(cfg: AppConfig, replay: String?) {
        val link = cfg.transport.elm.link
        val mac = Prefs(this).mac
        if (cfg.transport.type == "elm" && link.type == "rfcomm" && !mac.isNullOrBlank()) link.mac = mac
        if (replay != null) {
            cfg.transport.type = "replay"
            cfg.transport.replay.path = replay
            cfg.transport.replay.loop = true
        }
        if (cfg.transport.type == "elm" && link.type == "serial") {
            throw ConfigError("transport.elm.link.type=serial chỉ dùng cho bản Python trên PC — trên Android đặt rfcomm")
        }
    }

    private fun stopGateway() {
        val gw = gateway ?: return
        gateway = null
        try {
            gw.stop()
        } catch (e: Exception) {
            Log.w(TAG, "Dừng gateway lỗi: ${e.message}")
        }
        _status.value = _status.value.copy(running = false, port = null)
    }

    private fun scheduleRestart(reason: String) {
        if (!Prefs(this).wantRunning) return
        restarts++
        val delayS = minOf(30L, 1L shl minOf(restarts, 5))
        Log.w(TAG, "Khởi động lại gateway sau ${delayS}s (lần $restarts): $reason")
        _status.value = _status.value.copy(error = reason, restarts = restarts)
        updateNotification(getString(R.string.notif_restarting, delayS, reason))
        val profile = lastProfile ?: Prefs(this).profile
        val replay = lastReplay
        main.postDelayed({ worker.execute { startGateway(profile, replay) } }, delayS * 1000)
    }

    // ------------------------------------------------------------------ notification / wake lock

    private fun buildNotification(text: String): Notification {
        val open = PendingIntent.getActivity(
            this, 0, Intent(this, MainActivity::class.java), PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
        )
        return Notification.Builder(this, GatewayApp.CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_stat_car)
            .setContentTitle(getString(R.string.app_name))
            .setContentText(text)
            .setStyle(Notification.BigTextStyle().bigText(text))
            .setContentIntent(open)
            .setOngoing(true)
            .build()
    }

    private fun goForeground(text: String) {
        val n = buildNotification(text)
        if (Build.VERSION.SDK_INT >= 29) {
            startForeground(NOTIFICATION_ID, n, ServiceInfo.FOREGROUND_SERVICE_TYPE_CONNECTED_DEVICE)
        } else {
            startForeground(NOTIFICATION_ID, n)
        }
    }

    private fun updateNotification(text: String) {
        main.post {
            try {
                getSystemService(android.app.NotificationManager::class.java).notify(NOTIFICATION_ID, buildNotification(text))
            } catch (_: Exception) {
            }
        }
    }

    private fun acquireWakeLock() {
        if (wakeLock?.isHeld == true) return
        // Giữ CPU chạy khi màn hình tắt (Pi không có pin, nhưng Android vẫn có thể ngủ sâu khi tắt màn hình)
        wakeLock = getSystemService(PowerManager::class.java).newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "obdpi:gateway").apply {
            setReferenceCounted(false)
            acquire()
        }
    }

    data class ServiceStatus(
        val running: Boolean = false,
        val profile: String? = null,
        val port: Int? = null,
        val error: String? = null,
        val restarts: Int = 0,
        val startedAtMs: Long = 0,
        val transport: String? = null,
    )

    companion object {
        private const val TAG = "service"
        const val ACTION_START = "com.obdpi.gateway.START"
        const val ACTION_STOP = "com.obdpi.gateway.STOP"
        const val EXTRA_PROFILE = "profile"
        const val EXTRA_REPLAY = "replay"
        private const val NOTIFICATION_ID = 1

        private val _status = MutableStateFlow(ServiceStatus())

        /** Trạng thái service (cùng process) — màn hình chẩn đoán theo dõi. */
        val status: StateFlow<ServiceStatus> = _status.asStateFlow()

        fun start(context: Context, profile: String? = null, replay: String? = null) {
            val i = Intent(context, GatewayService::class.java).setAction(ACTION_START)
            profile?.let { i.putExtra(EXTRA_PROFILE, it) }
            replay?.let { i.putExtra(EXTRA_REPLAY, it) }
            context.startForegroundService(i)
        }

        fun stop(context: Context) {
            context.startService(Intent(context, GatewayService::class.java).setAction(ACTION_STOP))
        }
    }
}
