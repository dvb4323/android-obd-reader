# Phân tích yêu cầu đồ án: phần lớp dưới (gateway)

> Cập nhật 2026-11-26 (bản 0.3.0). Đã chốt với GVHD: **bắt buộc nền Android**. Xe thực nghiệm là **xe số tự động**.
> Tài liệu đối chiếu **từng yêu cầu của đề tài** với hiện trạng code, cách kiểm chứng, rủi ro và việc tiếp theo. Dùng khi báo cáo tiến độ với GVHD và khi viết chương "Phân tích thiết kế" / "Thực nghiệm".

**Đề tài:** Xây dựng chương trình mô phỏng thao tác cho tài xế mới học lái xe.
**Phân công:** teammate làm **thử thách + UI**. Phần còn lại là **phần của bạn**: nền tảng Android trên Pi, kết nối xe, đọc/giải mã CAN, an toàn, kiểm thử hệ thống.

## 1. Bóc tách yêu cầu và đối chiếu

| # | Yêu cầu (đề tài) | Diễn giải kỹ thuật | Hiện trạng (0.3.0) | Còn hở |
|---|---|---|---|---|
| R1 | "Xây dựng trên nền **Android**" | Chương trình là app Android chạy trên Android | ✅ App **OBD Gateway** (Kotlin): foreground service + màn hình chẩn đoán ([android/](../android/README.md)). Đã chạy trên máy ảo **Android 16**, cùng API level với AOSP 16 / LineageOS 23.2 | ⏳ Chạy trên Pi4 thật |
| R2 | "Hoạt động trên **Raspberry Pi 4**" | Android trên Pi4 | ✅ Dùng image dựng sẵn AOSP 16 (KonstaKANG, Android 16) cho Pi4 — đã flash; LineageOS 23.2 là phương án thay thế. Hướng dẫn ở [ANDROID_SETUP.md](ANDROID_SETUP.md). App là APK thường, không phụ thuộc Google Play, không cần quyền hệ thống | ⏳ Chạy thử app trên Pi |
| R3 | "Kết nối **Bluetooth** với **Vgate iCar Pro 2S**" | Bluetooth Classic SPP, PIN 1234, lệnh ELM327 v2.3 | ✅ `BluetoothRfcommLink`: SPP secure → insecure → kênh cố định, có timeout, tự kết nối lại. Driver ELM327 đã kiểm chứng trên Android qua TCP với ELM327-emulator | ⏳ **Rủi ro số 1**: chưa thử với Vgate thật trên Pi Android (K1) |
| R4 | "Phân tích data **vô-lăng, phanh**", "đọc tín hiệu CAN... xác định logic thao tác" | Nghe CAN (hoặc UDS), giải mã DBC, phát event | ✅ Pipeline + bộ giải mã DBC Kotlin (khớp cantools) + event. Công cụ dò tín hiệu trên laptop (`probe`, `record`, `analyze --rank`), có thêm **bộ xếp hạng cần số** cho xe số tự động | ⚠️ **Chưa có DBC của xe thật**: Phase 0/2 trên xe là đường găng |
| R5 | "Hoạt động khi xe **đang nổ máy** và cài ở **số N**" | Khóa an toàn | ✅ Interlock: rpm ≥ 350, **chỉ số N** (mặc định, đúng câu chữ đề tài), đứng yên, **phanh tay kéo** (xe số tự động), fail nhanh / phục hồi chậm | Vios đã đo không báo N và phanh tay: **người hướng dẫn xác nhận trên màn hình** (nhóm chọn 24-12-2026), máy tự kiểm nổ máy, đứng yên, không ở D/R. Cần báo GVHD: "số N" ở đây là do người xác nhận, không phải đo từ xe |
| R6 | "Đưa ra **thử thách**... quyết định **pass/fail**" | Logic bài tập + chấm điểm | Phần của **teammate**. Lớp dưới cung cấp: tín hiệu có `valid`, event, `mark`, **SDK Kotlin** + ví dụ chấm thử thách | |
| R7 | "UI hiển thị qua **màn hình ngoài**, không dùng HMI của xe" | Màn HDMI nối Pi | ✅ UI teammate là app Android đặt làm launcher (kiosk); gateway chạy nền tự khởi động | Nguồn điện màn hình trên xe |

### Yêu cầu phi chức năng

| Mã | Yêu cầu | Cách kiểm chứng | Trạng thái |
|---|---|---|---|
| N1 | **Chỉ đọc**, không bao giờ ghi lên bus xe | Whitelist service đọc ở cả 2 bản; test `queryRefusesWriteServices` (Kotlin) và `test_query_refuses_write_services` (Python). Service 21 chỉ mở đúng 2 request đọc tới module phanh `7B0` (`211F`, `2106`): `service21OnlyExactBrakeModuleReads`, `test_service_21_only_exact_brake_module_reads` | ✅ |
| N2 | Fail-safe: thiếu dữ liệu thì dừng thử thách | `valid` + interlock; test của cả hai bản | ✅ |
| N3 | State 30 Hz ổn định, khoảng trống tối đa < 100 ms | `soak` qua `adb forward` | ✅ Android 16 (máy ảo): **29,85 Hz** trong 90 s, 0 seq bị nhảy (khoảng trống tối đa 141 ms, 1 lần > 100 ms, có thể do adb forward); ⏳ Pi4, 60 phút |
| N4 | Pipeline đủ năng lực cho bus 500k | Python `bench` trên laptop: ~100 000 frame/s. Android: `fps` trong `get_status` | ⏳ đo trên Pi4 |
| N5 | Tự phục hồi | Transport tự kết nối lại có backoff; transport chết thì service tự khởi động lại gateway (2 → 30 s); START_STICKY + BootReceiver; bộ nhớ đầy chỉ tắt log; tự xoá log cũ | ✅ (test) |
| N6 | Độ trễ thao tác → UI < 150 ms | Camera 240 fps quay chân phanh + màn hình | ⏳ cần đo trên xe |
| N7 | Hai bản gateway (Kotlin, Python) phát **đúng một** hợp đồng | Cả hai test đối chiếu với `docs/contract_v1.json`; SDK Python đọc được gateway Android (đã chạy `soak`) | ✅ |

## 2. Ranh giới trách nhiệm

| Hạng mục | Bạn | Teammate |
|---|---|---|
| Pi4: AOSP 16, cài app, tự khởi động, nguồn điện | ✔ | |
| Bluetooth/Vgate, ELM327, reconnect | ✔ | |
| Dò tín hiệu (Phase 0/2), DBC, mapping | ✔ | |
| Tín hiệu chuẩn + `valid` + event thao tác | ✔ | |
| Khóa an toàn (interlock) | ✔ (quyết định *được phép chạy hay không*) | hiển thị lý do, dừng bài |
| Hợp đồng WebSocket v1, SDK (Kotlin + Python), xe giả lập | ✔ | dùng |
| App UI (launcher/kiosk), nội dung bài tập, ngưỡng chấm, pass/fail, điểm | | ✔ |
| Kiểm thử hệ thống, số liệu thực nghiệm | ✔ | phối hợp |

Nguyên tắc: **lớp dưới trả lời "người lái đang làm gì"** (góc lái bao nhiêu, phanh có đạp không, số nào). **Teammate trả lời "làm vậy là đúng hay sai"**.

## 3. Quyết định nền tảng: phương án B (đã thực hiện)

Ba phương án đã cân nhắc:
- **A**: giữ Raspberry Pi OS + Python.
- **B**: Android trên Pi4, port lớp dưới sang Kotlin.
- **C**: nhúng Python vào Android bằng Chaquopy.

GVHD yêu cầu bắt buộc Android, nên chọn **B**:

- **Kiến trúc**: Pi4 chạy AOSP 16 (hoặc LineageOS 23.2). Lớp dưới là app Android gồm 3 module:
  - `core`: Kotlin thuần, test được trên PC;
  - `client`: SDK cho UI;
  - `gateway`: service + Bluetooth.

  **Hợp đồng WebSocket v1 giữ nguyên** ở `ws://127.0.0.1:8765`, nên UI teammate không phụ thuộc lớp dưới viết bằng gì.
- **Vì sao không chọn C**: Python không mở được RFCOMM trực tiếp trên Android. Đóng gói `cantools` và các phụ thuộc cũng khó debug. Bản Kotlin nhẹ hơn (APK 2,5 MB) và dễ bảo trì hơn.
- **Python vẫn giữ vai trò**:
  - công cụ trên laptop: `probe`, `record`, `analyze --rank`, `soak`;
  - xe giả lập trên PC;
  - **bản tham chiếu**: test Kotlin dùng cùng ca kiểm thử, cùng file config/DBC và vector cantools;
  - phương án dự phòng A ([PI_SETUP.md](PI_SETUP.md)).
- **Đã kiểm chứng** trên máy ảo Android 16:
  - service foreground loại `connectedDevice`;
  - xe giả lập 29,85 Hz;
  - driver ELM327 qua TCP với ELM327-emulator: khởi tạo, dò protocol, VIN ISO-TP, bitmap PID, 20 171 lần poll không lỗi;
  - màn hình chẩn đoán nhận dữ liệu qua SDK.

## 4. Xe số tự động: hệ quả cho thiết kế

| Điểm | Xe số tự động | Thay đổi trong code |
|---|---|---|
| Vị trí cần số trên CAN | **Thường có**: cụm đồng hồ phải hiển thị P/R/N/D, nên hộp số (TCM) phát lên bus | Bỏ phương án xác nhận số bằng tay (chỉ cần cho xe số sàn). Thêm **`analyze --rank` cho cần số** (nhãn `gear_P`...), in sẵn `SG_` và `map:` |
| P và N | Ở **P** có chốt cơ khí giữ xe. Ở **N** thì không: thả phanh trên dốc là xe trôi | Đề tài yêu cầu **N**: `allowed_gears: ["N"]`. Config xe bật **`require_parking_brake: true`** |
| Ra khỏi P | Phải đạp phanh | Kịch bản xe giả lập: đạp phanh rồi chuyển P → N; vào D luôn giữ phanh |
| Vào D/R khi đứng yên | Xe có lực bò, vòng tua tụt nhẹ | Xe giả lập giảm ~60 rpm khi ở D/R; interlock báo `gear_not_allowed:D` |
| Côn | Không có | Bỏ `clutch_on` và các event côn khỏi hợp đồng (chưa từng phát hành cho UI) |
| Hai tín hiệu dễ nhầm | *Vị trí cần số* (P/R/N/D) và *số đang gài* (1–6) | Ghi rõ trong [REVERSE_ENGINEERING.md](REVERSE_ENGINEERING.md); interlock dùng vị trí cần số |

## 5. Rủi ro chính

| # | Rủi ro | Khả năng | Ảnh hưởng | Giảm thiểu |
|---|---|---|---|---|
| K1 | **Bluetooth SPP tới Vgate trên Android/Pi4** chưa thử thật | TB | Cao | Ba cách mở socket (secure / insecure / kênh). Thử ngay buổi đầu flash (ANDROID_SETUP §5–6). Dự phòng: phương án A (Pi OS, đã có sẵn) |
| K2 | Xe có **gateway**: cổng OBD không có broadcast vô-lăng/phanh | TB | Cao | `probe` báo `NO_BROADCAST` → Path B (UDS 0x22, cấu hình được trong `poll`) hoặc Path C (đấu dây, chỉ ở bản Python/Pi OS) |
| K3 | Vgate nghe CAN có lọc không ổn định (`BUFFER FULL`) | TB | TB | Filter theo DBC, `hybrid`, thống kê `buffer_full`; đổi adapter chỉ cần đổi config |
| K4 | **Phanh tay không có trên CAN** (xe đời cũ dùng dây cứng vào đồng hồ) | TB | TB | Interlock sẽ chặn với `parking_brake_unknown`. Giữ `require_parking_brake: true` và cho người hướng dẫn xác nhận tay (`manual_confirm_vehicles`). Không phát hiện được phanh tay bị nhả: chỉ tập trên đường bằng phẳng |
| K5 | Góc lái chỉ có trên chassis CAN | TB | Cao | Giống K2 |
| K6 | Dữ liệu hỏng qua Bluetooth làm chấm điểm sai | TB | TB | Parser kiểm tra cấu trúc + độ rộng ID theo protocol; decoder loại frame thiếu byte; `valid`/stale |
| K7 | Nguồn điện trên xe làm hỏng thẻ SD | TB | TB | Bộ hạ áp tốt, boot từ SSD USB, tự xoá log cũ |
| K8 | Học viên đạp ga mạnh ở số N | TB | TB | Cảnh báo `rpm_high`, bài tập giới hạn rpm, luôn có người hướng dẫn |
| K9 | Android cho Pi4 chỉ có bản **không chính thức** (KonstaKANG): AOSP 16 (đang dùng), LineageOS 23.2 (đã ngừng phát triển 05/2026) | Chắc chắn | Thấp | Image cố định, đủ cho đồ án; app chỉ dùng API chuẩn (targetSdk 34), đã chuyển từ LineageOS sang AOSP không phải sửa mã |
| K10 | Máy dev Windows có **đường dẫn tiếng Việt**: Gradle/test lỗi | Chắc chắn (máy hiện tại) | Thấp | Clone vào thư mục không dấu hoặc tạo junction (android/README.md) |

## 6. Lộ trình phần của bạn

| Bước | Việc | Đầu ra / tiêu chí xong |
|---|---|---|
| 1 | **Phase 0** trên xe: `python main.py probe --serial COMx` (laptop) | `probe_*.json`; kết luận Path A/B/C |
| 2 | Flash AOSP 16 lên Pi4 (đã xong), cài OBD Gateway (`scripts\pi_install.bat`), ghép đôi Vgate, chạy hồ sơ `vgate_icar_pro_2s.yaml` | rpm/tốc độ/ga hiện trên app → **gỡ rủi ro K1** |
| 3 | **Phase 2**: ghi log có nhãn (gồm `gear_P/R/N/D`, `parking_brake`) → `analyze --rank` → `dbc/vehicle.dbc` + `decoder.signals` | Vô-lăng, phanh, số, phanh tay chạy đúng khi phát lại log; thêm test hồi quy |
| 4 | Đo trên Pi4: `soak --minutes 60`, `fps`, độ trễ bằng camera | Bảng số liệu cho chương Thực nghiệm |
| 5 | Tích hợp với app UI teammate trên Pi (kiosk); chạy kịch bản nghiệm thu | Video demo + log có `mark` của từng bài |

## 7. Tiêu chí nghiệm thu đề xuất

| Tiêu chí | Ngưỡng | Công cụ |
|---|---|---|
| Tần số `state` | 30 ± 1 Hz trong 60 phút | `soak` |
| Khoảng trống lớn nhất giữa 2 `state` | < 100 ms (p99 < 50 ms) | `soak` |
| Interlock phản ứng khi vào số D | `ok=false` trong ≤ 1 chu kỳ state sau khi tín hiệu số đổi | `soak` + log |
| Độ trễ đạp phanh → UI | < 150 ms | Camera 240 fps |
| Phục hồi sau khi rút/cắm lại Vgate | < 20 s, không cần can thiệp | Thử tay + `adb logcat -s obdpi` |
| Tự chạy sau khi cấp điện | Gateway + UI sẵn sàng < 90 s, không cần chạm màn hình | Đồng hồ bấm giờ |
| Không gửi lệnh ghi | 0 lệnh ngoài whitelist | Code + test |
| Độ chính xác góc lái | Sai ≤ 5° tại 0°, ±90°, ±180° | Thước đo góc dán vô-lăng |
