# Hợp đồng giao tiếp v1: gateway (lớp dưới) ↔ driving-trainer UI (teammate)

> Đây là **ranh giới duy nhất** giữa hai phần. UI **không** gọi trực tiếp code ELM/CAN/DBC; UI chỉ nói chuyện qua WebSocket theo tài liệu này.
> Có **hai bản gateway phát đúng hợp đồng này**:
> - **Android (nền chính của đề tài)**: app `OBD Gateway` chạy trên Raspberry Pi 4 (AOSP 16 hoặc LineageOS 23.2). Mã nguồn ở [`android/`](../android/README.md).
> - **Python (PC)**: `python main.py mock` để dev UI trên Windows; `run` trên Raspberry Pi OS là phương án dự phòng.
>
> Nguồn sự thật trong code: [`android/core/.../Contract.kt`](../android/core/src/main/kotlin/com/obdpi/core/Contract.kt) và [`src/obdpi/contract.py`](../src/obdpi/contract.py). Cả hai được test đối chiếu với bản máy đọc được [`docs/contract_v1.json`](contract_v1.json), nên không thể lệch nhau.
> Thay đổi làm vỡ tương thích thì phải tăng `v`. Nếu chỉ **thêm key / thêm giá trị** thì giữ `v: 1`. UI phải **bỏ qua key lạ** để luôn tương thích.

## Kết nối

|               |                                                                                   |
|---------------|-----------------------------------------------------------------------------------|
| URL           | `ws://127.0.0.1:8765` khi UI chạy cùng máy với gateway (Pi Android, máy ảo Android, PC chạy mock). Máy khác trong mạng: `ws://<ip>:8765` |
| Định dạng     | JSON UTF-8, mỗi bản tin một object, luôn có `"v": 1` và `"type"`                  |
| Tần số        | `state` mặc định **30 Hz** (`publisher.rate_hz`)                                  |
| Mất kết nối   | Server không giữ trạng thái theo client. Client tự kết nối lại (SDK đã làm sẵn)   |
| Android       | App UI cần quyền `INTERNET` và cho phép cleartext tới 127.0.0.1 (xem [android/README.md](../android/README.md#dành-cho-teammate-làm-ui)) |

Dev không cần xe:
- Trên máy ảo Android hoặc Pi: cài APK `OBD Gateway`, chọn hồ sơ `mock.yaml`, bấm Start.
- Trên PC: chạy `python main.py mock`.

Cả hai phát cùng một kịch bản xe số tự động.

## Server → client

### `hello` (1 lần, ngay khi kết nối)
```json
{"v":1,"type":"hello","server":"obdpi","version":"0.4.0","platform":"android","rate_hz":30,
 "signals":["steer_deg","steer_rate_dps","accel_pct","brake_on","brake_pct","gear","rpm","speed_kph","parking_brake",
            "turn_signal","seatbelt_on","door_open"],
 "events":["gear_changed","brake_pressed","brake_released","interlock_changed","link_changed","vehicle_info",
           "turn_signal_changed","parking_brake_changed","seatbelt_changed","door_changed"],
 "link":{"type":"elm","state":"up"},
 "vehicle":{"vin":"...","dtcs":[...],"profile":{"id":"bmw_fg","name":"BMW (D-CAN, đời ~2008+)"}},"ts":1732260000.1}
```
`platform` là `android` hoặc `python`. UI nên đọc `signals` / `events` để biết server hỗ trợ gì.

`vehicle.profile` là hồ sơ xe gateway đang dùng (xem [VEHICLES.md](VEHICLES.md)). Key này luôn có, kể cả trước khi đọc được VIN:

| `id` | Ý nghĩa |
|---|---|
| `generic` | Không có hồ sơ xe: chỉ PID OBD chuẩn (rpm, tốc độ, ga). Thường thiếu cần số / phanh tay, nên interlock báo thiếu |
| `simulator` | Xe giả lập |
| tên file khác, ví dụ `bmw_fg` | Hồ sơ xe `vehicles/<id>.yaml` |

`name` là tên hiển thị, có thể in lên UI ("Đang dùng hồ sơ: ..."). Ở chế độ tự nhận theo VIN, gateway có thể **chạy lại với hồ sơ khác** ngay sau khi đọc được VIN. UI chỉ thấy mất kết nối vài giây, rồi nhận `hello` mới với `profile` mới. SDK tự kết nối lại nên UI không phải làm gì thêm. Tín hiệu nào có hay không vẫn xem qua `valid` của `state`, không suy ra từ `profile`.

### `state` (30 Hz)
```json
{"v":1,"type":"state","seq":1234,"ts":1732260000.123,
 "steer_deg":-35.5,"steer_rate_dps":120.0,"accel_pct":12.0,"brake_on":true,"brake_pct":null,
 "gear":"N","rpm":850.0,"speed_kph":0.0,"parking_brake":true,
 "turn_signal":"LEFT","seatbelt_on":true,"door_open":false,"engine_running":true,
 "valid":{"steer_deg":true,"steer_rate_dps":true,"accel_pct":true,"brake_on":true,"brake_pct":false,
          "gear":true,"rpm":true,"speed_kph":true,"parking_brake":true,
          "turn_signal":true,"seatbelt_on":true,"door_open":true,"engine_running":true},
 "extra":{"coolant_c":88.0,"battery_v":12.4},"extra_valid":{"coolant_c":true,"battery_v":true},
 "link":{"type":"elm","state":"up","detail":"bt://AA:BB:... (Android-Vlink) ELM327 v2.3"},
 "interlock":{"ok":true,"reasons":[],"warnings":[],
              "manual":{"can_confirm":[],"confirmed":[],"expires_in_s":null}}}
```

| Trường            | Kiểu            | Đơn vị | Quy ước |
|-------------------|-----------------|--------|---------|
| `steer_deg`       | float \| null   | độ     | **Dương = đánh lái sang TRÁI** (ngược chiều kim đồng hồ, ISO 8855). 0 = thẳng. Thường trong khoảng ±540 |
| `steer_rate_dps`  | float \| null   | độ/s   | Lấy từ CAN nếu xe có, nếu không thì tự tính từ `steer_deg` |
| `accel_pct`       | float \| null   | %      | 0..100, 0 = nhả hoàn toàn |
| `brake_on`        | bool \| null    |        | true = đang đạp phanh |
| `brake_pct`       | float \| null   | %      | Nhiều xe không có tín hiệu này nên giá trị là `null` |
| `gear`            | string \| null  |        | Cần số **xe số tự động**: `P` `R` `N` `D` `S` `L` `M` `UNKNOWN` |
| `rpm`             | float \| null   | rpm    | |
| `speed_kph`       | float \| null   | km/h   | |
| `parking_brake`   | bool \| null    |        | true = đang kéo phanh tay |
| `turn_signal`     | string \| null  |        | `OFF` `LEFT` `RIGHT` `HAZARD` `UNKNOWN`. **Đã lọc nhấp nháy**: giữ `LEFT` liên tục khi xi-nhan trái đang bật (trễ ~0,8 s khi tắt) |
| `seatbelt_on`     | bool \| null    |        | true = dây an toàn ghế lái đã cài |
| `door_open`       | bool \| null    |        | true = có cửa đang mở |
| `engine_running`  | bool \| null    |        | Suy ra từ `rpm >= 350` |
| `extra`           | object          |        | Tín hiệu phụ (nhiệt độ nước, điện áp, ...). UI không được phụ thuộc vào chúng |

**Quy tắc bắt buộc cho UI:**
1. **Kiểm tra `valid[name]` trước khi dùng giá trị.**
   - `null` nghĩa là chưa từng nhận, hoặc xe chưa map tín hiệu này.
   - `valid=false` nghĩa là dữ liệu đã cũ: quá 0,5 s với tín hiệu CAN; với tín hiệu poll là 2,5 s, hoặc lâu hơn nếu PID được đọc thưa (ví dụ `every: 20`).
2. **`interlock.ok == false` thì phải dừng thử thách ngay** và hiển thị lý do cho người học.
3. Nếu không nhận được `state` trong 0,5 s thì coi như mất kết nối. `VehicleClient.latest()` (Kotlin và Python) đã tự trả về `null` / `None` trong trường hợp này.
4. Thử thách dùng tín hiệu mà `valid` luôn `false` trên xe hiện tại (ví dụ xe không có `turn_signal`) thì **ẩn hoặc bỏ qua**, không chấm trượt.

### `interlock.reasons` (mã lý do không an toàn)
| Mã                                          | Ý nghĩa                                                    | Gợi ý hiển thị                     |
|---------------------------------------------|------------------------------------------------------------|------------------------------------|
| `link_down`                                 | Adapter mất kết nối hoặc bus im lặng                       | "Mất kết nối với xe"               |
| `gear_unknown`                              | Chưa đọc được cần số (chưa dò xong tín hiệu, hoặc dữ liệu cũ) | "Chưa xác định vị trí cần số"   |
| `gear_not_allowed:<G>`                      | Cần số không ở số cho phép (mặc định chỉ **N**, theo đề tài) | "Đang ở số D, hãy về số N"       |
| `speed_unknown` / `vehicle_moving`          | Chưa đọc được tốc độ / xe đang chạy                        | "Dừng xe!"                         |
| `rpm_unknown` / `engine_off`                | Chưa đọc được vòng tua / máy chưa nổ                       | "Hãy nổ máy"                       |
| `parking_brake_unknown` / `parking_brake_off` | Khi config bật `require_parking_brake` (mặc định bật cho xe số tự động: ở N xe không có chốt như ở P) | "Hãy kéo phanh tay" |
| `settling`                                  | Mọi điều kiện vừa đạt, đang chờ ổn định 1 s (`interlock.recover_s`) | "Đang chuẩn bị..."        |

Interlock **fail nhanh, phục hồi chậm**: một điều kiện hỏng thì `ok=false` ngay lập tức, nhưng chỉ `ok=true` trở lại khi mọi điều kiện đạt liên tục `recover_s` giây. Nhờ vậy thử thách không bị dừng/chạy liên tục khi tín hiệu Bluetooth chập chờn.

`interlock.warnings` (chỉ cảnh báo, không chặn): `rpm_high` (vòng tua vượt `interlock.warn_rpm`, mặc định 3000).

`gear_not_allowed:D/R` nghĩa là xe chỉ báo "đang vào số", không rõ số nào (tín hiệu phụ `in_drive`).

### `interlock.manual` (người hướng dẫn xác nhận tay)
Dành cho xe **không báo** số N và phanh tay. Chỉ các hồ sơ xe có trong `interlock.manual_confirm_vehicles` của hồ sơ adapter mới dùng được (hiện có `toyota_vios_obd`).

| Key | Ý nghĩa |
|---|---|
| `can_confirm` | Các mục đang được phép xác nhận hoặc rút lại: `gear` (đang ở số N), `parking_brake` (đã kéo phanh tay). Trống khi xe không dùng tính năng này hoặc điều kiện tự động chưa đạt |
| `confirmed` | Các mục người hướng dẫn đã xác nhận |
| `expires_in_s` | Số giây còn lại của xác nhận hết hạn sớm nhất, `null` nếu chưa có |

- UI gửi `confirm_manual` cho **từng mục**, chỉ sau khi người hướng dẫn đã nhìn xe. Không tự gửi, không gộp hai mục vào một nút.
- Gateway chỉ nhận khi có kết nối, máy nổ, xe đứng yên và xe báo không ở D/R. Mất **một** điều kiện là hủy hết ngay, phải xác nhận lại. Hết hạn sau `manual_confirm_s` (600 s).
- Xác nhận không ghi đè dữ liệu xe có báo. `gear`, `parking_brake` trong `state` vẫn là `null` và `valid=false`.
- **Giới hạn:** gateway không biết phanh tay bị nhả hay cần số chuyển từ N sang P sau khi đã xác nhận. Ở N xe có thể trôi khi nhả phanh, và khóa chỉ đóng khi xe đã lăn bánh. Chỉ tập trên mặt đường bằng phẳng, có người hướng dẫn trong xe.
- Cổng WebSocket không có đăng nhập: máy khác trong cùng mạng cũng gửi được lệnh này.

### `event` (khi có thay đổi; không phát cho giá trị đầu tiên nhận được)
```json
{"v":1,"type":"event","name":"gear_changed","from":"N","to":"D","ts":...}
{"v":1,"type":"event","name":"brake_pressed","ts":...}
{"v":1,"type":"event","name":"brake_released","ts":...}
{"v":1,"type":"event","name":"interlock_changed","ok":false,"reasons":["gear_not_allowed:D"],"ts":...}
{"v":1,"type":"event","name":"link_changed","state":"no_data","detail":"...","ts":...}
{"v":1,"type":"event","name":"vehicle_info","vehicle":{...},"ts":...}
{"v":1,"type":"event","name":"turn_signal_changed","from":"OFF","to":"LEFT","ts":...}
{"v":1,"type":"event","name":"parking_brake_changed","to":false,"ts":...}
{"v":1,"type":"event","name":"seatbelt_changed","to":true,"ts":...}
{"v":1,"type":"event","name":"door_changed","to":false,"ts":...}
```

## Client → server (lệnh)

Gửi `{"cmd": "...", "id": "tuỳ chọn"}`. Server trả về `{"v":1,"type":"reply","cmd":"...","id":"...","ok":true|false, ...}`.

| Lệnh                  | Tham số                                                                                    | Trả về                                                   | Ghi chú |
|-----------------------|--------------------------------------------------------------------------------------------|----------------------------------------------------------|---------|
| `ping`                |                                                                                            | `ts`                                                     | |
| `get_status`          |                                                                                            | `status`: phiên bản, nền tảng, fps, transport, link, ID nhiều nhất, tuổi tín hiệu, lỗi log, interlock, `vehicle_profile`... (Android có thêm `android`: hồ sơ, lựa chọn xe, thiết bị Bluetooth, số lần tự khởi động lại) | Dùng cho màn hình chẩn đoán |
| `get_vehicle_info`    |                                                                                            | `vehicle` (VIN, DTC, protocol, adapter, `profile`)       | |
| `mark`                | `label`                                                                                    | `marked`, `file`                                         | Ghi mốc vào log CAN, ví dụ `"challenge_3_start"` |
| `confirm_manual`      | `item`: `gear` hoặc `parking_brake`; `on`: `true` (mặc định) hoặc `false` để rút lại        | `manual` (như `interlock.manual`)                        | Xem `interlock.manual`. Không đủ điều kiện thì trả `ok:false` |
| `sim_set`             | `steer_deg`, `accel_pct`, `brake_on`, `brake_pct`, `gear`, `parking_brake`, `speed_kph`, `turn_signal`, `seatbelt_on`, `door_open` | `overrides` | **Chỉ dùng với xe giả lập**, để test các ca biên. Giá trị sai kiểu hoặc ngoài khoảng bị từ chối, không đổi gì |
| `sim_reset`           |                                                                                            |                                                          | Bỏ các giá trị ghi đè |

Lệnh không tồn tại trả về `ok:false, error:"unknown_command"`. Lệnh lỗi trả `ok:false, error:"<lý do>"`, và kết nối vẫn được giữ.

## SDK

### Kotlin / Android (khuyên dùng cho UI Android)
```kotlin
// settings.gradle.kts của project UI: include(":client") (hoặc copy module android/client)
val client = VehicleClient("ws://127.0.0.1:8765").start()
lifecycleScope.launch { client.snapshots.collect { s -> render(s) } }            // StateFlow, 30 Hz
lifecycleScope.launch { client.events.collect { e -> if (e.name == "gear_changed") ... } }
val s = client.latest()                       // null nếu mất dữ liệu > 0,5 s
if (s != null && s.interlockOk && s.isValid("steer_deg")) { val angle = s.steerDeg!! }
lifecycleScope.launch { client.request("mark", mapOf("label" to "challenge_3_start")) }
```
Mã nguồn: [`android/client`](../android/client/src/main/kotlin/com/obdpi/client/). Ví dụ chấm thử thách (tạm dừng theo interlock, valid, mất dữ liệu) nằm ở [`sample/SampleChallenges.kt`](../android/client/src/main/kotlin/com/obdpi/client/sample/SampleChallenges.kt).

### Python (UI viết bằng Python, hoặc công cụ trên PC)
```python
from obdpi.client import VehicleClient
client = VehicleClient("ws://127.0.0.1:8765").start()
s = client.latest()          # VehicleSnapshot | None
if s and s.interlock_ok and s.is_valid("steer_deg"):
    angle = s.steer_deg
for evt in client.events(): ...
client.request("get_status")
```
File [`src/obdpi/client.py`](../src/obdpi/client.py) chỉ phụ thuộc thư viện `websockets`. Ví dụ đầy đủ: [`examples/trainer_console.py`](../examples/trainer_console.py). UI web/Qt/Godot thì dùng WebSocket trực tiếp, xem [`examples/web_monitor.html`](../examples/web_monitor.html).

## Lịch sử phiên bản
| v | Ngày       | Thay đổi |
|---|------------|----------|
| 1 | 2026-11-22 | Bản đầu tiên |
| 1 | 2026-11-26 | **Bổ sung, tương thích ngược**: tín hiệu `turn_signal`, `seatbelt_on`, `door_open`; event `turn_signal_changed`, `parking_brake_changed`, `seatbelt_changed`, `door_changed`; lý do `settling`, `parking_brake_*`. Sửa lỗi hiển thị bảng (`brake_pct`, `parking_brake`, `engine_running` là kiểu `... \| null`) |
| 1 | 2026-11-26 (0.3.0) | **Nền Android + xe số tự động**: thêm key `platform` trong `hello`; số cho phép mặc định chỉ còn **N** (theo đề tài). Bỏ các phần cho xe số sàn chưa từng phát hành cho UI (`clutch_on`, `clutch_pressed/released`, `confirm_gear`, `cancel_gear_confirm`, cảnh báo `gear_operator_confirmed`). Thêm `docs/contract_v1.json` và SDK Kotlin |
| 1 | 2026-12-24 (0.4.0) | **Bổ sung, tương thích ngược**: `vehicle.profile` = `{"id","name"}` (hồ sơ xe đang dùng) trong `hello`, event `vehicle_info` và `get_vehicle_info`; `vehicle_profile` trong `get_status`. Không đổi key nào của `state`/`hello` |
| 1 | 2026-12-24 (0.4.0) | **Bổ sung, tương thích ngược**: `interlock.manual`, lệnh `confirm_manual` (người hướng dẫn xác nhận số N và phanh tay), lý do `gear_not_allowed:D/R` |
