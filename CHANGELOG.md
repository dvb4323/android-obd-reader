# Lịch sử thay đổi

## 0.4.0 (chưa phát hành): AOSP 16 trên Pi 4 + nhiều hãng xe (hồ sơ xe) + dò DID trên BMW

Hợp đồng WebSocket vẫn là **v1** (chỉ bổ sung `vehicle.profile`, `interlock.manual`, lệnh `confirm_manual`, tương thích ngược).

### Nền AOSP 16 trên Raspberry Pi 4
- Pi 4 chuyển từ LineageOS 23.2 sang **AOSP 16 (KonstaKANG)**. Cả hai đều là Android 16 (API 36).
- **App không phải sửa mã**: APK thường (targetSdk 34), không cần ký bằng khoá hệ thống, không cần root. Chỉ cập nhật chú thích, tài liệu và phiên bản (0.4.0, versionCode 4).
- `scripts/pi_install.bat`: chạy `adb connect`, cài gateway (và app UI nếu đã build `:trainer`), cấp quyền Bluetooth và thông báo, miễn tối ưu pin, rồi mở app một lần để `BootReceiver` tự chạy được.
- `docs/ANDROID_SETUP.md` viết lại cho AOSP 16 (bật ADB ở Raspberry Pi settings, IP ở About tablet, các lỗi thường gặp). LineageOS là phương án thay thế.

### Bluetooth: kết nối lại nhiều lần (Vgate chỉ nhận một kết nối)
- Triệu chứng trên Pi: kết nối được một lần, sau đó Stop/Start (hoặc gateway tự khởi động lại) thì không vào được Vgate nữa.
- Nguyên nhân tìm thấy trong code:
  - `close()` chỉ đóng socket đã kết nối xong. Socket đang `connect()` dở (mỗi cách thử tối đa 10 s, 3 cách) không bị cắt, trong khi `Transport.stop()` chỉ chờ 5 s. Gateway mới vì thế kết nối song song với socket cũ, mà socket cũ có thể kết nối xong sau đó và giữ Vgate.
  - Mở lại ngay sau khi đóng, adapter có thể chưa kịp nhả kết nối cũ.
  - Màn hình Dò DID giữ Bluetooth nếu rời đi bằng Home, khiến gateway Start sau đó không kết nối được.
- Sửa ở cả 2 bản (`BluetoothRfcommLink.kt`, `RfcommLink` trong `elm/link.py`):
  - `close()` cắt cả socket đang kết nối dở và không thử cách tiếp theo.
  - Lần mở lại chờ đủ 1 s kể từ lần đóng trước tới cùng MAC.
  - Lỗi của từng cách kết nối được ghi ở mức INFO, để thấy trong `adb logcat -s obdpi`.
- Gateway Start thì màn hình Dò DID tự trả Bluetooth (`UdsScanHolder.releaseLink`). Bản Python không mở adapter sau khi đã nhận lệnh dừng.
- `docs/VGATE_ICAR_PRO_2S.md` §4b: ghép đôi một lần, app tự kết nối; bảng xử lý sự cố theo log.
- Kiểm chứng: 2 test Python với socket Bluetooth giả (`connect()` treo bị `close()` cắt dưới 1 s và không thử kênh 2..5; mở lại chờ adapter nhả). **Chưa thử với Vgate thật trên Pi.**

### Toyota Vios thật (24-12-2026, điện thoại Android + Vgate)
- **Sửa app Android bị dừng đột ngột ngay sau khi Bluetooth kết nối xong**: `BluetoothRfcommLink.connectWithTimeout` ngắt (interrupt) thread canh giờ, gây `InterruptedException` không ai bắt. Giờ chỉ báo bằng `countDown()`.
- Xe này có gateway chặn CAN ở cổng OBD -> thêm hồ sơ `vehicles/toyota_vios_obd.yaml` (chỉ hỏi).
- **Phanh và góc vô-lăng** đọc từ module phanh. Service `21` chỉ mở đúng 2 request (`READ_ONLY_EXACT`: `7B0` + `211F`, `2106`) ở cả 2 bản; mọi request `21` khác vẫn bị chặn, có test.
- Đã thử trên xe lúc đỗ: rpm, tốc độ, bàn đạp ga, "đang vào số", phanh, vô-lăng. **Chưa thử**: khoá điện bật muộn trên xe thật, lúc xe chạy, trên Pi.
- **App trainer**: hai bài phanh nhận dữ liệu của hồ sơ `toyota_vios_obd`. Mỗi lượt lưu đúng nguồn, không so lượt mô phỏng với lượt trên xe. Đã thử bằng bản ghi từ xe thật, **chưa thử trực tiếp trên xe**.

### Thử trên Toyota Vios thật với trainer (26-12-2026, Galaxy Tab S9, xe đỗ)
- Giữ phanh, phản xạ phanh (trung bình 0,66 s và 0,77 s, gồm cả độ trễ của adapter) và đánh lái: chạy trực tiếp trên xe, mỗi bài 2 lượt, đều đạt. Xác nhận tay số N và phanh tay hoạt động; vào D/R thì gateway hủy cả hai xác nhận.
- **Bài giữ ga nhận dữ liệu của Vios**: hồ sơ xe quy PID `49` về `accel_pct` theo thang tập (xem `docs/VEHICLES.md`). Không gửi thêm request nào tới xe. Đã thử bằng bản ghi phát lại và trực tiếp trên xe: 3 lượt đều đạt, ở trong vùng 95–100 % thời gian, vòng tua cao nhất khoảng 1.840. Vào vùng mất 3,5–4,9 s, sát giới hạn 5 s.
- **Chưa thử**: xe lăn bánh (ô "Đứng yên" chuyển sang chưa đạt), độ trễ từ bàn đạp tới màn hình, vào D/R giữa lượt tập.

### Giao diện trainer trên màn hình ngang nhỏ
- Sửa lỗi trên màn hình ngang nhỏ: ô điều kiện chen nhau hoặc nằm dưới bàn đạp, nút "Tiếp tục" bị che, tên người tập bị cắt. Nguyên nhân: kích thước cố định, và cỡ chữ của màn hình lớn áp cho mọi màn hình rộng dù thấp.
- Cách bố trí mới: xem `docs/trainer/04_GIAO_DIEN.md`. Chỉ đổi giao diện, không đổi cách chấm hay cách đọc dữ liệu. Màn hình dọc chưa làm.
- Bản debug: nút "Thử không cần gateway" có dải riêng bên dưới, không còn che nút của màn hình đang thử.
- Đã thử trên Galaxy Tab S9 (Android 16, ngang 1205 × 753 dp): đủ bốn bài bằng nguồn thử, tạm dừng rồi tiếp tục, lịch sử, cài đặt, và nối với gateway chạy `mock.yaml`. Các cỡ khác (533 × 296 đến 1280 × 776 dp) giả lập trên cùng máy. Tiếng Anh: vài từ dài còn bị ngắt dòng trên màn hình rất nhỏ. **Chưa xem trên màn hình thật của Pi.**

### Bài đánh lái (trainer)
- Bài thứ tư: trái 90°, giữa, phải 90°, giữa, sai số ±15°, giữ 1 giây mỗi vị trí, tối đa 30 giây. Nhận mô phỏng và hồ sơ `toyota_vios_obd`. Gateway không đổi, không gửi thêm request nào tới xe.
- Bảng nguồn thử (bản debug) có thanh kéo vô lăng khi mở bài này.
- Đã thử bằng test, bằng lần quay hai phía ghi trên Vios thật, và trên điện thoại với nguồn mô phỏng. **Chưa thử trực tiếp trên xe.** Độ chính xác của góc và vị trí giữa thật chưa đo, nên ±15° là mức khởi đầu.

### Người hướng dẫn xác nhận số N và phanh tay (cả 2 bản + trainer)
- Vios đã đo không báo số N và phanh tay. Hồ sơ adapter liệt kê xe được phép (`interlock.manual_confirm_vehicles`), người hướng dẫn xác nhận **từng mục** bằng lệnh `confirm_manual`. Xe khác vẫn khóa như cũ, file xe nhập vào không tự mở được quyền này.
- Chỉ nhận khi có kết nối, máy nổ, xe đứng yên và không ở D/R (tín hiệu mới `in_drive`, thay `aux_status`). Mất một điều kiện, hoặc quá 10 phút, thì hủy ngay.
- Trainer: hai ô "Số N" và "Phanh tay" ở màn chuẩn bị chạm được. Lượt tập lưu rõ mục nào do người xác nhận.
- **Giới hạn**: không phát hiện được phanh tay bị nhả. Chỉ tập trên đường bằng phẳng, có người hướng dẫn trong xe.
- Đã thử bằng test, và trên điện thoại với bản ghi từ xe thật phát lại từ laptop (gateway Python): xác nhận, rút lại, vào D thì hủy. **Chưa thử trên xe.**

### Khoá điện bật muộn, mất VIN, CSV tín hiệu (cả 2 bản)
- **Khoá điện bật SAU khi gateway chạy** (trường hợp thường gặp khi Pi tự chạy lúc có điện):
  - Trước đây protocol và VIN chỉ đọc một lần lúc kết nối. ECU chưa trả lời thì VIN trống mãi, hybrid kẹt ở `poll` (0 frame CAN), và các PID có thể bị "tạm bỏ qua 30 s".
  - Giờ transport hỏi thử ECU đều đặn trên **cùng** kết nối Bluetooth. ECU trả lời thì đọc lại protocol + VIN, gửi `vehicle_info` mới (Android tự chọn hồ sơ xe theo VIN như bình thường) và chọn lại mode. `ATDPN` = `0` hoặc rác được hiểu là "chưa biết protocol", không phải "không phải CAN".
  - Cả ECU im lặng (tắt máy, đang đề) không còn bị tính là lỗi của từng PID.
  - Mode `monitor` chỉ ngắt ngắn để đọc VIN khi bus đã có frame, thưa dần tới 60 s nếu ECU không trả lời.
- **Câu trả lời tới muộn**: sau khi một lệnh hết giờ chờ, driver đồng bộ lại với adapter trước khi gửi lệnh sau. Trước đây các câu trả lời có thể lệch 1 lệnh cho tới khi kết nối lại.
- **Mất VIN**: ở bản Kotlin, xe từ chối đọc mã lỗi (`7F 03 xx`) làm mất luôn VIN vừa đọc. Giờ đọc riêng. Cả 2 bản: đọc mã lỗi hết giờ chờ không còn làm ngắt kết nối.
- **CSV tín hiệu** (`*_signals.csv`):
  - Thêm cột cho tín hiệu bổ sung (`throttle_pct`, `coolant_c`, `battery_v`, `rpm_can`... theo hồ sơ đang chạy).
  - Cột cuối `stale`: tên các tín hiệu trong dòng đang mang giá trị cũ. **Phải bỏ các ô này khi phân tích.**
  - Ghi ra file mỗi ~1 s (trước đây chỉ khi đóng file). `ts` luôn là số thập phân thường, 3 chữ số lẻ.
- **Kiểm chứng**: ELM giả lập có độ trễ và khoá điện (`tests/latency_elm.py`, `LatencyElm.kt`). Python có 13 test mới (tổng 147), Kotlin có 11 test mới (tổng 90). **Chưa thử với Vgate và xe thật**: cách adapter thật phản ứng khi bị ngắt lúc đang SEARCHING là giả định theo tài liệu ELM327.

### Nhiều hãng xe: hồ sơ xe (`vehicles/<id>.yaml`, xem `docs/VEHICLES.md`)
- Cấu hình tách hai lớp:
  - **Hồ sơ adapter** (`config/`): Bluetooth, WebSocket, log, interlock.
  - **Hồ sơ xe** (`vehicles/`): protocol, poll PID/DID, DBC + mapping, luật tự nhận theo VIN.
- Hồ sơ xe được ghép đè lên hồ sơ adapter. Cả 2 bản dùng chung luật ghép và luật chấm điểm.
- **An toàn không nới lỏng được**: file xe chỉ được có `vehicle` / `transport.elm` (trừ `link`) / `decoder`, mục khác bị loader từ chối. Interlock, state, publisher và logging luôn lấy từ hồ sơ adapter. Whitelist chỉ-đọc không đổi.
- **Tự nhận theo VIN**:
  - `vin_pattern` = 4 điểm (khi có pattern thì chỉ xét pattern), `wmi` = 2 điểm, `years` +1 hoặc loại.
  - Hồ sơ riêng của một chiếc xe luôn thắng hồ sơ chung của cả hãng.
- **Android**:
  - Ô "Xe" có: Tự nhận theo VIN (mặc định), OBD chung, hoặc một hồ sơ cụ thể.
  - Ở chế độ tự nhận, VIN khớp hồ sơ khác thì service chạy lại gateway với hồ sơ đó và nhớ lại cho lần sau. Hồ sơ lỗi bị bỏ qua tới lần Start sau.
  - Nút **Nhập file** nhận `.yaml` và `.dbc` (từ USB hoặc Download). File được kiểm tra và ghép thử trước khi lưu.
  - Màn hình Dò DID BMW thêm bước **5. Lưu thành hồ sơ xe**.
  - `vehicles/` được đóng gói vào APK. File sửa tay trên máy được giữ nguyên như `config/`.
- **Python**:
  - `run/replay --vehicle auto|generic|<id>|<file.yaml>`.
  - Lệnh mới `vehicles` (`--vin`, `--check`).
  - `udsscan --save-vehicle "Tên xe"`.
- **Hợp đồng**: `vehicle.profile` = `{"id","name"}` trong `hello` / `vehicle_info` / `get_vehicle_info`, và `vehicle_profile` trong `get_status`.
- Hồ sơ có sẵn:
  - `bmw_fg` (BMW D-CAN, ~2008+): chỉ có PID chuẩn, protocol 6 cố định; DID phải dò trên xe.
  - `toyota_vios` (Vios XP150 số tự động, 2014–2023) + `dbc/toyota_vios.dbc`: đủ 8 tín hiệu (cần số, phanh tay, vô-lăng, ga, phanh, xi-nhan, dây an toàn, cửa) + `rpm_can` / `speed_can_kph` / `accel_pid_pct` để đối chiếu. Mode hybrid nghe 8 ID. Tổng hợp từ opendbc (MIT) và tài liệu Yaris/Highlander công khai (nguồn và danh sách kiểm chứng trong `docs/VEHICLES.md`). Chưa có `vin_pattern` nên chỉ chọn tay.
- Màn hình chính có dòng "Xe đọc được: VIN · protocol · hồ sơ", để lấy VIN điền `vin_pattern`.
- `vehicles` / ô "Xe": hồ sơ chỉ khai báo `years` (không có `wmi` / `vin_pattern`) giờ hiện "chỉ chọn tay", đúng với cách chấm điểm (trước đây hiện nhầm "tự nhận").
- **Kiểm chứng**:
  - Python có 12 test mới (`test_vehicles.py`, cùng 1 test lưu hồ sơ từ phiên dò), tổng 132 (134 với 2 test Bluetooth ở trên). Kotlin có 12 test mới (`VehicleTest`, `UdsScanTest.scanSavedAsVehicleProfile`), tổng 79.
  - Hồ sơ Toyota: Python (cantools) và Kotlin (parser DBC riêng) giải mã 17 frame mẫu ra cùng giá trị: P/R/N/D, mã cần số lạ → UNKNOWN, bit thân xe, vô-lăng ±45°, tốc độ, rpm, ga.
  - `gateway-debug.apk` build được và có `assets/obdpi/vehicles/bmw_fg.yaml`.
  - **Chưa chạy trên Pi AOSP thật**: chưa thử chuyển hồ sơ tự động trên xe thật, chưa thử nút nhập file (DocumentsUI) và `pi_install.bat`.
  - **Hồ sơ Toyota Vios chưa chạy trên Vios thật**. Còn bỏ ngỏ:
    - Bản đồ bit đúng với Vios hay không.
    - Vgate có lọc được 8 ID (lệnh STN) không; nếu không sẽ bị BUFFER FULL.
    - Tần số message cần số / thân xe so với ngưỡng cũ 0.5 s của tín hiệu CAN.

### Dò DID trên BMW (UDS, địa chỉ mở rộng)

- **Driver ELM327 hỗ trợ CAN Extended Addressing** (cả 2 bản). Đây là kiểu địa chỉ của BMW F/G: gửi ở `6F1`, byte đầu là địa chỉ ECU, ECU trả lời ở `6xx` với byte đầu `F1`.
  - `query(..., ext_addr)` bật `AT CEA` và tự đặt flow control (`AT FC SH/SD/SM1`). Lần gọi tiếp theo theo OBD chuẩn sẽ tắt CEA và trả lại `FCSM0`.
  - Lọc nhận `AT CRA` được nhớ lại, nên poll liên tiếp cùng ECU không gửi thêm lệnh AT.
  - Phản hồi nhiều frame bị cắt (do `response count = 1`) báo `IncompleteResponse`. Poll và scanner tự đọc lại đầy đủ và nhớ DID đó là nhiều frame.
  - Phản hồi `7F xx 78` (ECU báo đang xử lý) đứng trước phản hồi thật thì được bỏ qua.
- **Config**: `transport.elm.poll[].ext_addr`. Bắt buộc kèm `request`, `header` và `rx`; thiếu thì báo lỗi rõ ràng.
- **Công cụ dò DID** (`src/obdpi/uds_scan.py`, `core/uds/UdsScan.kt`): tìm ECU → quét dải DID → chụp theo nhãn trạng thái → phân tích byte/bit/word → gợi ý dòng `poll` YAML. File phiên JSON dùng chung giữa 2 bản.
  - Python: `python main.py udsscan` (tương tác, `--resume`, `--analyze`).
  - Android: màn hình **Dò DID BMW** trong app OBD Gateway, chạy ngay trên Pi.
- **Kiểm chứng**:
  - Chỉ có test với ELM giả lập xe BMW (`BmwFakeElm`). Xe giả này chỉ trả lời khi `SH`/`CEA`/`CRA`/flow control đặt đúng.
  - Python có 17 test mới, tổng 120. Kotlin có 16 test mới (`UdsScanTest`), tổng 67.
  - Dòng YAML do công cụ gợi ý được nạp qua bộ kiểm tra config, rồi chạy thật qua `ElmTransport` xen kẽ với PID OBD.
  - **Chưa chạy trên xe BMW thật hay Vgate thật.** Lệnh `AT CEA` cần ELM327 v1.4 trở lên; Vgate báo v2.3 nhưng chưa thử.

## 0.3.0 (2026-11-26): nền Android (bắt buộc theo GVHD) + xe số tự động

Hợp đồng WebSocket vẫn là **v1**. UI viết theo CONTRACT.md chạy được với cả gateway Android lẫn gateway Python.

### A. Gateway Android: sản phẩm chính ([android/](android/README.md))
- **Project Gradle 3 module**: AGP 8.5.1, Gradle 8.7, Kotlin 2.0.21. Mở được bằng Android Studio Koala 2024.1.1 trở lên.
  - `core`: Kotlin thuần, port toàn bộ lõi Python. Gồm hợp đồng; config YAML (đọc **cùng** file `config/*.yaml`, cũng báo lỗi key lạ); **bộ đọc DBC riêng** (Intel/Motorola, có dấu, multiplex, ID 29-bit, VAL_, CM_ nhiều dòng; kết quả khớp cantools); decoder; state; interlock; driver ELM327 (init, ISO-TP, monitor có filter ELM/STN, chặn lệnh ghi, parse theo độ rộng ID); transport ELM/xe giả lập/phát lại; logger candump + markers + CSV + tự xoá log cũ; WebSocket server; `Gateway`. Mọi xử lý chạy trên **một thread engine** nên không cần lock.
  - `client`: **SDK Kotlin cho UI teammate**. `VehicleClient` dùng OkHttp, tự kết nối lại, cung cấp `StateFlow` snapshot 30 Hz, `SharedFlow` event và `request()` gửi lệnh. Kèm ví dụ chấm thử thách (`SteerAndHold`, `BrakeReaction`, `TurnSignalOn`) tuân thủ 4 quy tắc của hợp đồng.
  - `gateway`: app Android **OBD Gateway**. Gồm:
    - foreground service loại `connectedDevice`, tự khởi động lại gateway khi transport lỗi (2 → 30 s);
    - `BootReceiver` để tự chạy khi Pi bật nguồn;
    - Bluetooth RFCOMM tới Vgate (secure → insecure → kênh cố định, có timeout);
    - đồng bộ config/DBC từ APK ra bộ nhớ ngoài, có kiểm tra hash nên không ghi đè file người dùng đã sửa;
    - màn hình chẩn đoán: chọn hồ sơ, chọn Vgate, Start/Stop, phát lại log, đánh dấu log, nút giả lập, dữ liệu sống qua chính SDK `client`.
- **Kiểm chứng**:
  - 51 test JVM (port các ca của bản Python + vector cantools + test đầu-cuối Gateway ↔ SDK).
  - Chạy trên **máy ảo Android 16 (API 36)**: service foreground đúng loại; `soak` 90 s đạt **29,85 Hz**, 0 seq bị nhảy, `valid` 100%, đủ 8 loại event.
  - Driver ELM327 trên Android qua TCP tới ELM327-emulator: đọc VIN ISO-TP, bitmap PID, 20 171 lần poll không lỗi.
- **Hướng dẫn mới**:
  - [docs/ANDROID_SETUP.md](docs/ANDROID_SETUP.md): LineageOS 23.2 trên Pi4, ADB, ghép đôi Vgate, tự chạy, kiosk, lấy log, đo số liệu, xử lý sự cố;
  - [android/README.md](android/README.md): build, test, máy ảo, intent/adb, hướng dẫn teammate tích hợp UI.

### B. Xe số tự động
- Interlock: số cho phép mặc định **chỉ N** (đúng đề tài; trước đây là N, P). Config xe thật và mock bật `require_parking_brake: true`, vì ở N xe số tự động không có chốt giữ xe như ở P.
- **Bỏ phần cho xe số sàn** (thêm ở 0.2.0, chưa phát hành cho UI): `clutch_on`, event côn, `confirm_gear` / `cancel_gear_confirm`, `gear_fallback`, `confirm_ttl_s`, cảnh báo `gear_operator_confirmed`. Config cũ còn các key này sẽ báo "key không hợp lệ".
- Xe giả lập (cả 2 bản) theo thao tác số tự động:
  - bắt đầu ở P, đạp phanh rồi mới chuyển sang N;
  - vào D luôn giữ phanh, vòng tua tụt ~60 rpm khi ở D/R;
  - nhả phanh tay 49–50,5 s để thử lý do `parking_brake_off`.
- `analyze --rank` thêm **bộ xếp hạng cần số** từ các đoạn `gear_P` / `gear_R` / `gear_N` / `gear_D`. Kết quả in sẵn `SG_` và `map:` để dán vào config. Trên log giả lập, nó chỉ ra đúng `ID 2B0 byte 0` và không có ứng viên sai.
- REVERSE_ENGINEERING:
  - nhãn ghi log cho từng vị trí cần số, phanh tay, cửa;
  - phân biệt *vị trí cần số* và *số đang gài*;
  - gợi ý tra opendbc trước khi tự dò;
  - ghi log ngay trên Android.

### C. Sửa lỗi / cải tiến khác
- **Xe giả lập tính sai tốc độ đánh lái** (cả 2 bản). Góc lái tính theo `t` của kịch bản, nhưng mẫu số lại đo bằng một lần gọi đồng hồ khác, nên nhịp lặp bị jitter là số bị khuếch đại. Trên máy ảo Android từng hiện −731°/s trong khi tối đa lý thuyết là ~283°/s. Giờ dùng chung một mốc `t`: đo lại được [−282, 232]°/s.
- `coerce` trả `null` cho NaN/Infinity (trước đây Python có thể sinh JSON `NaN` không hợp lệ).
- Gateway Python/Kotlin không cần đọc DBC khi `decoder.signals` trống (trước Phase 2 chỉ chạy PID).
- `hello` thêm `platform` (`android` | `python`). `get_status` thêm `version`, `platform`, tuổi tín hiệu phanh tay; bản Android có thêm khối `android`.
- **Hợp đồng máy đọc được** [docs/contract_v1.json](docs/contract_v1.json). `tests/test_contract_sync.py` (Python) và `ContractSyncTest` (Kotlin) cùng đối chiếu với file này, nên hai bản không thể lệch nhau.
- Python: 103 test, tất cả pass.

### D. Chưa kiểm chứng (cần phần cứng thật)
- Bluetooth SPP tới Vgate thật trên Android/Pi4 (rủi ro K1). Mới kiểm chứng qua máy ảo + TCP.
- Hiệu năng trên Pi4 (`fps`, `soak` 60 phút), độ trễ đầu-cuối.
- DBC xe thật; cần số / phanh tay có trên bus OBD của xe hay không.
- Build trong Android Studio trên máy có đường dẫn tiếng Việt: phải dùng thư mục không dấu hoặc junction (xem android/README.md). Trên máy hiện tại mình build bằng bản sao ở đường dẫn ASCII.

## 0.2.0 (2026-11-26): review, sửa lỗi độ bền, bổ sung theo yêu cầu đề tài

Hợp đồng WebSocket vẫn là **v1**: chỉ **thêm** key/giá trị, UI cũ chạy được nguyên vẹn. Test tăng từ **49 lên 97** (`pytest`, khoảng 20 s).

### A. Sửa lỗi phát hiện khi code review

| # | Lỗi (trước) | Hậu quả | Sửa | File |
|---|---|---|---|---|
| 1 | Thiếu `pyserial` / `python-can` chỉ lộ ra trong thread transport | Service chạy "sống mà như chết", không có thông báo dễ hiểu | `main.py` kiểm tra thư viện **trước khi chạy** | `main.py` |
| 2 | Đọc bitmap PID lỗi giữa chừng (Bluetooth) → coi mọi PID ngoài dải đã đọc là "không hỗ trợ", **vĩnh viễn** | Mất bàn đạp ga (0x5A) tới khi restart | Chỉ kết luận trong dải bitmap **đã đọc được**; đánh giá lại mỗi lần kết nối | `elm/protocol.py`, `transports/elm.py` |
| 3 | Lỗi ghi đĩa (thẻ SD đầy) ném ra trước bước decode; lỗi CSV giết vòng publisher | UI mất toàn bộ dữ liệu | **Decode trước, log sau**; lỗi đĩa chỉ tắt log (`get_status.log_error`); vòng publisher không bao giờ chết; **tự xoá log cũ** (`keep_mb`, `min_free_mb`) | `app.py`, `logger.py`, `publisher.py` |
| 4 | Replay file không đọc được → mở lại ~8000 lần/0,5 s; file 1 frame → ~15 000 frame/s | 100% CPU, ngập event loop | File không có frame hợp lệ thì dừng kèm thông báo; mỗi lượt lặp tối thiểu 0,5 s; đọc thêm định dạng `candump -ta` | `transports/replay.py`, `models.py` |
| 5 | `sim_set speed_kph: 1000` / `Infinity` → OverflowError giết simulator; `"false"` thành `True` | Teammate làm chết xe giả lập bằng 1 lệnh | Kiểm tra kiểu + khoảng cho từng trường; lỗi ở 1 trường thì không đổi trường nào; encode luôn kẹp về khoảng DBC | `transports/simulator.py` |
| 6 | Exception lạ (kể cả `RuntimeError` thật) làm chết thread transport, tiến trình vẫn sống | systemd không restart được | Transport gọi `on_fatal`, app thoát **mã 1**, systemd khởi động lại (`StartLimitIntervalSec=0`). Lỗi config poll được kiểm tra ngay khi khởi động ở mọi mode | `transports/base.py`, `app.py`, `cli.py`, `systemd/obdpi.service` |
| 7 | `ExecStart` không quote; `@DIR@//abs` khi config tuyệt đối | Repo ở thư mục có dấu cách → service lỗi 203/EXEC | Quote đường dẫn, xử lý config tuyệt đối, thoát ký tự đặc biệt khi `sed`, `systemd-analyze verify` | `systemd/obdpi.service`, `scripts/setup_pi.sh` |
| 8 | Dòng 11-bit rơi 1 ký tự qua Bluetooth bị đọc thành **frame 29-bit giả** | Log reverse-engineer bị bẩn, `analyze` thấy ID ma | Parse theo **độ rộng ID của protocol** (ATDPN), ở cả monitor và query | `elm/protocol.py`, `transports/elm.py`, `probe.py` |
| 9 | `trainer_console.py` crash khi `steer_deg = null` | Ví dụ cho teammate chết ngay trên xe thật | Format an toàn với `None` | `examples/trainer_console.py` |
| 10 | Hex sai trong config, YAML sai cú pháp, DBC hỏng, thiếu file replay → traceback thô | Khó hiểu với người dùng | Kiểm tra trong `config.validate` / `ConfigError` → "Lỗi config: ..." rõ ràng | `config.py`, `decoder.py`, `transports/replay.py` |
| 11 | `ATDPN` = `AA` (J1939) bị `lstrip("A")` thành rỗng | Sai header và filter trên bus 29-bit | Chỉ bỏ tiền tố `A` khi dài 2 ký tự | `elm/protocol.py` |
| 12 | Bảng trong CONTRACT.md bị vỡ cột (`brake_pct`, `parking_brake`, `engine_running`) | Teammate đọc sai kiểu nullable | Viết lại bảng | `docs/CONTRACT.md` |
| 13 | `calib: [15.0]` qua được validate, sau đó lỗi ở mọi lần poll | PID bị tắt âm thầm | Validate đúng 2 số khác nhau | `config.py` |
| 14 | PID `every: 20` cũ hơn `poll_stale_s` nên `valid=false` khoảng 80% thời gian | Nhiệt độ nước / điện áp nhấp nháy invalid | Transport đo thời gian 1 chu kỳ và gửi `max_age` theo `every` | `transports/elm.py`, `models.py`, `state.py` |
| 15 | `--port 0` bị bỏ qua (`if args.port:`) | Không chọn được cổng trống | `is not None` | `cli.py` |

**Lỗi tự phát hiện thêm:**
- `hybrid` khi chưa có ID nào để lọc thì nghe **toàn bộ bus** mỗi chu kỳ (BUFFER FULL, poll chậm). Config Vgate mặc định đang rơi đúng vào trường hợp này. Giờ tự chạy như `poll` cho tới khi có mapping.
- Lệnh lỗi bất ngờ (ví dụ `mark` khi đĩa đầy) làm rớt kết nối WebSocket của UI. Giờ trả về `ok:false, error:"internal_error: ..."`.
- `--log-level` chỉ dùng được trước tên lệnh. Giờ đặt trước hay sau đều được.

### B. Bổ sung theo yêu cầu đề tài

- **Tín hiệu cho bài sát hạch** (xe đứng yên vẫn thao tác được): `turn_signal` (OFF/LEFT/RIGHT/HAZARD), `seatbelt_on`, `door_open` (và `clutch_on`, đã bỏ ở 0.3.0), cùng các event tương ứng.
  - Lọc nhấp nháy đèn xi-nhan bằng `hold_true_s`.
  - Tự suy ra `turn_signal` từ 2 bit đèn trái/phải.
  - Xe giả lập phát đủ các tín hiệu này (kể cả đèn nhấp nháy như xe thật) và `sim_set` điều khiển được, nên teammate làm UI cho các bài này ngay được.
- **Interlock nâng cấp:**
  - *Fail nhanh, phục hồi chậm* (`recover_s`, lý do `settling`): chống thử thách dừng/chạy liên tục khi tín hiệu Bluetooth chập chờn.
  - `require_parking_brake` (tuỳ chọn).
  - ~~**Xe số sàn**: `gear_fallback: operator` cùng lệnh `confirm_gear` / `cancel_gear_confirm`~~ (đã bỏ ở 0.3.0: xe thực nghiệm là số tự động).
- **Phase 2 nhanh hơn:** `analyze --rank` xếp hạng trường ứng viên (analog 8/16-bit LE/BE, có/không dấu; bit công tắc) cho từng nhãn so với `idle`, kèm gợi ý dòng `SG_`. Đã kiểm chứng trên log xe giả lập: tìm đúng góc lái, công tắc phanh, bàn đạp ga.
- **Số liệu thực nghiệm:**
  - `bench`: laptop xử lý khoảng 100 000 frame/s, gấp khoảng 34 lần tải nghe toàn bus 500k.
  - `soak`: laptop đo được state 30,04 Hz, khoảng trống tối đa 47 ms, 0 seq bị nhảy, server→client p99 1,4 ms.
  - Cần chạy lại cả hai trên Pi4 để lấy số cho báo cáo.
- `get_status` thêm `signal_age_s`, `log_error`, trạng thái interlock / xác nhận số.
- Web monitor: thẻ xi-nhan, dây an toàn, cửa; nút giả lập tương ứng. Console trainer thêm bài "Xi-nhan trái" làm mẫu. (Phần côn và nút "Xác nhận số N" đã bỏ ở 0.3.0.)

### C. Tài liệu
- **Mới:** [docs/REQUIREMENTS_ANALYSIS.md](docs/REQUIREMENTS_ANALYSIS.md). Gồm: đối chiếu từng yêu cầu đề tài, ranh giới trách nhiệm với teammate, **quyết định nền tảng Android** (3 phương án và khuyến nghị), rủi ro, lộ trình, tiêu chí nghiệm thu đo được.
- README: sửa mục "Vì sao không dùng AOSP" (đã có image Android dựng sẵn cho Pi4, nên lý do cũ không còn đúng), cập nhật trạng thái và lệnh mới.
- CONTRACT: tín hiệu, event, lý do, lệnh mới, mục *Xác nhận số cho xe số sàn*.
- REVERSE_ENGINEERING: nhãn ghi log mới (xi-nhan, dây an toàn, côn, phanh tay), hướng dẫn `--rank`.
- PI_SETUP: dọn log, đo số liệu trên Pi4.

### Chưa kiểm chứng (cần phần cứng thật)
- Hành vi nghe CAN của Vgate, RFCOMM trên Pi4, độ trễ thật trên Pi4.
- DBC của xe thật. Các tín hiệu mới chỉ có giá trị khi tìm được trên bus của xe.
- `setup_pi.sh` mới chỉ được kiểm tra cú pháp và thử phần thay đường dẫn trên Windows (Git Bash), chưa chạy trên Raspberry Pi OS.
