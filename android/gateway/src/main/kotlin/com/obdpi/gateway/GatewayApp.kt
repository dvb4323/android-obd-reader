package com.obdpi.gateway

import android.app.Application
import android.app.NotificationChannel
import android.app.NotificationManager
import android.content.Context
import com.obdpi.core.Log
import com.obdpi.core.vehicle.Vehicles

/** Nối log của core vào logcat (`adb logcat -s obdpi`) và tạo kênh thông báo cho foreground service. */
class GatewayApp : Application() {
    override fun onCreate() {
        super.onCreate()
        Log.output = Log.Output { level, tag, message, error ->
            val t = "obdpi"
            val m = "$tag: $message"
            when (level) {
                Log.Level.DEBUG -> android.util.Log.d(t, m, error)
                Log.Level.INFO -> android.util.Log.i(t, m, error)
                Log.Level.WARN -> android.util.Log.w(t, m, error)
                Log.Level.ERROR -> android.util.Log.e(t, m, error)
            }
        }
        val nm = getSystemService(NotificationManager::class.java)
        nm.createNotificationChannel(
            NotificationChannel(CHANNEL_ID, getString(R.string.channel_name), NotificationManager.IMPORTANCE_LOW),
        )
    }

    companion object {
        const val CHANNEL_ID = "gateway"
    }
}

/** Lựa chọn của người dùng trên màn hình chẩn đoán (hồ sơ adapter, hồ sơ xe, thiết bị Bluetooth, tự chạy khi khởi động). */
class Prefs(context: Context) {
    private val sp = context.getSharedPreferences("obdpi", Context.MODE_PRIVATE)

    var profile: String
        get() = sp.getString("profile", DEFAULT_PROFILE) ?: DEFAULT_PROFILE
        set(v) = sp.edit().putString("profile", v).apply()

    /** MAC của Vgate đã chọn — ghi đè transport.elm.link.mac trong config. */
    var mac: String?
        get() = sp.getString("mac", null)
        set(v) = sp.edit().putString("mac", v).apply()

    var deviceName: String?
        get() = sp.getString("device_name", null)
        set(v) = sp.edit().putString("device_name", v).apply()

    /**
     * Hồ sơ xe: "auto" = tự nhận theo VIN (mặc định), "generic" = chỉ PID OBD chuẩn, hoặc id = tên file trong
     * obdpi/vehicles (không đuôi).
     */
    var vehicle: String
        get() = sp.getString("vehicle", Vehicles.AUTO) ?: Vehicles.AUTO
        set(v) = sp.edit().putString("vehicle", v).apply()

    /** Chế độ auto: hồ sơ xe khớp VIN lần gần nhất ("" = không hồ sơ nào khớp) — lần sau Start dùng luôn, khỏi đổi lại. */
    var autoVehicle: String
        get() = sp.getString("auto_vehicle", "") ?: ""
        set(v) = sp.edit().putString("auto_vehicle", v).apply()

    var autoStart: Boolean
        get() = sp.getBoolean("auto_start", false)
        set(v) = sp.edit().putBoolean("auto_start", v).apply()

    /** Service có đang được yêu cầu chạy không (để khởi động lại sau khi cập nhật app / khởi động máy). */
    var wantRunning: Boolean
        get() = sp.getBoolean("want_running", false)
        set(v) = sp.edit().putBoolean("want_running", v).apply()

    companion object {
        const val DEFAULT_PROFILE = "mock.yaml"
    }
}
