package com.obdpi.gateway

import android.Manifest
import android.app.Activity
import android.app.AlertDialog
import android.content.Context
import android.content.pm.PackageManager
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.view.View
import android.view.WindowManager
import android.widget.AdapterView
import android.widget.ArrayAdapter
import android.widget.Button
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.ProgressBar
import android.widget.Spinner
import android.widget.TextView
import android.widget.Toast
import com.obdpi.core.Log
import com.obdpi.core.config.ConfigError
import com.obdpi.core.config.ConfigLoader
import com.obdpi.core.elm.Elm327
import com.obdpi.core.elm.ElmException
import com.obdpi.core.uds.BmwScheme
import com.obdpi.core.uds.ScanStopped
import com.obdpi.core.uds.ToyotaScheme
import com.obdpi.core.uds.Uds
import com.obdpi.core.uds.UdsAnalysis
import com.obdpi.core.uds.UdsProgress
import com.obdpi.core.uds.UdsScanner
import com.obdpi.core.uds.UdsScheme
import com.obdpi.core.uds.UdsSession
import com.obdpi.core.vehicle.Vehicles
import java.io.File
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Màn hình "Dò dữ liệu chẩn đoán" — chạy NGAY TRÊN PI / điện thoại, không cần laptop (bản Python tương đương:
 * `python main.py udsscan --scheme bmw|toyota`).
 *
 * Cần số / phanh / phanh tay / cửa / dây an toàn không có trong OBD-II chuẩn; BMW F/G còn chặn bus thân xe sau gateway,
 * còn Vgate (không lọc STN) nghe CAN là BUFFER FULL. Cách chắc chắn là HỎI từng hộp điều khiển bằng lệnh chẩn đoán
 * chỉ đọc: BMW = UDS 0x22 qua 6F1; Toyota = 0x21 (LID) / 0x22 tới 7E1, 7B0, 7C0… và thân xe sau 750.
 * Danh sách DID/LID không công khai -> màn hình này: (0) chọn hãng, (1) tìm ECU, (2) quét dải DID/LID, (3) chụp giá
 * trị ở từng trạng thái xe, (4) so sánh và gợi ý dòng `poll` cho hồ sơ YAML, (5) lưu thành hồ sơ xe
 * (vehicles/<id>.yaml, tự nhận đúng chiếc xe này theo VIN). Mọi lệnh gửi xe đi qua Elm327.query (whitelist chỉ-đọc).
 *
 * Kết nối Bluetooth, phiên dò và thread làm việc nằm trong [UdsScanHolder] (sống qua lần xoay màn hình / tạo lại
 * Activity). Gateway phải DỪNG trong lúc dò vì nó giữ kết nối Bluetooth với Vgate.
 */
class UdsScanActivity : Activity() {
    private val h = UdsScanHolder
    private val ui = Handler(Looper.getMainLooper())
    private lateinit var prefs: Prefs
    private lateinit var store: ConfigStore

    private lateinit var tvDevice: TextView
    private lateinit var tvSession: TextView
    private lateinit var tvProgress: TextView
    private lateinit var pb: ProgressBar
    private lateinit var spPreset: Spinner
    private lateinit var spScheme: Spinner
    private var presetKey: String? = null // hãng mà danh sách dải quét đang hiển thị ("auto" = chưa biết)
    private lateinit var etLabel: EditText
    private lateinit var tvResult: TextView
    private val busyButtons = mutableListOf<Button>()

    private val render = object : Runnable {
        override fun run() {
            renderState()
            ui.postDelayed(this, 250)
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_uds_scan)
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON) // quét lâu: không để màn hình tắt giữa chừng
        prefs = Prefs(this)
        store = ConfigStore(this)
        title = getString(R.string.uds_title)

        tvDevice = findViewById(R.id.tvUdsDevice)
        tvSession = findViewById(R.id.tvUdsSession)
        tvProgress = findViewById(R.id.tvUdsProgress)
        pb = findViewById(R.id.pbUds)
        spPreset = findViewById(R.id.spUdsPreset)
        spScheme = findViewById(R.id.spUdsScheme)
        etLabel = findViewById(R.id.etUdsLabel)
        tvResult = findViewById(R.id.tvUdsResult)

        spScheme.adapter = ArrayAdapter(this, android.R.layout.simple_spinner_dropdown_item, SCHEMES.map { it?.title ?: AUTO_TITLE })
        spScheme.setSelection(SCHEMES.indexOf(h.currentScheme))
        spScheme.onItemSelectedListener = object : AdapterView.OnItemSelectedListener {
            override fun onItemSelected(parent: AdapterView<*>?, view: View?, position: Int, id: Long) = chooseScheme(SCHEMES[position])
            override fun onNothingSelected(parent: AdapterView<*>?) {}
        }
        syncPresets()

        bind(R.id.btnUdsFind) { needCar { h.submit(applicationContext, prefs.mac) { findEcus() } } }
        bind(R.id.btnUdsPickEcus, busy = false) { pickEcus() }
        bind(R.id.btnUdsScan) {
            val preset = PRESET_KEYS[spPreset.selectedItemPosition]
            needCar { h.submit(applicationContext, prefs.mac) { scanPreset(preset) } }
        }
        bind(R.id.btnUdsStop, busy = false) { h.stop.set(true) }
        bind(R.id.btnUdsResume) { pickSession() }
        bind(R.id.btnUdsSnap) { snap(etLabel.text.toString().trim()) }
        bind(R.id.btnUdsAnalyze) { h.submit(applicationContext, null, needsLink = false) { analyze() } }
        bind(R.id.btnUdsDisconnect) { h.submit(applicationContext, null, needsLink = false) { disconnect() } }
        bind(R.id.btnUdsSaveVehicle) { askVehicleName() }

        val grid = findViewById<LinearLayout>(R.id.llUdsLabels)
        Uds.LABEL_PRESETS.chunked(4).forEach { row ->
            val line = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
            for (label in row) {
                val b = Button(this).apply {
                    text = label
                    isAllCaps = false
                    setOnClickListener { snap(label) }
                }
                busyButtons += b
                line.addView(b, LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f))
            }
            repeat(4 - row.size) { line.addView(android.view.View(this), LinearLayout.LayoutParams(0, 0, 1f)) }
            grid.addView(line)
        }
        tvDevice.text = prefs.mac?.let { "Vgate: ${prefs.deviceName ?: "?"} ($it)" } ?: getString(R.string.uds_no_device)
    }

    override fun onResume() {
        super.onResume()
        ui.post(render)
    }

    override fun onPause() {
        ui.removeCallbacks(render)
        super.onPause()
    }

    override fun onDestroy() {
        // Rời màn hình hẳn: dừng việc đang chạy và trả Bluetooth cho gateway.
        if (isFinishing) {
            h.stop.set(true)
            h.submit(applicationContext, null, needsLink = false) { disconnect() }
        }
        super.onDestroy()
    }

    private fun bind(id: Int, busy: Boolean = true, action: () -> Unit) {
        val b = findViewById<Button>(id)
        b.setOnClickListener { action() }
        if (busy) busyButtons += b
    }

    // ------------------------------------------------------------------ thao tác

    /** Cần xe: đã chọn Vgate, có quyền Bluetooth, gateway đã dừng (nó đang giữ kết nối Bluetooth). */
    private fun needCar(go: () -> Unit) {
        if (prefs.mac.isNullOrBlank()) return toast(getString(R.string.uds_no_device))
        if (Build.VERSION.SDK_INT >= 31 && checkSelfPermission(Manifest.permission.BLUETOOTH_CONNECT) != PackageManager.PERMISSION_GRANTED) {
            return toast("Chưa cấp quyền Bluetooth — quay lại màn hình chính bấm \"Cấp quyền\"")
        }
        if (!GatewayService.status.value.running) return go()
        AlertDialog.Builder(this)
            .setTitle("Gateway đang chạy")
            .setMessage("Gateway đang giữ kết nối Bluetooth với Vgate. Dừng gateway để dò DID?")
            .setPositiveButton("Dừng gateway") { _, _ ->
                GatewayService.stop(this)
                ui.postDelayed(go, 1500) // chờ service đóng socket Bluetooth
            }
            .setNegativeButton("Huỷ", null)
            .show()
    }

    /**
     * Đổi hãng (null = tự nhận theo VIN): chưa có phiên thì chỉ ghi nhớ; đã có phiên hãng khác thì hỏi trước khi bắt
     * đầu phiên mới.
     */
    private fun chooseScheme(sc: UdsScheme?) {
        if (sc === h.currentScheme) return
        if (h.busy) {
            toast("Đang chạy — bấm Dừng trước khi đổi hãng")
            spScheme.setSelection(SCHEMES.indexOf(h.currentScheme))
            return
        }
        if (h.session == null) {
            h.scheme = sc
            syncPresets()
            return
        }
        AlertDialog.Builder(this)
            .setTitle("Đổi hãng xe")
            .setMessage(
                "Phiên đang mở là của ${h.currentScheme?.title ?: AUTO_TITLE}. Đổi sang ${sc?.title ?: AUTO_TITLE} sẽ bắt đầu " +
                    "phiên MỚI (phiên cũ vẫn ở file ${h.file?.name ?: "?"}).",
            )
            .setPositiveButton("Phiên mới") { _, _ -> h.submit(applicationContext, null, needsLink = false) { newSession(sc) } }
            .setNegativeButton("Huỷ") { _, _ -> spScheme.setSelection(SCHEMES.indexOf(h.currentScheme)) }
            .setOnCancelListener { spScheme.setSelection(SCHEMES.indexOf(h.currentScheme)) }
            .show()
    }

    /** Danh sách dải quét theo hãng của phiên (đổi khi mở phiên cũ hoặc đổi hãng). */
    private fun syncPresets() {
        val key = h.currentScheme?.name ?: AUTO_KEY
        if (presetKey == key) return
        presetKey = key
        spPreset.adapter = ArrayAdapter(this, android.R.layout.simple_spinner_dropdown_item, PRESET_TEXT.getValue(key))
        spPreset.setSelection(1)
    }

    private fun askVehicleName() {
        if (h.session?.snapshots.isNullOrEmpty()) return toast("Chưa có ảnh chụp — làm bước 2 và 3 trước")
        val et = EditText(this).apply {
            hint = getString(R.string.uds_save_vehicle_hint)
            setSingleLine()
        }
        AlertDialog.Builder(this)
            .setTitle(R.string.uds_save_vehicle)
            .setMessage("Hồ sơ gồm PID chuẩn + dòng gợi ý tốt nhất của mỗi tín hiệu, tự nhận xe này theo VIN. Kiểm chứng trên xe trước khi dùng cho thử thách.")
            .setView(et)
            .setPositiveButton("Lưu") { _, _ ->
                val name = et.text.toString().trim().ifEmpty { "Xe dò DID" }
                h.submit(applicationContext, null, needsLink = false) { saveVehicle(name) }
            }
            .setNegativeButton("Huỷ", null)
            .show()
    }

    private fun snap(label: String) {
        if (label.isEmpty() || label.any { it.isWhitespace() }) return toast("Nhãn dạng nhom_trangthai, ví dụ gear_P, brake_on")
        if (h.session?.didCount()?.let { it > 0 } != true) return toast("Chưa có DID nào — quét DID trước (bước 2)")
        needCar { h.submit(applicationContext, prefs.mac) { snapshot(label) } }
    }

    private fun pickEcus() {
        val s = h.session ?: return toast("Chưa có ECU — bấm \"1. Tìm ECU\" trước")
        val ecus = s.ecus.keys.sorted()
        if (ecus.isEmpty()) return toast("Chưa có ECU — bấm \"1. Tìm ECU\" trước")
        val sc = s.sch
        val current = h.targets()
        val checked = BooleanArray(ecus.size) { ecus[it] in current }
        AlertDialog.Builder(this)
            .setTitle("ECU sẽ quét DID")
            .setMultiChoiceItems(
                ecus.map { "%s  %s  (%s)".format(sc.ecuLabel(it), sc.hint(it), s.ecus[it]) }.toTypedArray(),
                checked,
            ) { _, i, on -> checked[i] = on }
            .setPositiveButton("OK") { _, _ -> h.selectedEcus = ecus.filterIndexed { i, _ -> checked[i] } }
            .setNeutralButton("Mặc định") { _, _ -> h.selectedEcus = null }
            .show()
    }

    private fun pickSession() {
        val files = (store.logsDir.listFiles { f -> f.isFile && f.name.startsWith("uds_") && f.name.endsWith(".json") } ?: emptyArray())
            .sortedByDescending { it.lastModified() }
        if (files.isEmpty()) return toast("Chưa có phiên dò nào trong ${store.logsDir}")
        AlertDialog.Builder(this)
            .setTitle("Mở phiên dò cũ")
            .setItems(files.map { "${it.name} (${it.length() / 1024} KB)" }.toTypedArray()) { _, i ->
                h.submit(applicationContext, null, needsLink = false) { open(files[i]) }
            }
            .show()
    }

    // ------------------------------------------------------------------ hiển thị

    private fun renderState() {
        val busy = h.busy
        for (b in busyButtons) b.isEnabled = !busy
        spScheme.isEnabled = !busy
        val cur = SCHEMES.indexOf(h.currentScheme)
        if (spScheme.selectedItemPosition != cur) spScheme.setSelection(cur) // mở phiên cũ của hãng khác
        syncPresets()
        val s = h.session
        tvSession.text = buildString {
            append(if (h.connected) "● Đã kết nối Vgate" else "○ Chưa kết nối")
            s?.vin?.let { append(" · VIN $it") }
            append('\n')
            if (s == null) {
                append("Chưa có phiên. Bấm \"1. Tìm ECU\" để bắt đầu phiên mới, hoặc \"Mở phiên cũ\".")
            } else {
                val sc = s.sch
                append("Phiên: ${h.file?.name ?: "?"} · ${h.currentScheme?.title ?: AUTO_TITLE}\n")
                append("ECU (${s.ecus.size}): ${s.ecus.keys.sorted().joinToString(" ") { sc.ecuLabel(it) }}\n")
                append("Quét DID trên: ${h.targets().joinToString(" ") { sc.ecuLabel(it) }}" + if (h.selectedEcus == null) " (mặc định)\n" else "\n")
                append("DID tìm được: ${s.didCount()} · " + s.dids.entries.joinToString(" ") { "${sc.ecuLabel(it.key)}:${it.value.size}" } + "\n")
                val labels = s.snapshots.groupingBy { it.label }.eachCount().toSortedMap()
                append("Ảnh chụp (${s.snapshots.size}): " + labels.entries.joinToString(" ") { "${it.key}×${it.value}" })
            }
        }
        val p = h.progress
        pb.max = maxOf(p.total, 1)
        pb.progress = p.done
        tvProgress.text = if (busy) "${p.stage}: ${p.note}" else h.message
        h.result?.let { if (tvResult.text.toString() != it) tvResult.text = it }
    }

    private fun toast(msg: String) = Toast.makeText(this, msg, Toast.LENGTH_LONG).show()

    companion object {
        private const val AUTO_KEY = UdsScheme.AUTO
        private const val AUTO_TITLE = "Tự nhận theo VIN (Toyota / Lexus, BMW / MINI)"
        private val SCHEMES: List<UdsScheme?> = listOf(null, BmwScheme, ToyotaScheme) // null = tự nhận theo VIN
        private val PRESET_KEYS = listOf("nhanh", "chuan", "day_du")
        private val PRESET_TEXT = mapOf(
            AUTO_KEY to listOf(
                "Nhanh (theo hãng nhận được từ VIN)",
                "Chuẩn (theo hãng nhận được từ VIN)",
                "Đầy đủ (theo hãng — rất lâu)",
            ),
            BmwScheme.name to listOf(
                "Nhanh: D000–DFFF (~3–5 phút/ECU)",
                "Chuẩn: 4000–5FFF + D000–DFFF (~10–15 phút/ECU)",
                "Đầy đủ: 0000–FFFF (~1 giờ/ECU)",
            ),
            ToyotaScheme.name to listOf(
                "Nhanh: LID 2101–21FF (~10–20 giây/ECU)",
                "Chuẩn: LID 2101–21FF (~10–20 giây/ECU)",
                "Đầy đủ: LID 21xx + DID 220000–22FFFF (~1 giờ/ECU)",
            ),
        )
    }
}

/**
 * Trạng thái dò DID — một bản duy nhất trong app, sống độc lập với Activity. Mọi việc chạm vào ELM chạy tuần tự trên
 * MỘT thread ([submit]); Activity chỉ đọc các trường @Volatile để hiển thị.
 */
object UdsScanHolder {
    private const val TAG = "uds"
    private val worker = Executors.newSingleThreadExecutor { r -> Thread(r, "obdpi-uds").apply { isDaemon = true } }
    val stop = AtomicBoolean(false)

    class Progress(val stage: String = "", val done: Int = 0, val total: Int = 1, val note: String = "")

    @Volatile var busy = false
        private set
    @Volatile var progress = Progress()
        private set
    @Volatile var message = "Sẵn sàng. Xe đứng yên, kéo phanh tay, bật khoá điện (ON)."
        private set
    @Volatile var result: String? = null
        private set
    @Volatile var session: UdsSession? = null
        private set
    @Volatile var file: File? = null
        private set
    @Volatile var selectedEcus: List<Int>? = null

    /** Hãng chọn cho phiên MỚI (null = tự nhận theo VIN lúc kết nối); phiên đang mở thì dùng hãng ghi trong phiên. */
    @Volatile var scheme: UdsScheme? = null
    @Volatile private var sessionAuto = false // phiên mới, hãng chờ VIN (đọc lúc kết nối)
    val currentScheme: UdsScheme?
        get() {
            val s = session ?: return scheme
            return if (sessionAuto) null else s.sch
        }

    @Volatile private var link: BluetoothRfcommLink? = null // gán TRƯỚC open() để releaseLink cắt được lúc đang kết nối
    @Volatile private var elm: Elm327? = null
    private var scanner: UdsScanner? = null
    private lateinit var appContext: Context

    val connected: Boolean get() = elm != null

    fun targets(): List<Int> = session?.let { Uds.scanTargets(it, selectedEcus) } ?: emptyList()

    /** Xếp việc vào thread dò. [needsLink] = cần kết nối Vgate (tự kết nối nếu chưa). */
    fun submit(context: Context, mac: String?, needsLink: Boolean = true, job: UdsScanHolder.() -> Unit) {
        appContext = context.applicationContext
        if (busy && needsLink) return
        worker.execute {
            busy = true
            stop.set(false)
            try {
                if (needsLink) connect(mac ?: throw IllegalStateException("Chưa chọn Vgate"))
                job()
            } catch (_: ScanStopped) {
                message = "Đã dừng — kết quả tới lúc dừng đã được lưu."
            } catch (e: Exception) {
                message = "Lỗi: ${e.message ?: e.javaClass.simpleName}"
                Log.e(TAG, message, e)
                if (e is ElmException || e is java.io.IOException) disconnect() // mất kết nối: lần sau kết nối lại từ đầu
            } finally {
                saveQuietly()
                busy = false
            }
        }
    }

    private fun ensureSession(): UdsSession = session ?: UdsSession(scheme = (scheme ?: BmwScheme).name).also {
        sessionAuto = scheme == null
        session = it
        val dir = ConfigStore(appContext).logsDir.apply { mkdirs() }
        file = Uds.newSessionFile(dir)
        result = null
    }

    private fun saveQuietly() {
        val s = session ?: return
        val f = file ?: return
        try {
            s.save(f)
        } catch (e: Exception) {
            Log.w(TAG, "Không lưu được phiên dò ${f.name}: ${e.message}")
        }
    }

    private fun connect(mac: String) {
        if (elm != null) return
        val s = ensureSession()
        progress = Progress("kết nối", 0, 1, "Bluetooth $mac…")
        val l = BluetoothRfcommLink(appContext, mac)
        link = l
        l.open()
        val e = Elm327(l)
        try {
            Uds.prepare(e, s)
        } catch (ex: Exception) {
            e.close()
            throw ex
        }
        if (sessionAuto) {
            val found = UdsScheme.forVin(s.vin)
            if (found == null) {
                e.close()
                session = null // chưa dò gì: bỏ phiên tạm, không ghi file
                file = null
                sessionAuto = false
                throw IllegalStateException(
                    "Không nhận ra hãng từ VIN ${s.vin ?: "(xe không trả lời VIN)"} — chọn Hãng xe = BMW hoặc Toyota rồi thử lại",
                )
            }
            s.scheme = found.name
            sessionAuto = false
            Log.i(TAG, "VIN ${s.vin} -> ${found.title}")
        }
        link = l
        elm = e
        scanner = UdsScanner(
            e, header = s.header, multiFrame = s.multiFrame, shouldStop = { stop.get() }, scheme = s.sch,
            progress = UdsProgress { stage, done, total, note -> progress = Progress(stage, done, total, note) },
        )
        message = "Đã kết nối: ${s.adapter["elm"] ?: "?"} · protocol ${e.protocolNum ?: "?"}"
        Log.i(TAG, message)
    }

    /**
     * Gateway sắp kết nối Vgate, mà Vgate chỉ nhận MỘT kết nối: dừng việc dò đang chạy và trả Bluetooth.
     * Trường hợp hay gặp: dò DID xong bấm Home (không thoát màn hình) rồi Start gateway. Gọi từ thread gateway-control.
     */
    fun releaseLink(timeoutS: Long = 5) {
        if (link == null && elm == null && !busy) return
        Log.i(TAG, "Gateway sắp chạy -> dừng dò DID và trả kết nối Bluetooth cho gateway")
        stop.set(true)
        link?.close() // cắt cả lúc đang kết nối dở hoặc đang chờ ELM trả lời
        try {
            worker.submit { disconnect() }.get(timeoutS, TimeUnit.SECONDS)
        } catch (e: Exception) {
            Log.w(TAG, "Màn hình dò DID chưa trả Bluetooth sau ${timeoutS}s: ${e.message}")
        }
    }

    fun disconnect() {
        try {
            scanner?.finish()
            elm?.close()
        } catch (_: Exception) {
        }
        scanner = null
        elm = null
        link = null
    }

    fun findEcus() {
        val s = ensureSession()
        val found = scanner!!.findEcus()
        s.ecus.clear()
        s.ecus.putAll(found)
        message = if (found.isEmpty()) {
            s.sch.noneFound
        } else {
            "Tìm thấy ${found.size} ECU. Bước tiếp: chọn ECU (tuỳ chọn) rồi \"2. Quét DID\"."
        }
    }

    /** Quét theo dải mẫu [key] (nhanh | chuan | day_du) của hãng của phiên (đã biết sau khi kết nối). */
    fun scanPreset(key: String) {
        val s = ensureSession()
        scanDids(s.sch.presets.getValue(key))
    }

    fun scanDids(ranges: List<IntRange>) {
        val s = ensureSession()
        if (s.ecus.isEmpty()) throw IllegalStateException("Chưa có ECU — bấm \"1. Tìm ECU\" trước")
        val rtext = s.sch.formatRanges(ranges)
        var stopReason: String? = null
        for (ecu in targets()) {
            if (rtext in (s.scanned[ecu] ?: emptyList<String>())) continue
            val found = s.dids.getOrPut(ecu) { sortedMapOf() }
            var n = 0
            try {
                scanner!!.scanDids(ecu, ranges, found) { _, _ -> if (++n % 20 == 0) saveQuietly() }
            } catch (e: ElmException) {
                stopReason = e.message // ECU ngủ / adapter không trả lời: giữ kết quả, dừng ở đây
                disconnect() // lần sau khởi tạo lại ELM từ đầu
                break
            }
            s.scanned.getOrPut(ecu) { mutableListOf() } += rtext
            saveQuietly()
        }
        message = stopReason?.let { "Dừng quét: $it" }
            ?: "Quét xong: ${s.didCount()} DID. Bước tiếp: giữ xe ở từng trạng thái rồi bấm nút nhãn để chụp."
    }

    fun snapshot(label: String) {
        val s = ensureSession()
        s.snapshots += scanner!!.snapshot(s.targets(), label)
        saveQuietly()
        val n = s.snapshots.count { it.label == label }
        message = "Đã chụp '$label' ($n lần). Nên chụp mỗi trạng thái 2 lần, xen kẽ các trạng thái khác."
    }

    fun analyze() {
        val s = session ?: throw IllegalStateException("Chưa có phiên dò")
        val report = UdsAnalysis.renderReport(s, UdsAnalysis.analyze(s.snapshots, scheme = s.sch))
        result = report
        file?.let { f ->
            val out = File(f.parentFile, f.nameWithoutExtension + "_report.txt")
            out.writeText(report + "\n", Charsets.UTF_8)
            message = "Đã phân tích. Báo cáo: ${out.path}"
        }
    }

    /** Kết quả dò -> vehicles/<id>.yaml (không ghi đè hồ sơ đã có), ghép thử lên hồ sơ adapter thật trước khi giữ lại. */
    fun saveVehicle(name: String) {
        val s = session ?: throw IllegalStateException("Chưa có phiên dò")
        val results = UdsAnalysis.analyze(s.snapshots, scheme = s.sch)
        if (results.values.all { it.isEmpty() }) {
            throw IllegalStateException("Chưa tìm được tín hiệu nào -> chưa lưu. Chụp thêm trạng thái (mỗi trạng thái 2 lần) rồi thử lại.")
        }
        val store = ConfigStore(appContext)
        store.vehiclesDir.mkdirs()
        val out = Vehicles.uniqueFile(store.vehiclesDir, Vehicles.slugify(name))
        out.writeText(UdsAnalysis.vehicleProfileYaml(s, results, name), Charsets.UTF_8)
        try {
            val base = store.configFile(ConfigStore.BASE_FOR_CHECK)
            if (base.isFile) ConfigLoader.load(base, out) else ConfigLoader.readVehicle(out)
        } catch (e: ConfigError) {
            out.delete()
            throw IllegalStateException("Hồ sơ xe tạo ra không hợp lệ (đã xoá): ${e.message}")
        }
        Log.i(TAG, "Đã lưu hồ sơ xe ${out.path}")
        message = "Đã lưu hồ sơ xe '${name}' (${out.name}). Màn hình chính: chọn Xe = \"$name\" hoặc để Tự nhận theo VIN."
    }

    /** Đổi hãng: đóng phiên hiện tại (đã lưu ở file), phiên mới tạo lúc bấm "1. Tìm ECU". */
    fun newSession(sc: UdsScheme?) {
        saveQuietly()
        disconnect() // scanner gắn với hãng của phiên cũ -> kết nối lại khi cần
        scheme = sc
        session = null
        sessionAuto = false
        file = null
        selectedEcus = null
        result = null
        message = if (sc == null) {
            "Hãng: tự nhận. Bấm \"1. Tìm ECU\": app đọc VIN rồi chọn cách dò (Toyota / BMW)."
        } else {
            "Hãng: ${sc.title}. Bấm \"1. Tìm ECU\" để bắt đầu (${sc.findNote})."
        }
    }

    fun open(f: File) {
        disconnect() // phiên khác: kết nối lại từ đầu để scanner dùng đúng tập multi_frame của phiên mới
        sessionAuto = false
        session = UdsSession.load(f)
        file = f
        selectedEcus = null
        result = null
        message = "Đã mở ${f.name}"
    }
}
