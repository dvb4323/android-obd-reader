package com.obdpi.gateway

import android.Manifest
import android.annotation.SuppressLint
import android.app.Activity
import android.app.AlertDialog
import android.bluetooth.BluetoothManager
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build
import android.os.Bundle
import android.provider.OpenableColumns
import android.view.View
import android.widget.AdapterView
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
import com.obdpi.core.vehicle.VehicleProfile
import com.obdpi.core.vehicle.Vehicles
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.MainScope
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull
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
    private var lastVehicle: JsonObject? = null // get_vehicle_info: VIN, protocol, hồ sơ xe — để điền hồ sơ xe mới
    private var profiles: List<String> = emptyList()
    private var vehicleIds: List<String> = emptyList() // song song với spVehicle: auto, generic, id...
    private var vehicleProfiles: Map<String, VehicleProfile> = emptyMap()
    private var simulatorBase = false

    private lateinit var spProfile: Spinner
    private lateinit var spVehicle: Spinner
    private lateinit var tvVehicle: TextView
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
        spVehicle = findViewById(R.id.spVehicle)
        tvVehicle = findViewById(R.id.tvVehicle)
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
                GatewayService.start(this, it, vehicle = selectedVehicle())
            }
        }
        findViewById<Button>(R.id.btnImport).setOnClickListener { pickImport() }
        val onPick = object : AdapterView.OnItemSelectedListener {
            override fun onItemSelected(parent: AdapterView<*>?, view: View?, position: Int, id: Long) = updateVehicleText()
            override fun onNothingSelected(parent: AdapterView<*>?) = Unit
        }
        spVehicle.onItemSelectedListener = onPick
        spProfile.onItemSelectedListener = onPick
        findViewById<Button>(R.id.btnStop).setOnClickListener { GatewayService.stop(this) }
        findViewById<Button>(R.id.btnReplay).setOnClickListener { pickReplay() }
        findViewById<Button>(R.id.btnUds).setOnClickListener { startActivity(Intent(this, UdsScanActivity::class.java)) }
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
        if (profiles.isNotEmpty()) refreshProfiles() // quay lại từ màn hình dò DID: có thể vừa lưu hồ sơ xe mới
    }

    override fun onDestroy() {
        client?.close()
        scope.cancel()
        super.onDestroy()
    }

    // ------------------------------------------------------------------ cài đặt

    private fun refreshProfiles(selectVehicle: String? = null) {
        scope.launch {
            val (list, vehicles) = withContext(Dispatchers.IO) {
                store.sync()
                store.profiles() to store.vehicles()
            }
            val keepProfile = selectedProfile() ?: prefs.profile
            profiles = list
            spProfile.adapter = ArrayAdapter(this@MainActivity, android.R.layout.simple_spinner_dropdown_item, list)
            list.indexOf(keepProfile).takeIf { it >= 0 }?.let { spProfile.setSelection(it) }

            val keepVehicle = selectVehicle ?: selectedVehicle() ?: prefs.vehicle
            vehicleProfiles = vehicles.associateBy { it.id }
            vehicleIds = listOf(Vehicles.AUTO, Vehicles.GENERIC) + vehicles.map { it.id }
            val labels = listOf(getString(R.string.vehicle_auto), getString(R.string.vehicle_generic)) +
                vehicles.map { if (it.vehicle == null) "⚠ ${it.id} (lỗi)" else it.name }
            spVehicle.adapter = ArrayAdapter(this@MainActivity, android.R.layout.simple_spinner_dropdown_item, labels)
            spVehicle.setSelection(vehicleIds.indexOf(keepVehicle).coerceAtLeast(0))
            updateVehicleText()
        }
    }

    private fun selectedProfile(): String? = profiles.getOrNull(spProfile.selectedItemPosition)

    private fun selectedVehicle(): String? = vehicleIds.getOrNull(spVehicle.selectedItemPosition)

    /** Mô tả lựa chọn xe: luật tự nhận, ghi chú, hoặc lỗi của file. */
    private fun updateVehicleText() {
        val profile = selectedProfile()
        scope.launch {
            simulatorBase = profile != null && withContext(Dispatchers.IO) {
                try {
                    com.obdpi.core.config.ConfigLoader.load(store.configFile(profile)).transport.type == "simulator"
                } catch (_: Exception) {
                    false
                }
            }
            val id = selectedVehicle()
            tvVehicle.text = when {
                simulatorBase -> getString(R.string.vehicle_sim_hint)
                id == Vehicles.AUTO -> getString(R.string.vehicle_auto_hint, vehicleProfiles.values.count { it.vehicle != null }) +
                    (prefs.autoVehicle.takeIf { it.isNotEmpty() }?.let { "\nLần trước nhận: ${vehicleProfiles[it]?.name ?: it}" } ?: "")
                id == Vehicles.GENERIC || id == null -> getString(R.string.vehicle_generic_hint)
                else -> vehicleProfiles[id]?.let { p ->
                    p.describe() + (p.vehicle?.notes?.takeIf { it.isNotEmpty() }?.let { "\n$it" } ?: "")
                } ?: id
            }
        }
    }

    // ------------------------------------------------------------------ nhập hồ sơ xe / DBC (USB, Download...)

    private fun pickImport() {
        val i = Intent(Intent.ACTION_OPEN_DOCUMENT).addCategory(Intent.CATEGORY_OPENABLE).setType("*/*")
        try {
            @Suppress("DEPRECATION")
            startActivityForResult(i, REQ_IMPORT)
        } catch (_: Exception) {
            toast("Máy không có trình chọn file. Dùng: adb push xe.yaml ${store.vehiclesDir}/")
        }
    }

    @Deprecated("Activity thường (không AndroidX) vẫn dùng onActivityResult")
    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        @Suppress("DEPRECATION")
        super.onActivityResult(requestCode, resultCode, data)
        val uri = data?.data
        if (requestCode != REQ_IMPORT || resultCode != RESULT_OK || uri == null) return
        scope.launch {
            val result = withContext(Dispatchers.IO) {
                try {
                    val name = contentResolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)?.use { c ->
                        if (c.moveToFirst()) c.getString(0) else null
                    } ?: uri.lastPathSegment ?: "xe.yaml"
                    val bytes = contentResolver.openInputStream(uri)?.use { it.readBytes() } ?: error("không mở được file")
                    Result.success(store.importFile(name, bytes))
                } catch (e: Exception) {
                    Result.failure(e)
                }
            }
            result.onSuccess { f ->
                toast("Đã nhập ${f.name}")
                refreshProfiles(selectVehicle = if (f.parentFile == store.vehiclesDir) f.nameWithoutExtension else null)
            }.onFailure { e -> toast("Không nhập được: ${e.message}") }
        }
    }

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
                GatewayService.start(this, profile, replay = logs[i].absolutePath, vehicle = selectedVehicle())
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
            lastVehicle = null
        }
        simRow.visibility = if (s.running && s.transport == "simulator") View.VISIBLE else View.GONE
        tvService.text = buildString {
            append(if (s.running) "Gateway: ĐANG CHẠY" else "Gateway: đã dừng")
            s.profile?.let { append(" · hồ sơ $it") }
            if (s.running && s.vehicle != null) {
                append("\nXe: ${s.vehicle}")
                if (s.vehicleChoice == Vehicles.AUTO && s.transport == "elm") append(" (tự nhận: VIN + vân tay)")
            }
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
            if (c != null && tick % 10 == 0) {
                val r = c.request("get_vehicle_info", timeoutMs = 1000)
                if (r.ok) lastVehicle = r.raw["vehicle"] as? JsonObject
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
            lastVehicle?.let { v ->
                fun str(o: JsonObject?, k: String) = (o?.get(k) as? JsonPrimitive)?.contentOrNull
                val profile = str(v["profile"] as? JsonObject, "name")
                append("Xe đọc được: VIN ${str(v, "vin") ?: "chưa đọc"} · protocol ${str(v, "protocol") ?: "?"}" +
                    (profile?.let { " · hồ sơ $it" } ?: "") + "\n")
                // Chẩn đoán: xe hỗ trợ PID nào (thiếu 5A -> ga lấy từ 49; thiếu cả hai -> "Ga —")
                val pids = (v["supported_pids"] as? JsonArray)?.mapNotNull { (it as? JsonPrimitive)?.contentOrNull }
                if (!pids.isNullOrEmpty()) append("PID xe hỗ trợ (${pids.size}): ${pids.joinToString(" ")}\n")
            }
            st?.let { append("fps ${it["fps"]} · frame ${it["frames"]} · client ${it["clients"]} · lỗi decode ${(it["decoder"] as? JsonObject)?.get("decode_errors")}\n") }
            (st?.get("transport") as? JsonObject)?.let { t ->
                fun n(k: String) = (t[k] as? JsonPrimitive)?.contentOrNull ?: "0"
                if ((t["kind"] as? JsonPrimitive)?.contentOrNull == "elm") {
                    // buffer_full tăng mãi = adapter không lọc kịp CAN (Vgate không có lệnh lọc STN)
                    append("ELM ${n("active_mode")} · poll ok ${n("poll_ok")}/lỗi ${n("poll_fail")} · vòng ${n("round_ms")} ms" +
                        " · BUFFER FULL ${n("buffer_full")} · monitor dừng ${n("monitor_restarts")}\n")
                }
            }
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

    companion object {
        private const val REQ_IMPORT = 7
    }
}
