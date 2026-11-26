package com.obdpi.gateway

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import com.obdpi.core.Log

/**
 * Raspberry Pi bật nguồn (hoặc vừa cài APK mới) -> tự chạy gateway với hồ sơ đã chọn, nếu bật "Tự chạy khi khởi động".
 * Kết hợp START_STICKY của service = gateway luôn sống mà không cần ai mở app.
 */
class BootReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        val prefs = Prefs(context)
        val boot = intent.action == Intent.ACTION_BOOT_COMPLETED
        val updated = intent.action == Intent.ACTION_MY_PACKAGE_REPLACED
        if ((boot && prefs.autoStart) || (updated && prefs.wantRunning)) {
            Log.i("boot", "${intent.action} -> chạy gateway (${prefs.profile})")
            try {
                GatewayService.start(context, prefs.profile)
            } catch (e: Exception) { // Android có thể từ chối chạy foreground service từ nền
                Log.e("boot", "Không tự chạy được gateway: ${e.message}", e)
            }
        }
    }
}
