package com.obdpi.gateway

import android.Manifest
import android.annotation.SuppressLint
import android.app.Activity
import android.app.AlertDialog
import android.bluetooth.BluetoothManager
import android.content.pm.PackageManager
import android.os.Build
import android.os.Bundle
import android.view.View
import android.widget.ArrayAdapter
import android.widget.Button
import android.widget.CheckBox
import android.widget.EditText
import android.widget.Spinner
import android.widget.TextView
import android.widget.Toast
import com.obdpi.client.ConnectionState
import com.obdpi.client.VehicleClient
import com.obdpi.client.VehicleSnapshot
import com.obdpi.core.GATEWAY_VERSION
import com.obdpi.core.Log
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.MainScope
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import java.io.File
import java.util.Locale

/**
 * Màn hình cài đặt + chẩn đoán của gateway (phần của bạn). UI luyện tập là app/màn hình RIÊNG của teammate.
 *
 * Dữ liệu sống lấy qua [VehicleClient] (ws://127.0.0.1:port) — đúng con đường UI teammate dùng, nên màn hình này
 * cũng là ví dụ chạy thật cho cách dùng SDK `:client`.
 */
class MainActivity : Activity() {
    private val scope = MainScope()
    private lateinit var prefs: Prefs
    private lateinit var store: ConfigStore
    private var client: VehicleClient? = null
    private var clientPort: Int? = null
    private var lastStatus: JsonObject? = null
    private var profiles: List<String> = emptyList()

    private lateinit var spProfile: Spinner
    private lateinit var tvDevice: TextView
    private lateinit var tvService: TextView
    private lateinit var tvData: TextView
    private lateinit var tvLog: TextView
    private lateinit var btnPerm: Button
    private lateinit var simRow: View
    private lateinit var etMark: EditText

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_main)
        prefs = Prefs(this)
        store = ConfigStore(this)
        title = "${getString(R.string.app_name)} $GATEWAY_VERSION"

        spProfile = findViewById(R.id.spProfile)
        tvDevice = findViewById(R.id.tvDevice)
        tvService = findViewById(R.id.tvService)
        tvData = findViewById(R.id.tvData)
        tvLog = findViewById(R.id.tvLog)
        btnPerm = findViewById(R.id.btnPerm)
        simRow = findViewById(R.id.simRow)
        etMark = findViewById(R.id.etMark)

        btnPerm.setOnClickListener { requestMissingPermissions() }
        findViewById<Button>(R.id.btnDevice).setOnClickListener { pickDevice() }
        findViewById<Button>(R.id.btnStart).setOnClickListener {
            selectedProfile()?.let {
                prefs.profile = it
                GatewayService.start(this, it)
            }
        }
        findViewById<Button>(R.id.btnStop).setOnClickListener { GatewayService.stop(this) }
        findViewById<Button>(R.id.btnReplay).setOnClickListener { pickReplay() }
        findViewById<CheckBox>(R.id.chkAuto).apply {
            isChecked = prefs.autoStart
            setOnCheckedChangeListener { _, checked -> prefs.autoStart = checked }
        }
        findViewById<Button>(R.id.btnMark).setOnClickListener {
            val label = etMark.text.toString().trim().ifEmpty { "mark" }
            command("mark", mapOf("label" to label))
        }
        bindSim(R.id.simD, mapOf("gear" to "D"))
        bindSim(R.id.simN, mapOf("gear" to "N"))
        bindSim(R.id.simBrake, mapOf("brake_on" to true, "brake_pct" to 50))
        bindSim(R.id.simLeft, mapOf("turn_signal" to "LEFT"))
        bindSim(R.id.simPark, mapOf("parking_brake" to false))
        findViewById<Button>(R.id.simReset).setOnClickListener { command("sim_reset") }

        updateDeviceText()
        refreshProfiles()
        scope.launch { GatewayService.status.collect { onServiceStatus(it) } }
        scope.launch { renderLoop() }
    }

    override fun onResume() {
        super.onResume()
        btnPerm.visibility = if (missingPermissions().isEmpty()) View.GONE else View.VISIBLE
    }

    override fun onDestroy() {
        client?.close()
        scope.cancel()
        super.onDestroy()
    }

    // ------------------------------------------------------------------ cài đặt

    private fun refreshProfiles() {
        scope.launch {
            val list = withContext(Dispatchers.IO) {
                store.sync()
                store.profiles()
            }
            profiles = list
            spProfile.adapter = ArrayAdapter(this@MainActivity, android.R.layout.simple_spinner_dropdown_item, list)
            list.indexOf(prefs.profile).takeIf { it >= 0 }?.let { spProfile.setSelection(it) }
        }
    }

    private fun selectedProfile(): String? = profiles.getOrNull(spProfile.selectedItemPosition)

    private fun missingPermissions(): List<String> = buildList {
        if (Build.VERSION.SDK_INT >= 31) add(Manifest.permission.BLUETOOTH_CONNECT)
        if (Build.VERSION.SDK_INT >= 33) add(Manifest.permission.POST_NOTIFICATIONS)
    }.filter { checkSelfPermission(it) != PackageManager.PERMISSION_GRANTED }

    private fun requestMissingPermissions() {
        val missing = missingPermissions()
        if (missing.isNotEmpty()) requestPermissions(missing.toTypedArray(), 1)
    }

    override fun onRequestPermissionsResult(requestCode: Int, permissions: Array<out String>, grantResults: IntArray) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults)
        btnPerm.visibility = if (missingPermissions().isEmpty()) View.GONE else View.VISIBLE
    }

    @SuppressLint("MissingPermission")
    private fun pickDevice() {
        if (Build.VERSION.SDK_INT >= 31 && checkSelfPermission(Manifest.permission.BLUETOOTH_CONNECT) != PackageManager.PERMISSION_GRANTED) {
            requestMissingPermissions()
            return
        }
        val adapter = getSystemService(BluetoothManager::class.java)?.adapter
        if (adapter == null || !adapter.isEnabled) {
            toast("Bluetooth chưa bật")
            return
        }
        val devices = adapter.bondedDevices.sortedByDescending { d ->
            val n = (d.name ?: "").lowercase(Locale.ROOT)
            listOf("vlink", "vgate", "obd", "elm").any { it in n } // Vgate iCar Pro 2S tên "Android-Vlink"
        }
        if (devices.isEmpty()) {
            toast("Chưa có thiết bị đã ghép đôi. Vào Cài đặt > Bluetooth ghép đôi Vgate (PIN 1234) trước.")
            return
        }
        AlertDialog.Builder(this)
            .setTitle("Chọn adapter OBD (đã ghép đôi)")
            .setItems(devices.map { "${it.name ?: "?"}\n${it.address}" }.toTypedArray()) { _, i ->
                prefs.mac = devices[i].address
                prefs.deviceName = devices[i].name
                updateDeviceText()
            }
            .show()
    }

    private fun updateDeviceText() {
        tvDevice.text = prefs.mac?.let { "Vgate: ${prefs.deviceName ?: "?"} ($it)" } ?: "Vgate: chưa chọn (hồ sơ xe thật cần chọn)"
    }

    private fun pickReplay() {
        val logs = store.logs()
        if (logs.isEmpty()) {
            toast("Chưa có log trong ${store.logsDir}. Ghi log trên xe, hoặc adb push file .log vào đây.")
            return
        }
        AlertDialog.Builder(this)
            .setTitle("Phát lại log (decoder theo hồ sơ đang chọn)")
            .setItems(logs.map { "${it.name} (${it.length() / 1024} KB)" }.toTypedArray()) { _, i ->
                val profile = selectedProfile() ?: return@setItems
                GatewayService.start(this, profile, replay = logs[i].absolutePath)
            }
            .show()
    }

    private fun bindSim(id: Int, params: Map<String, Any?>) {
        findViewById<Button>(id).setOnClickListener { command("sim_set", params) }
    }

    private fun command(cmd: String, params: Map<String, Any?> = emptyMap()) {
        val c = client ?: return toast("Gateway chưa chạy")
        scope.launch {
            val r = c.request(cmd, params)
            if (!r.ok) {
                toast("$cmd: ${r.error}")
            } else if (cmd == "mark") {
                toast("Đã đánh dấu '${params["label"]}' -> ${(r.raw["file"] as? JsonPrimitive)?.content?.let { File(it).name }}")
            }
        }
    }

    // ------------------------------------------------------------------ trạng thái + dữ liệu sống

    private fun onServiceStatus(s: GatewayService.ServiceStatus) {
        val port = if (s.running) s.port else null
        if (port != clientPort) {
            client?.close()
            client = port?.let { VehicleClient("ws://127.0.0.1:$it").start() }
            clientPort = port
            lastStatus = null
        }
        simRow.visibility = if (s.running && s.transport == "simulator") View.VISIBLE else View.GONE
        tvService.text = buildString {
            append(if (s.running) "Gateway: ĐANG CHẠY" else "Gateway: đã dừng")
            s.profile?.let { append(" · hồ sơ $it") }
            port?.let { append("\nUI kết nối: ws://127.0.0.1:$it") }
            if (s.restarts > 0) append(" · tự khởi động lại ${s.restarts} lần")
            s.error?.let { append("\n⚠ $it") }
        }
    }

    private suspend fun renderLoop() {
        var tick = 0
        while (scope.isActive) {
            val c = client
            if (c != null && tick % 5 == 0) {
                val r = c.request("get_status", timeoutMs = 1000)
                if (r.ok) lastStatus = r.raw["status"] as? JsonObject
            }
            tvData.text = render(c?.latest(), c?.connection?.value)
            tvLog.text = Log.recent(14).joinToString("\n")
            tick++
            delay(200)
        }
    }

    private fun render(s: VehicleSnapshot?, conn: ConnectionState?): String {
        if (s == null) return "Chưa có dữ liệu (${conn?.name?.lowercase() ?: "gateway chưa chạy"})"
        fun v(name: String, value: Any?, fmt: (Any) -> String = { it.toString() }): String =
            if (value == null) "—" else fmt(value) + if (s.isValid(name)) "" else " (cũ)"
        fun f1(x: Any) = String.format(Locale.ROOT, "%.1f", x as Double)
        fun yn(on: String, off: String): (Any) -> String = { if (it == true) on else off }
        val st = lastStatus
        val il = s.interlock
        return buildString {
            append("Kết nối xe: ${s.link.state} — ${s.link.detail ?: ""}\n")
            st?.let { append("fps ${it["fps"]} · frame ${it["frames"]} · client ${it["clients"]} · lỗi decode ${(it["decoder"] as? JsonObject)?.get("decode_errors")}\n") }
            append(if (il.ok) "AN TOÀN: ✅ cho phép chạy thử thách" else "AN TOÀN: ⛔ DỪNG — ${il.reasons.joinToString { reasonText(it) }}")
            if (il.warnings.isNotEmpty()) append("  ⚠ ${il.warnings.joinToString()}")
            append("\n\n")
            append("Vô-lăng   ${v("steer_deg", s.steerDeg) { f1(it) + "°" }}   tốc độ lái ${v("steer_rate_dps", s.steerRateDps) { f1(it) + "°/s" }}\n")
            append("Ga        ${v("accel_pct", s.accelPct) { f1(it) + " %" }}   Phanh ${v("brake_on", s.brakeOn, yn("ĐẠP", "nhả"))}" +
                (s.brakePct?.let { " (${f1(it)} %)" } ?: "") + "\n")
            append("Cần số    ${v("gear", s.gear)}   Phanh tay ${v("parking_brake", s.parkingBrake, yn("KÉO", "NHẢ"))}\n")
            append("Vòng tua  ${v("rpm", s.rpm) { String.format(Locale.ROOT, "%.0f rpm", it as Double) }}   Tốc độ ${v("speed_kph", s.speedKph) { f1(it) + " km/h" }}   " +
                "Máy ${if (s.engineRunning == true) "nổ" else if (s.engineRunning == false) "TẮT" else "—"}\n")
            append("Xi-nhan   ${v("turn_signal", s.turnSignal)}   Dây an toàn ${v("seatbelt_on", s.seatbeltOn, yn("cài", "CHƯA"))}   " +
                "Cửa ${v("door_open", s.doorOpen, yn("MỞ", "đóng"))}\n")
            if (s.extra.isNotEmpty()) append("Phụ: ${s.extra.entries.joinToString { "${it.key}=${it.value}" }}\n")
            append("seq ${s.seq}")
        }
    }

    private fun reasonText(r: String): String = when {
        r == "link_down" -> "mất kết nối với xe"
        r == "gear_unknown" -> "chưa xác định cần số"
        r.startsWith("gear_not_allowed:") -> "đang ở số ${r.substringAfter(':')}, hãy về N"
        r == "speed_unknown" -> "chưa đọc được tốc độ"
        r == "vehicle_moving" -> "xe đang chạy"
        r == "rpm_unknown" -> "chưa đọc được vòng tua"
        r == "engine_off" -> "máy chưa nổ"
        r == "parking_brake_unknown" -> "chưa đọc được phanh tay"
        r == "parking_brake_off" -> "hãy kéo phanh tay"
        r == "settling" -> "đang ổn định…"
        else -> r
    }

    private fun toast(msg: String) = Toast.makeText(this, msg, Toast.LENGTH_LONG).show()
}
