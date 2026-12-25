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
import com.obdpi.core.VehicleInfo
import com.obdpi.core.config.AppConfig
import com.obdpi.core.config.ConfigError
import com.obdpi.core.config.ConfigLoader
import com.obdpi.core.vehicle.Vehicles
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import java.util.concurrent.Executors

/**
 * Foreground service chạy [Gateway] liên tục trên Raspberry Pi (Android) — thay cho systemd service của bản Pi OS.
 *
 *  - START (intent `com.obdpi.gateway.START`, extra `profile` = tên file trong obdpi/config, `vehicle` = auto | generic
 *    | id hồ sơ xe, `replay` = đường dẫn log): đồng bộ config/DBC/hồ sơ xe, nạp hồ sơ adapter + ghép hồ sơ xe, ghi đè
 *    MAC Bluetooth đã chọn, mở ws://0.0.0.0:8765, chạy transport.
 *  - Hồ sơ xe "auto": đọc VIN -> hồ sơ khớp khác hồ sơ đang chạy thì chạy lại gateway với hồ sơ đó (nhớ cho lần
 *    sau). Hồ sơ lỗi bị bỏ qua tới lần Start sau. Một APK dùng được cho nhiều hãng xe, không cần build lại.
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
    private var lastVehicle: String = Vehicles.AUTO
    private val badVehicles = mutableSetOf<String>() // hồ sơ xe nạp lỗi trong phiên này (chỉ dùng trên gateway-control)
    private var autoSwitches = 0 // số lần Tự nhận đã chuyển hồ sơ kể từ lần Start (chặn vòng lặp khởi động lại)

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
        val vehicle = intent?.getStringExtra(EXTRA_VEHICLE) ?: prefs.vehicle
        prefs.profile = profile
        prefs.vehicle = vehicle
        prefs.wantRunning = true
        goForeground(getString(R.string.notif_starting, profile))
        acquireWakeLock()
        restarts = 0
        main.removeCallbacksAndMessages(null)
        worker.execute {
            badVehicles.clear() // Start lại = thử lại cả hồ sơ xe từng lỗi (có thể bạn vừa sửa file)
            autoSwitches = 0
            startGateway(profile, replay, vehicle)
        }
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

    private fun startGateway(profile: String, replay: String?, vehicle: String) {
        stopGateway()
        UdsScanHolder.releaseLink() // Vgate chỉ nhận 1 kết nối: màn hình dò DID (nếu còn giữ) phải nhả trước
        lastProfile = profile
        lastReplay = replay
        lastVehicle = vehicle
        try {
            val store = ConfigStore(this)
            store.sync()
            val cfg = loadConfig(store, profile, replay, vehicle)
            applyOverrides(cfg, replay)
            val auto = vehicle == Vehicles.AUTO && replay == null && cfg.transport.type == "elm"
            if (auto && cfg.transport.elm.readVehicleInfo) {
                // Tự nhận: lúc kết nối transport hỏi thêm vân tay của các hồ sơ (chỉ câu được phép theo VIN đọc được)
                cfg.transport.elm.fingerprints = store.vehicleLibrary().fingerprinted()
            }
            val gw = Gateway(cfg, AndroidLinkFactory(applicationContext), platform = "android")
            val vehicleName = Vehicles.profileInfo(cfg)["name"]?.toString()
            gw.extraStatus = {
                mapOf(
                    "android" to linkedMapOf(
                        "profile" to profile,
                        "vehicle_choice" to vehicle,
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
            if (auto) {
                gw.onVehicleInfo = { info ->
                    try {
                        worker.execute { autoSwitch(gw, info) }
                    } catch (_: java.util.concurrent.RejectedExecutionException) { // service đang dừng
                    }
                }
            }
            gw.start()
            gateway = gw
            _status.value = ServiceStatus(
                true, profile, gw.port, null, restarts, System.currentTimeMillis(), cfg.transport.type,
                vehicle = vehicleName, vehicleId = cfg.vehicleId, vehicleChoice = vehicle,
            )
            val what = replay?.substringAfterLast('/') ?: profile
            updateNotification(getString(R.string.notif_running, gw.port, "$what · ${vehicleName ?: "?"}"))
            Log.i(TAG, "Gateway chạy: hồ sơ $profile, xe ${vehicleName ?: "?"} ($vehicle), ws://127.0.0.1:${gw.port}")
        } catch (e: Exception) {
            val msg = if (e is ConfigError) "Lỗi config: ${e.message}" else "${e.javaClass.simpleName}: ${e.message}"
            Log.e(TAG, "Không chạy được gateway ($profile): $msg", e)
            _status.value = ServiceStatus(false, profile, null, msg, restarts, 0, null, vehicleChoice = vehicle)
            updateNotification(msg)
            if (e !is ConfigError) main.post { scheduleRestart(msg) }
        }
    }

    /**
     * Hồ sơ adapter + hồ sơ xe theo lựa chọn [vehicle]:
     *  - xe giả lập: bỏ qua lựa chọn xe (DBC giả lập riêng),
     *  - "generic": chỉ hồ sơ adapter (PID OBD chuẩn),
     *  - "auto": hồ sơ khớp VIN lần trước (nếu hồ sơ adapter có đọc VIN — re_capture tắt đọc VIN nên giữ nguyên để
     *    ghi CAN thô); hồ sơ đó lỗi -> bỏ qua trong phiên này, chạy OBD chung,
     *  - id: đúng hồ sơ đó; lỗi -> báo lỗi (bạn đã chọn tay, cần biết file hỏng).
     */
    private fun loadConfig(store: ConfigStore, profile: String, replay: String?, vehicle: String): AppConfig {
        val baseFile = store.configFile(profile)
        val base = ConfigLoader.load(baseFile)
        if (base.transport.type == "simulator") return base
        val prefs = Prefs(this)
        val lib = store.vehicleLibrary()
        val id = when (vehicle) {
            Vehicles.GENERIC -> ""
            Vehicles.AUTO -> prefs.autoVehicle.takeIf {
                it.isNotEmpty() && it !in badVehicles && (replay != null || base.transport.elm.readVehicleInfo) &&
                    lib.get(it)?.vehicle != null
            } ?: ""
            else -> vehicle
        }
        if (id.isEmpty()) return base
        val file = lib.resolve(id) ?: return base
        return try {
            ConfigLoader.load(baseFile, file)
        } catch (e: ConfigError) {
            if (vehicle != Vehicles.AUTO) throw ConfigError("hồ sơ xe $id — ${e.message}")
            badVehicles += id
            prefs.autoVehicle = ""
            Log.e(TAG, "Hồ sơ xe $id lỗi -> bỏ qua tới lần Start sau, chạy OBD chung: ${e.message}")
            base
        }
    }

    /**
     * Chế độ auto (thread gateway-control): VIN + vân tay vừa đọc khớp hồ sơ xe KHÁC hồ sơ đang chạy -> chạy lại với
     * hồ sơ đó (Vehicles.autoChoice). Không có bằng chứng -> giữ hồ sơ đang chạy. Tối đa [MAX_AUTO_SWITCHES] lần mỗi
     * lần Start, để một ECU lúc trả lời lúc không không làm gateway khởi động lại mãi.
     */
    private fun autoSwitch(gw: Gateway, info: VehicleInfo) {
        if (gateway !== gw) return
        val lib = ConfigStore(this).vehicleLibrary()
        val want = Vehicles.autoChoice(lib, gw.cfg.vehicleId, info.vin, info.fingerprint, badVehicles) ?: return
        if (autoSwitches >= MAX_AUTO_SWITCHES) {
            Log.w(TAG, "Tự nhận đã đổi hồ sơ $autoSwitches lần từ lần Start -> giữ hồ sơ đang chạy (kiểm tra vân tay / chọn tay)")
            return
        }
        autoSwitches++
        val name = if (want.isEmpty()) "OBD chung" else lib.get(want)?.name ?: want
        Log.i(TAG, "VIN ${info.vin?.take(8) ?: "?"}… · vân tay ${info.fingerprint.size} câu -> hồ sơ xe $name: chạy lại gateway")
        Prefs(this).autoVehicle = want
        startGateway(lastProfile ?: return, lastReplay, Vehicles.AUTO)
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
        val vehicle = lastVehicle
        main.postDelayed({ worker.execute { startGateway(profile, replay, vehicle) } }, delayS * 1000)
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
        val vehicle: String? = null, // tên hồ sơ xe đang chạy (hiển thị)
        val vehicleId: String = "", // "" = không ghép hồ sơ xe
        val vehicleChoice: String = Vehicles.AUTO,
    )

    companion object {
        private const val TAG = "service"
        const val ACTION_START = "com.obdpi.gateway.START"
        const val ACTION_STOP = "com.obdpi.gateway.STOP"
        const val EXTRA_PROFILE = "profile"
        const val EXTRA_REPLAY = "replay"
        const val EXTRA_VEHICLE = "vehicle"
        private const val MAX_AUTO_SWITCHES = 3
        private const val NOTIFICATION_ID = 1

        private val _status = MutableStateFlow(ServiceStatus())

        /** Trạng thái service (cùng process) — màn hình chẩn đoán theo dõi. */
        val status: StateFlow<ServiceStatus> = _status.asStateFlow()

        fun start(context: Context, profile: String? = null, replay: String? = null, vehicle: String? = null) {
            val i = Intent(context, GatewayService::class.java).setAction(ACTION_START)
            profile?.let { i.putExtra(EXTRA_PROFILE, it) }
            vehicle?.let { i.putExtra(EXTRA_VEHICLE, it) }
            replay?.let { i.putExtra(EXTRA_REPLAY, it) }
            context.startForegroundService(i)
        }

        fun stop(context: Context) {
            context.startService(Intent(context, GatewayService::class.java).setAction(ACTION_STOP))
        }
    }
}
