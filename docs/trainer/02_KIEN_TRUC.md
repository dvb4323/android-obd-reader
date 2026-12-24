# Thiết kế kiến trúc và giao tiếp

## KT1 · Triển khai và ranh giới

```mermaid
flowchart TD
  V["Vgate qua Bluetooth"] --> G["APK OBD Gateway"]
  S["Bộ mô phỏng hoặc log CAN"] --> G
  G -->|WebSocket v1| C["VehicleClient trong APK Trainer"]
  C --> M["ViewModel quản lý lượt"]
  U["Màn hình học viên"] <-->|"Thao tác và trạng thái"| M
  M --> J["Bộ chấm Kotlin"]
  J -->|Kết quả| M
  M --> R["Kho lượt tập cục bộ"]
```

Gateway tiếp tục đọc OBD/CAN, giải mã DBC, kiểm tra độ hợp lệ và liên tục tính interlock. APK Trainer đề xuất nằm trong module `:trainer`, phụ thuộc `:client`. Hai APK trên cùng Pi giao tiếp qua `ws://127.0.0.1:8765`. Khi gateway Python mock chạy trên laptop và Trainer chạy trên Android Emulator chuẩn, endpoint là `ws://10.0.2.2:8765`. Địa chỉ dùng cho kiểm thử được cấu hình khi triển khai. Trainer khai báo quyền Internet và cho phép cleartext tới endpoint dùng trong cấu hình. [Thiết lập Android](../../android/README.md)

## KT2 · Các khối trong Trainer

| Thành phần đề xuất | Nhận | Trách nhiệm và đầu ra |
|---|---|---|
| Activity và các màn hình | Thao tác học viên, trạng thái UI từ ViewModel | Hiển thị hiệu lệnh và gửi một thông báo với mã lượt, mã hiệu lệnh khi khung hình chứa hiệu lệnh được trình bày. Gửi sự kiện ra nền |
| Quản lý phiên trong ViewModel | Snapshot, kết nối, yêu cầu từ UI, nhịp kiểm tra thời hạn | Tuần tự hóa đầu vào, kiểm tra điều kiện, đóng dấu thời gian quan sát, quản lý máy trạng thái và phát trạng thái hiển thị |
| Bộ chấm Kotlin thuần | Bài, bộ ngưỡng, mốc hiệu lệnh, mẫu hợp lệ, thời điểm quan sát | Tính tiến độ, số đo và kết quả. Có thể kiểm thử bằng thời gian giả định |
| Kho lượt tập | Bắt đầu, gián đoạn, kết thúc, truy vấn lịch sử | Ghi bằng giao dịch cục bộ theo mã lượt, trả về kết quả lưu thành công hoặc lỗi để UI xử lý |

## KT3 · Ánh xạ hợp đồng v1 vào app

| Nguồn SDK / trường v1 | Cách Trainer sử dụng |
|---|---|
| `connection`, `latest()`, `seq` | Theo dõi kết nối, kiểm tra snapshot còn mới cả khi ngừng nhận bản tin. SDK mặc định trả null khi mất kết nối hoặc tuổi snapshot vượt 500 ms. Chỉ dùng mẫu của kết nối hiện tại sau khi kết nối lại |
| `raw["v"]`, `link.type`, `link.state` | Dùng phiên bản 1, yêu cầu link hoạt động. Hiện “Mô phỏng” cho simulator, “Phát lại” cho replay, “Adapter ELM” cho elm. Ghi thêm môi trường đo khi xác nhận đang dùng xe thật. Mỗi lượt lưu đúng nguồn lúc bắt đầu, biểu đồ chỉ so các lượt cùng nguồn |
| `hello.vehicle.profile.id` | Với nguồn elm, chỉ nhận hồ sơ xe có công tắc phanh và góc vô lăng đã kiểm trên xe thật (`acceptsSource`, hiện có `toyota_vios_obd`) và chỉ cho hai bài phanh và bài đánh lái. Bài ga vẫn chỉ chạy với mô phỏng |
| `interlockOk`, `interlock.reasons`, `interlock.warnings` | Dùng quyết định của gateway. Ví dụ, `gear_unknown` hiển thị “Chưa xác định vị trí cần số”, `gear_not_allowed:D` hiển thị “Cần số đang ở D”, `parking_brake_unknown` hiển thị “Chưa có tín hiệu phanh tay”. Hiện cảnh báo vòng tua riêng |
| `interlock.manual`, lệnh `confirm_manual` | Chỉ mời xác nhận mục có trong `can_confirm` và khi xe dùng được cho bài đang chọn. Không tự giữ trạng thái xác nhận: ô đổi theo `confirmed` của gateway. Lượt tập lưu `confirmed_by_instructor` trong `params_json` |
| `brakeOn` / `brake_on` | Hai bài phanh cần giá trị boolean khác null và `isValid("brake_on")` |
| `steerDeg` / `steer_deg` | Bài đánh lái cần giá trị hữu hạn và `isValid("steer_deg")`. Đơn vị là độ, dương là trái |
| `accelPct` / `accel_pct`, `rpm` | Bài ga cần cả hai giá trị hợp lệ. Đơn vị là % bàn đạp và vòng/phút. `throttle_pct` biểu thị bướm ga và có nghĩa khác |
| `events`, `hello` | Hỗ trợ quan sát và chẩn đoán. Danh sách trường trong hello cho biết giao thức hỗ trợ gì. Mỗi bài xét giá trị và độ hợp lệ thực tế của từng tín hiệu |

Nhịp phát trạng thái mặc định 30 Hz. Một snapshot mới có thể chứa lại giá trị PID của lần đọc trước. V1 cung cấp thời điểm của snapshot và cờ hợp lệ, chưa cung cấp thời điểm lấy mẫu vật lý riêng cho mỗi bàn đạp. Phép đo phản xạ vì thế dùng mốc Trainer quan sát và cần báo cáo kèm độ trễ thực nghiệm. [Model SDK](../../android/client/src/main/kotlin/com/obdpi/client/Model.kt) · [VehicleClient](../../android/client/src/main/kotlin/com/obdpi/client/VehicleClient.kt) · [Hợp đồng](../CONTRACT.md)
