package com.obdpi.gateway

import java.util.Locale

/**
 * Logic của màn hình khởi động (SetupActivity), tách khỏi Android để test trên PC.
 *
 * Trình tự: 1. quyền -> 2. Bluetooth bật -> 3. Vgate đã ghép đôi / đã chọn -> 4. gateway kết nối Vgate -> 5. xe trả lời.
 * Đủ 5 bước (link "up") = sẵn sàng, màn hình tự vào UI luyện tập. Bước nào lỗi thì nói rõ lỗi gì và cách sửa;
 * gateway vẫn tự thử lại ở nền (backoff 1 -> 15 s), kết nối được là màn hình tự đi tiếp.
 * Chế độ giả lập bỏ qua bước 2–3 (không cần Bluetooth).
 */
object Startup {
    const val REAL_PROFILE = "vgate_icar_pro_2s.yaml"
    const val SIM_PROFILE = "mock.yaml"

    /** Chưa sẵn sàng sau từng này thời gian (và chưa có lỗi rõ ràng) thì gợi ý kiểm tra phần cứng. */
    const val SLOW_MS = 30_000L

    /** Từ khoá tên Bluetooth của adapter OBD (Vgate iCar Pro 2S tên "Android-Vlink"). */
    private val ADAPTER_NAMES = listOf("vlink", "v-link", "vgate", "icar", "obd", "elm")

    enum class StepState { PENDING, BUSY, OK, FAIL, SKIP }

    /** Việc người dùng cần làm để đi tiếp (nút chính trên màn hình). */
    enum class Action { NONE, GRANT, APP_SETTINGS, ENABLE_BLUETOOTH, PAIR_ADAPTER, PICK_ADAPTER }

    enum class Bluetooth { NONE, OFF, ON }

    data class Step(val title: String, val state: StepState, val detail: String = "")

    data class Device(val name: String?, val mac: String)

    data class Input(
        val simulator: Boolean = false,
        val missingBluetoothPermission: Boolean = false, // quyền thông báo không chặn: thiếu thì chỉ ẩn thông báo
        val permissionDenied: Boolean = false, // đã từ chối hẳn ("Không hỏi lại") -> phải vào Cài đặt ứng dụng
        val bluetooth: Bluetooth = Bluetooth.ON,
        val adapter: Device? = null, // Vgate đang dùng (đã ghép đôi)
        val bondedCount: Int = 0, // số thiết bị đã ghép đôi: 0 -> phải ghép đôi, >0 -> chọn trong danh sách
        val serviceRunning: Boolean = false,
        val serviceError: String? = null,
        val serviceProfile: String? = null, // hồ sơ gateway đang chạy
        val wantedProfile: String = REAL_PROFILE,
        val wsConnected: Boolean = false,
        val linkState: String? = null, // connecting | up | no_data | down (get_status)
        val linkDetail: String? = null,
        val vehicle: String? = null, // tên hồ sơ xe (vehicle_profile.name)
        val vin: String? = null,
        val elapsedMs: Long = 0, // từ lúc yêu cầu chạy gateway
    )

    data class View(
        val steps: List<Step>,
        val ready: Boolean,
        val failed: Boolean,
        val action: Action,
        val headline: String,
        val hint: String?,
    )

    /** Vgate dùng tiếp: MAC đã lưu nếu còn ghép đôi, nếu không thì thiết bị DUY NHẤT có tên giống adapter OBD. */
    fun pickAdapter(bonded: List<Device>, savedMac: String?): Device? {
        bonded.firstOrNull { savedMac != null && it.mac.equals(savedMac, ignoreCase = true) }?.let { return it }
        return bonded.filter(::looksLikeAdapter).singleOrNull()
    }

    fun looksLikeAdapter(d: Device): Boolean {
        val n = (d.name ?: "").lowercase(Locale.ROOT)
        return ADAPTER_NAMES.any { it in n }
    }

    /** Lý do lỗi (detail của link / lỗi service) -> cách sửa cho người dùng. null = không có gợi ý riêng. */
    fun hintFor(detail: String?): String? {
        val d = (detail ?: "").lowercase(Locale.ROOT)
        return when {
            d.isBlank() -> null
            "lỗi config" in d -> "Hồ sơ cấu hình lỗi: mở Chẩn đoán để xem chi tiết."
            "bluetooth đang tắt" in d -> "Bật Bluetooth."
            "chưa cấp quyền" in d -> "Cấp quyền Bluetooth (Thiết bị ở gần) cho ứng dụng."
            "chưa chọn vgate" in d -> "Chọn Vgate trong danh sách thiết bị đã ghép đôi."
            listOf("unable to connect", "no data", "can error", "bus init", "ecu không trả lời", "xe tắt máy")
                .any { it in d } -> "Vgate đã nối nhưng xe chưa trả lời: bật khoá điện (ON) hoặc nổ máy."
            listOf("không kết nối được vgate", "read failed", "socket", "timeout", "connect", "bị ngắt", "mất kết nối")
                .any { it in d } ->
                "Kiểm tra Vgate đã cắm vào cổng OBD và đèn sáng. Tắt app OBD khác (Car Scanner…) đang giữ Vgate, " +
                    "rút ra cắm lại nếu cần."
            else -> null
        }
    }

    fun evaluate(i: Input): View {
        val steps = mutableListOf<Step>()
        var blocked = false // một bước trước chưa xong -> các bước sau "chờ"
        var action = Action.NONE
        var hint: String? = null
        var problem: String? = null // tiêu đề theo bước lỗi đầu tiên

        fun add(title: String, state: StepState, detail: String = "", headline: String? = null) {
            if (state == StepState.FAIL && !blocked && problem == null) problem = headline
            steps += Step(title, if (blocked && state != StepState.SKIP) StepState.PENDING else state, if (blocked) "" else detail)
            if (state != StepState.OK && state != StepState.SKIP) blocked = true
        }

        fun need(a: Action, h: String) {
            if (action == Action.NONE && !blocked) {
                action = a
                hint = h
            }
        }

        // 1. Quyền
        if (!i.simulator && i.missingBluetoothPermission) {
            if (i.permissionDenied) need(Action.APP_SETTINGS, "Đã từ chối quyền: mở Cài đặt ứng dụng → Quyền → Thiết bị ở gần → Cho phép.")
            else need(Action.GRANT, "Cho phép quyền Bluetooth (Thiết bị ở gần) để kết nối Vgate.")
            add("Quyền", StepState.FAIL, "Thiếu quyền Bluetooth (Thiết bị ở gần)", "Cần cấp quyền")
        } else {
            add("Quyền", StepState.OK, if (i.simulator) "Không cần Bluetooth (giả lập)" else "Đã cấp")
        }

        // 2. Bluetooth, 3. Vgate
        if (i.simulator) {
            add("Bluetooth", StepState.SKIP, "Không cần (giả lập)")
            add("Vgate", StepState.SKIP, "Không cần (giả lập)")
        } else {
            when (i.bluetooth) {
                Bluetooth.NONE -> {
                    need(Action.NONE, "Máy này không có Bluetooth: chỉ chạy được giả lập.")
                    add("Bluetooth", StepState.FAIL, "Máy không có Bluetooth", "Máy không có Bluetooth")
                }
                Bluetooth.OFF -> {
                    need(Action.ENABLE_BLUETOOTH, "Bật Bluetooth để kết nối Vgate.")
                    add("Bluetooth", StepState.FAIL, "Đang tắt", "Cần bật Bluetooth")
                }
                Bluetooth.ON -> add("Bluetooth", StepState.OK, "Đang bật")
            }
            when {
                i.adapter != null -> add("Vgate", StepState.OK, "${i.adapter.name ?: "?"} (${i.adapter.mac})")
                i.bondedCount == 0 -> {
                    need(Action.PAIR_ADAPTER, "Cắm Vgate vào cổng OBD, mở Cài đặt → Bluetooth, ghép đôi \"Android-Vlink\" (PIN 1234) rồi quay lại.")
                    add("Vgate", StepState.FAIL, "Chưa ghép đôi", "Cần ghép đôi Vgate")
                }
                else -> {
                    need(Action.PICK_ADAPTER, "Chọn Vgate trong danh sách thiết bị đã ghép đôi.")
                    add("Vgate", StepState.FAIL, "Chưa chọn thiết bị", "Cần chọn Vgate")
                }
            }
        }

        // 4. Gateway kết nối Vgate (giả lập: gateway chạy xe giả)
        val connectTitle = if (i.simulator) "Gateway" else "Kết nối Vgate"
        val link = i.linkState
        when {
            i.serviceError != null -> {
                need(Action.NONE, hintFor(i.serviceError) ?: "Gateway tự thử lại sau vài giây.")
                add(connectTitle, StepState.FAIL, i.serviceError)
            }
            !i.serviceRunning || !i.wsConnected || i.serviceProfile != i.wantedProfile ->
                add(connectTitle, StepState.BUSY, "Đang khởi động gateway…")
            link == "connecting" || (link == "down" && i.linkDetail.isNullOrBlank()) || link == null ->
                add(connectTitle, StepState.BUSY, "Đang kết nối…")
            link == "down" -> {
                need(Action.NONE, (hintFor(i.linkDetail) ?: "Kiểm tra Vgate.") + " Gateway tự thử lại.")
                add(connectTitle, StepState.FAIL, i.linkDetail ?: "")
            }
            else -> add(connectTitle, StepState.OK, if (i.simulator) "Xe giả lập đang chạy" else "Đã kết nối")
        }

        // 5. Xe trả lời
        when (link) {
            "up" -> add("Xe", StepState.OK, listOfNotNull(i.vehicle, i.vin?.let { "VIN $it" }).joinToString(" · ").ifEmpty { "Đang nhận dữ liệu" })
            "no_data" -> {
                need(Action.NONE, "Vgate đã nối nhưng xe chưa trả lời: bật khoá điện (ON) hoặc nổ máy. Gateway tự thử lại.")
                add("Xe", StepState.FAIL, "Xe không trả lời")
            }
            else -> add("Xe", StepState.BUSY, "Chờ dữ liệu xe…")
        }

        val ready = steps.all { it.state == StepState.OK || it.state == StepState.SKIP }
        val failed = steps.any { it.state == StepState.FAIL }
        val slow = !ready && !failed && i.elapsedMs >= SLOW_MS
        if (slow && hint == null) {
            hint = "Kết nối lâu hơn bình thường. Kiểm tra Vgate đã cắm, khoá điện ON, không app nào khác giữ Vgate."
        }
        val headline = when {
            ready -> if (i.simulator) "Sẵn sàng (giả lập)" else "Kết nối xe OK"
            failed -> problem ?: "Chưa kết nối được xe"
            slow -> "Vẫn đang kết nối…"
            else -> "Đang kết nối…"
        }
        return View(steps, ready, failed, action, headline, hint)
    }
}
