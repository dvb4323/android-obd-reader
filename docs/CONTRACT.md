# Hợp đồng giao tiếp v1: obdpi (lớp dưới) ↔ driving-trainer UI (teammate)

> Đây là **ranh giới duy nhất** giữa hai phần. UI **không** gọi trực tiếp code ELM/CAN/DBC. UI chỉ nói chuyện qua WebSocket theo tài liệu này.
> Nguồn sự thật trong code là [`src/obdpi/contract.py`](../src/obdpi/contract.py). Nếu thay đổi làm vỡ tương thích thì phải tăng `v`.

## Kết nối

|               |                                                                                   |
|---------------|-----------------------------------------------------------------------------------|
| URL           | `ws://<host>:8765`. Trên Pi, UI chạy cùng máy thì dùng `ws://127.0.0.1:8765`      |
| Định dạng     | JSON UTF-8, mỗi bản tin một object, luôn có `"v": 1` và `"type"`                  |
| Tần số        | `state` mặc định **30 Hz** (`publisher.rate_hz`)                                  |
| Mất kết nối   | Server không giữ trạng thái theo client. Client tự kết nối lại (SDK đã làm sẵn)   |

Dev không cần xe: chạy `python -m obdpi mock`. Server giả lập sẽ phát đúng các bản tin bên dưới.

## Server → client

### `hello` (1 lần, ngay khi kết nối)
```json
{"v":1,"type":"hello","server":"obdpi","version":"0.1.0","rate_hz":30,
 "signals":["steer_deg","steer_rate_dps","accel_pct","brake_on","brake_pct","gear","rpm","speed_kph","parking_brake"],
 "events":["gear_changed","brake_pressed","brake_released","interlock_changed","link_changed","vehicle_info"],
 "link":{"type":"elm","state":"up"},"vehicle":{"vin":"...","dtcs":[...]},"ts":1732260000.1}
```

### `state` (30 Hz)
```json
{"v":1,"type":"state","seq":1234,"ts":1732260000.123,
 "steer_deg":-35.5,"steer_rate_dps":120.0,"accel_pct":12.0,"brake_on":true,"brake_pct":null,
 "gear":"N","rpm":850.0,"speed_kph":0.0,"parking_brake":true,"engine_running":true,
 "valid":{"steer_deg":true,"steer_rate_dps":true,"accel_pct":true,"brake_on":true,"brake_pct":false,
          "gear":true,"rpm":true,"speed_kph":true,"parking_brake":true,"engine_running":true},
 "extra":{"coolant_c":88.0,"battery_v":12.4},"extra_valid":{"coolant_c":true,"battery_v":true},
 "link":{"type":"elm","state":"up","detail":"rfcomm://AA:BB.../1 ELM327 v2.3"},
 "interlock":{"ok":true,"reasons":[],"warnings":[]}}
```

|       Trường      |   Kiểu    | Đơn vị    |                                           Quy ước                                                         |
|-------------------|-----------|-----------|-----------------------------------------------------------------------------------------------------------|
| `steer_deg`       | float     | độ        | **Dương = đánh lái sang TRÁI** (ngược chiều kim đồng hồ, ISO 8855). 0 = thẳng. Thường trong khoảng ±540   |
| `steer_rate_dps`  | float     | độ/s      | Lấy từ CAN nếu xe có, nếu không thì tự tính từ `steer_deg`                                                |
| `accel_pct`       | float     | %         | 0..100, 0 = nhả hoàn toàn                                                                                 |
| `brake_on`        | bool      |           | true = đang đạp phanh                                                                                     |
| `brake_pct`       | float \   | null      | % | Nhiều xe không có tín hiệu này nên giá trị là `null`                                                  |
| `gear`            | string    |           | `P` `R` `N` `D` `S` `L` `M` `UNKNOWN`                                                                     |
| `rpm`             | float     | rpm       |                                                                                                           |
| `speed_kph`       | float     | km/h      |                                                                                                           |
| `parking_brake`   | bool \    | null      | |                                                                                                         |
| `engine_running`  | bool \    | null      | | Suy ra từ `rpm >= 350`                                                                                  |
| `extra`           | object    |           | Tín hiệu phụ (nhiệt độ nước, điện áp, ...). UI không được phụ thuộc vào chúng                             |

**Quy tắc bắt buộc cho UI:**
1. **Kiểm tra `valid[name]` trước khi dùng giá trị.** Giá trị `null` nghĩa là chưa từng nhận. `valid=false` nghĩa là dữ liệu đã cũ (mặc định quá 0,5 s với tín hiệu CAN, quá 2,5 s với tín hiệu poll).
2. **`interlock.ok == false` thì phải dừng thử thách ngay** và hiển thị lý do cho người học.
3. Nếu không nhận được `state` trong 0,5 s thì coi như mất kết nối. `VehicleClient.latest()` đã tự trả về `None` trong trường hợp này.

### `interlock.reasons` (mã lý do không an toàn)
|               Mã                      |               Ý nghĩa                 |           Gợi ý hiển thị          |
|---------------------------------------|---------------------------------------|-----------------------------------|
| `link_down`                           | Adapter mất kết nối hoặc bus im lặng  | "Mất kết nối với xe"              |
| `gear_unknown`                        | Chưa đọc được cần số                  | "Chưa xác định vị trí cần số"     |
| `gear_not_allowed:<G>`                | Cần số không ở N hoặc P               | "Đang ở số D, hãy về số N"        |
| `speed_unknown` / `vehicle_moving`    | Chưa đọc được tốc độ / xe đang chạy   | "Dừng xe!"                        |
| `rpm_unknown` / `engine_off`          | Chưa đọc được vòng tua / máy chưa nổ  | "Hãy nổ máy"                      |

`interlock.warnings` có thể chứa `rpm_high` (vòng tua vượt `interlock.warn_rpm`, mặc định 3000). Đây chỉ là cảnh báo, không chặn.

### `event` (khi có thay đổi)
```json
{"v":1,"type":"event","name":"gear_changed","from":"N","to":"D","ts":...}
{"v":1,"type":"event","name":"brake_pressed","ts":...}
{"v":1,"type":"event","name":"brake_released","ts":...}
{"v":1,"type":"event","name":"interlock_changed","ok":false,"reasons":["gear_not_allowed:D"],"ts":...}
{"v":1,"type":"event","name":"link_changed","state":"no_data","detail":"...","ts":...}
{"v":1,"type":"event","name":"vehicle_info","vehicle":{...},"ts":...}
```

## Client → server (lệnh)

Gửi `{"cmd": "...", "id": "tuỳ chọn"}`. Server trả về `{"v":1,"type":"reply","cmd":"...","id":"...","ok":true|false, ...}`.

|           Lệnh        |                                       Tham số                                             |                   Trả về                                  |                   Ghi chú                         |
|-----------------------|-------------------------------------------------------------------------------------------|-----------------------------------------------------------|---------------------------------------------------|
| `ping`                |                                                                                           | `ts`                                                      |                                                   |
| `get_status`          |                                                                                           | `status` (fps, transport stats, link, ID nhiều nhất...)   | Dùng cho màn hình chẩn đoán                       |
| `get_vehicle_info`    |                                                                                           | `vehicle` (VIN, DTC, protocol, adapter)                   |                                                   |
| `mark`                | `label`                                                                                   | `marked`, `file`                                          | Ghi mốc vào log CAN, ví dụ `"challenge_3_start"`  |
| `sim_set`             | `steer_deg`, `accel_pct`, `brake_on`, `brake_pct`, `gear`, `parking_brake`, `speed_kph`   | `overrides`                                               | **Chỉ dùng với simulator**, để test các ca biên   |
| `sim_reset`           |                                                                                           |                                                           | Bỏ các giá trị ghi đè                             |

Lệnh không tồn tại trả về `ok:false, error:"unknown_command"`.

## SDK Python (khuyên dùng)

```python
from obdpi.client import VehicleClient
client = VehicleClient("ws://127.0.0.1:8765").start()
s = client.latest()          # VehicleSnapshot | None
if s and s.interlock_ok and s.is_valid("steer_deg"):
    angle = s.steer_deg
for evt in client.events(): ...
client.request("get_status")
```
File [`src/obdpi/client.py`](../src/obdpi/client.py) chỉ phụ thuộc thư viện `websockets`, nên có thể copy riêng sang project UI. Ví dụ đầy đủ ở [`examples/trainer_console.py`](../examples/trainer_console.py). Nếu UI viết bằng web, Godot hoặc Qt thì dùng WebSocket trực tiếp, xem [`examples/web_monitor.html`](../examples/web_monitor.html).

## Lịch sử phiên bản
| v |   Ngày        |   Thay đổi    |
|---|---------------|---------------|
| 1 | 2026-11-22    | Bản đầu tiên  |
