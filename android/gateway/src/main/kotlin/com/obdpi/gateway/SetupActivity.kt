package com.obdpi.gateway

import android.Manifest
import android.annotation.SuppressLint
import android.app.Activity
import android.app.AlertDialog
import android.bluetooth.BluetoothAdapter
import android.bluetooth.BluetoothManager
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.SystemClock
import android.provider.Settings
import android.util.TypedValue
import android.view.Gravity
import android.view.View
import android.widget.Button
import android.widget.LinearLayout
import android.widget.TextView
import com.obdpi.client.ConnectionState
import com.obdpi.client.VehicleClient
import com.obdpi.trainer.ChooseExerciseActivity
import kotlinx.coroutines.Job
import kotlinx.coroutines.MainScope
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull
import com.obdpi.trainer.R as TR

/**
 * Màn hình mở đầu của APK tất cả trong một (icon "Nhịp lái"):
 * 1. xin quyền -> 2. tự kết nối xe (bật Bluetooth, tìm Vgate đã ghép đôi, chạy GatewayService) và báo từng bước
 * -> 3. sẵn sàng thì tự vào UI luyện tập (thư viện :trainer).
 *
 * Lỗi thì ở lại đây, nói rõ lỗi gì / sửa thế nào; gateway vẫn tự thử lại ở nền, kết nối được là tự đi tiếp.
 * Trạng thái kết nối đọc qua hợp đồng v1 (get_status) bằng client SDK — đúng như UI luyện tập đọc.
 * Logic quyết định nằm ở [Startup] (test trên PC).
 */
class SetupActivity : Activity() {
    private val scope = MainScope()
    private lateinit var prefs: Prefs
    private lateinit var tvHeadline: TextView
    private lateinit var stepsBox: LinearLayout
    private lateinit var tvHint: TextView
    private lateinit var btnAction: Button
    private lateinit var btnEnter: Button
    private lateinit var btnMode: Button

    private var client: VehicleClient? = null
    private var loop: Job? = null

    private var simulator = false // chỉ trong lần mở này; mở lại app = thử xe thật
    private var chosenProfile: String? = null // hồ sơ màn hình này đã yêu cầu gateway chạy
    private var adoptRunning = false // vừa quay về từ Chẩn đoán: theo hồ sơ đang chạy, không ép lại
    private var askedPermission = false
    private var askedBluetooth = false
    private var permissionDenied = false
    private var advanced = false // đã tự vào luyện tập một lần; quay lại thì để người dùng tự bấm
    private var startRequestedAt = 0L
    private var readySince = 0L

    private var linkState: String? = null
    private var linkDetail: String? = null
    private var vehicleName: String? = null
    private var vin: String? = null
    private var lastView: Startup.View? = null

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_setup)
        prefs = Prefs(this)
        tvHeadline = findViewById(R.id.tvSetupHeadline)
        stepsBox = findViewById(R.id.setupSteps)
        tvHint = findViewById(R.id.tvSetupHint)
        btnAction = findViewById(R.id.btnSetupAction)
        btnEnter = findViewById(R.id.btnSetupEnter)
        btnMode = findViewById(R.id.btnSetupMode)
        savedInstanceState?.let {
            simulator = it.getBoolean(K_SIM)
            chosenProfile = it.getString(K_PROFILE)
            askedPermission = it.getBoolean(K_ASKED_PERM)
            askedBluetooth = it.getBoolean(K_ASKED_BT)
            advanced = it.getBoolean(K_ADVANCED)
        }
        btnAction.setOnClickListener { lastView?.let { v -> perform(v.action) } }
        btnEnter.setOnClickListener { enterTrainer() }
        findViewById<Button>(R.id.btnSetupRetry).setOnClickListener { restartGateway() }
        btnMode.setOnClickListener {
            simulator = !simulator
            restartGateway()
        }
        findViewById<Button>(R.id.btnSetupDiag).setOnClickListener {
            adoptRunning = true
            startActivity(Intent(this, MainActivity::class.java))
        }
    }

    override fun onStart() {
        super.onStart()
        client = VehicleClient(VehicleClient.DEFAULT_URL, clock = SystemClock::elapsedRealtime).start()
        loop = scope.launch { runLoop() }
    }

    override fun onResume() {
        super.onResume()
        promptOnce()
    }

    override fun onStop() {
        loop?.cancel()
        loop = null
        client?.close()
        client = null
        super.onStop()
    }

    override fun onDestroy() {
        scope.cancel()
        super.onDestroy()
    }

    override fun onSaveInstanceState(out: Bundle) {
        super.onSaveInstanceState(out)
        out.putBoolean(K_SIM, simulator)
        out.putString(K_PROFILE, chosenProfile)
        out.putBoolean(K_ASKED_PERM, askedPermission)
        out.putBoolean(K_ASKED_BT, askedBluetooth)
        out.putBoolean(K_ADVANCED, advanced)
    }

    // ------------------------------------------------------------------ vòng cập nhật (main thread)

    private suspend fun runLoop() {
        var lastPoll = 0L
        var lastVinAsk = 0L
        while (true) {
            val c = client ?: return
            val now = SystemClock.elapsedRealtime()
            if (c.connection.value == ConnectionState.CONNECTED) {
                if (now - lastPoll >= POLL_MS) {
                    lastPoll = now
                    val r = c.request("get_status", timeoutMs = 1000)
                    if (r.ok) readStatus(r.obj("status"))
                    if (linkState == "up" && vin == null && now - lastVinAsk >= VIN_ASK_MS) {
                        lastVinAsk = now
                        val v = c.request("get_vehicle_info", timeoutMs = 1000)
                        if (v.ok) vin = str(v.obj("vehicle"), "vin")
                    }
                }
            } else {
                linkState = null
                linkDetail = null
            }
            tick()
            delay(TICK_MS)
        }
    }

    private fun readStatus(st: JsonObject?) {
        val link = st?.get("link") as? JsonObject
        linkState = str(link, "state")
        linkDetail = str(link, "detail")
        vehicleName = str(st?.get("vehicle_profile") as? JsonObject, "name")
    }

    @SuppressLint("MissingPermission") // bondedDevices chỉ gọi khi đã có quyền
    private fun tick() {
        val now = SystemClock.elapsedRealtime()
        val st = GatewayService.status.value
        if (adoptRunning && st.running) {
            adoptRunning = false
            chosenProfile = st.profile
            simulator = st.transport == "simulator"
        }
        val bt = getSystemService(BluetoothManager::class.java)?.adapter
        val btState = when {
            bt == null -> Startup.Bluetooth.NONE
            !bt.isEnabled -> Startup.Bluetooth.OFF
            else -> Startup.Bluetooth.ON
        }
        val hasBtPerm = hasBluetoothPermission()
        val bonded = if (hasBtPerm && btState == Startup.Bluetooth.ON) bondedDevices(bt!!) else emptyList()
        val adapter = if (simulator) null else Startup.pickAdapter(bonded, prefs.mac)
        if (adapter != null && !adapter.mac.equals(prefs.mac, ignoreCase = true)) {
            prefs.mac = adapter.mac // tự chọn Vgate duy nhất đã ghép đôi
            prefs.deviceName = adapter.name
            if (st.running && st.transport == "elm") restartGateway()
        }
        val wanted = wantedProfile()
        if (simulator || (hasBtPerm && btState == Startup.Bluetooth.ON && adapter != null)) ensureGateway(wanted)

        val view = Startup.evaluate(
            Startup.Input(
                simulator = simulator,
                missingBluetoothPermission = !hasBtPerm,
                permissionDenied = permissionDenied,
                bluetooth = btState,
                adapter = adapter,
                bondedCount = bonded.size,
                serviceRunning = st.running,
                serviceError = st.error.takeIf { st.profile == wanted },
                serviceProfile = st.profile,
                wantedProfile = wanted,
                wsConnected = client?.connection?.value == ConnectionState.CONNECTED,
                linkState = linkState,
                linkDetail = linkDetail,
                vehicle = vehicleName,
                vin = vin,
                elapsedMs = if (startRequestedAt == 0L) 0 else now - startRequestedAt,
            ),
        )
        if (view != lastView) render(view)
        if (view.ready) {
            if (readySince == 0L) readySince = now
            if (!advanced && now - readySince >= ENTER_DELAY_MS) enterTrainer()
        } else {
            readySince = 0
        }
    }

    private fun wantedProfile(): String = when {
        simulator -> Startup.SIM_PROFILE
        chosenProfile != null && chosenProfile != Startup.SIM_PROFILE -> chosenProfile!!
        prefs.profile != Startup.SIM_PROFILE -> prefs.profile // hồ sơ adapter xe thật đã chọn ở Chẩn đoán
        else -> Startup.REAL_PROFILE
    }

    /** Chạy gateway với [profile] nếu chưa chạy đúng hồ sơ đó. Đang chạy đúng hồ sơ thì để nó tự thử lại. */
    private fun ensureGateway(profile: String) {
        val st = GatewayService.status.value
        val now = SystemClock.elapsedRealtime()
        if (startRequestedAt != 0L && now - startRequestedAt < START_SETTLE_MS) return // vừa yêu cầu: chờ service
        if (st.profile == profile && (st.running || (st.error != null && chosenProfile == profile))) {
            chosenProfile = profile
            if (startRequestedAt == 0L) startRequestedAt = now
            return
        }
        startGateway(profile)
    }

    private fun startGateway(profile: String) {
        chosenProfile = profile
        startRequestedAt = SystemClock.elapsedRealtime()
        readySince = 0
        linkState = null
        linkDetail = null
        vin = null
        GatewayService.start(this, profile = profile, vehicle = prefs.vehicle)
    }

    /** "Thử lại" / đổi chế độ / đổi Vgate: chạy lại gateway ngay (khi đủ điều kiện), không chờ backoff. */
    private fun restartGateway() {
        startRequestedAt = 0
        chosenProfile = null
        val st = GatewayService.status.value
        val ready = simulator || (hasBluetoothPermission() && getSystemService(BluetoothManager::class.java)?.adapter?.isEnabled == true && prefs.mac != null)
        if (ready) startGateway(wantedProfile()) else if (st.running && simulator != (st.transport == "simulator")) GatewayService.stop(this)
    }

    // ------------------------------------------------------------------ hiển thị

    private fun render(v: Startup.View) {
        lastView = v
        tvHeadline.text = v.headline
        tvHeadline.setTextColor(getColor(if (v.ready) TR.color.accent else if (v.failed) TR.color.warm else TR.color.ink))
        stepsBox.removeAllViews()
        for (s in v.steps) stepsBox.addView(stepRow(s))
        tvHint.text = v.hint ?: ""
        tvHint.visibility = if (v.hint == null) View.GONE else View.VISIBLE
        btnAction.visibility = if (v.action == Startup.Action.NONE) View.GONE else View.VISIBLE
        btnAction.setText(
            when (v.action) {
                Startup.Action.GRANT -> R.string.setup_grant
                Startup.Action.APP_SETTINGS -> R.string.setup_app_settings
                Startup.Action.ENABLE_BLUETOOTH -> R.string.setup_enable_bt
                Startup.Action.PAIR_ADAPTER -> R.string.setup_pair
                Startup.Action.PICK_ADAPTER -> R.string.setup_pick
                Startup.Action.NONE -> R.string.setup_retry
            },
        )
        btnEnter.visibility = if (v.ready) View.VISIBLE else View.GONE
        btnEnter.setText(if (advanced) R.string.setup_enter else R.string.setup_entering)
        btnMode.setText(if (simulator) R.string.setup_use_car else R.string.setup_use_sim)
    }

    private fun stepRow(s: Startup.Step): View {
        val (mark, color) = when (s.state) {
            Startup.StepState.OK -> "✓" to TR.color.accent
            Startup.StepState.FAIL -> "✗" to TR.color.warm
            Startup.StepState.BUSY -> "…" to TR.color.ink
            Startup.StepState.SKIP -> "–" to TR.color.muted
            Startup.StepState.PENDING -> "○" to TR.color.muted
        }
        val row = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(0, dp(6), 0, dp(6))
        }
        row.addView(TextView(this).apply {
            text = mark
            setTextColor(getColor(color))
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 22f)
            gravity = Gravity.CENTER
            layoutParams = LinearLayout.LayoutParams(dp(40), LinearLayout.LayoutParams.WRAP_CONTENT)
        })
        row.addView(TextView(this).apply {
            text = if (s.detail.isEmpty()) s.title else "${s.title}: ${s.detail}"
            setTextColor(getColor(if (s.state == Startup.StepState.PENDING) TR.color.muted else TR.color.ink))
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 18f)
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
        })
        return row
    }

    private fun dp(v: Int) = (v * resources.displayMetrics.density).toInt()

    // ------------------------------------------------------------------ hành động của người dùng

    private fun enterTrainer() {
        advanced = true
        lastView?.let { render(it) }
        startActivity(Intent(this, ChooseExerciseActivity::class.java))
    }

    private fun perform(action: Startup.Action) {
        when (action) {
            Startup.Action.GRANT -> requestPermissions(missingPermissions().toTypedArray(), REQ_PERM)
            Startup.Action.APP_SETTINGS ->
                startActivity(Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, Uri.fromParts("package", packageName, null)))
            Startup.Action.ENABLE_BLUETOOTH -> requestEnableBluetooth()
            Startup.Action.PAIR_ADAPTER -> startActivity(Intent(Settings.ACTION_BLUETOOTH_SETTINGS))
            Startup.Action.PICK_ADAPTER -> pickAdapterDialog()
            Startup.Action.NONE -> restartGateway()
        }
    }

    /** Bước 1 của trình tự: tự hỏi quyền (một lần), rồi tự mời bật Bluetooth (một lần). */
    private fun promptOnce() {
        val missing = missingPermissions()
        if (!askedPermission && missing.isNotEmpty()) {
            askedPermission = true
            requestPermissions(missing.toTypedArray(), REQ_PERM)
            return
        }
        val bt = getSystemService(BluetoothManager::class.java)?.adapter
        if (!simulator && !askedBluetooth && bt != null && !bt.isEnabled && hasBluetoothPermission()) {
            askedBluetooth = true
            requestEnableBluetooth()
        }
    }

    override fun onRequestPermissionsResult(requestCode: Int, permissions: Array<out String>, grantResults: IntArray) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults)
        permissionDenied = Build.VERSION.SDK_INT >= 31 && !hasBluetoothPermission() &&
            !shouldShowRequestPermissionRationale(Manifest.permission.BLUETOOTH_CONNECT)
        if (hasBluetoothPermission()) promptOnce()
    }

    private fun missingPermissions(): List<String> = buildList {
        if (Build.VERSION.SDK_INT >= 31) add(Manifest.permission.BLUETOOTH_CONNECT)
        if (Build.VERSION.SDK_INT >= 33) add(Manifest.permission.POST_NOTIFICATIONS) // không chặn: thiếu chỉ ẩn thông báo
    }.filter { checkSelfPermission(it) != PackageManager.PERMISSION_GRANTED }

    private fun hasBluetoothPermission(): Boolean =
        Build.VERSION.SDK_INT < 31 || checkSelfPermission(Manifest.permission.BLUETOOTH_CONNECT) == PackageManager.PERMISSION_GRANTED

    @SuppressLint("MissingPermission")
    private fun requestEnableBluetooth() {
        try {
            @Suppress("DEPRECATION")
            startActivityForResult(Intent(BluetoothAdapter.ACTION_REQUEST_ENABLE), REQ_BT)
        } catch (_: Exception) { // không có quyền / ROM không hỗ trợ: mở cài đặt Bluetooth
            startActivity(Intent(Settings.ACTION_BLUETOOTH_SETTINGS))
        }
    }

    @SuppressLint("MissingPermission")
    private fun bondedDevices(bt: BluetoothAdapter): List<Startup.Device> = try {
        bt.bondedDevices.map { Startup.Device(it.name, it.address) }
    } catch (_: SecurityException) {
        emptyList()
    }

    private fun pickAdapterDialog() {
        val bt = getSystemService(BluetoothManager::class.java)?.adapter ?: return
        if (!hasBluetoothPermission()) return
        val devices = bondedDevices(bt).sortedByDescending(Startup::looksLikeAdapter)
        if (devices.isEmpty()) {
            startActivity(Intent(Settings.ACTION_BLUETOOTH_SETTINGS))
            return
        }
        AlertDialog.Builder(this)
            .setTitle(R.string.setup_pick_title)
            .setItems(devices.map { "${it.name ?: "?"}\n${it.mac}" }.toTypedArray()) { _, i ->
                prefs.mac = devices[i].mac
                prefs.deviceName = devices[i].name
                restartGateway()
            }
            .show()
    }

    companion object {
        private const val TICK_MS = 300L
        private const val POLL_MS = 1000L
        private const val VIN_ASK_MS = 5000L
        private const val ENTER_DELAY_MS = 1500L // để kịp đọc "Kết nối xe OK" rồi mới vào luyện tập
        private const val START_SETTLE_MS = 5000L
        private const val REQ_PERM = 1
        private const val REQ_BT = 2
        private const val K_SIM = "sim"
        private const val K_PROFILE = "profile"
        private const val K_ASKED_PERM = "asked_perm"
        private const val K_ASKED_BT = "asked_bt"
        private const val K_ADVANCED = "advanced"

        private fun str(o: JsonObject?, k: String): String? = (o?.get(k) as? JsonPrimitive)?.contentOrNull
    }
}
