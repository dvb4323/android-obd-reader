# Lịch sử thay đổi

## 0.4.0 (chưa phát hành): AOSP 16 trên Pi 4 + nhiều hãng xe (hồ sơ xe) + dò dữ liệu chẩn đoán BMW / Toyota

Hợp đồng WebSocket vẫn là **v1** (chỉ bổ sung `vehicle.profile`, tương thích ngược).

### 0.5.0: một APK duy nhất "Nhịp lái" (gateway + UI luyện tập)
- **Vì sao**: trên Pi trước đây phải cài 2 APK (OBD Gateway + app UI của teammate), tự chọn hồ sơ, chọn Vgate, bấm Start, rồi mới mở app UI.
- **Cấu trúc** (nhánh `all-in-one`, đã merge nhánh `trainer`, giữ nguyên lịch sử commit của teammate):
  - `android/trainer` thành **thư viện** Android. File code của teammate giữ nguyên chỗ; chỉ đổi `build.gradle.kts` và manifest (theme gắn vào từng màn hình, bỏ `<application>` và icon mở app).
  - `android/trainer-app` mới: vỏ APK `com.obdpi.trainer` để teammate vẫn chạy UI một mình, gồm test bench ở bản debug (`BenchApp` khai báo ở đây).
  - `:gateway` nhúng `:trainer`: một APK `com.obdpi.gateway` (versionCode 5), tên trên màn hình chính **Nhịp lái**. Cài đè được lên bản 0.4.0.
- **Màn hình khởi động `SetupActivity`** (icon Nhịp lái):
  1. tự xin quyền Bluetooth + thông báo;
  2. tự bật Bluetooth, tự chọn Vgate (MAC đã lưu, hoặc thiết bị đã ghép đôi duy nhất có tên giống adapter OBD), chạy gateway với `vgate_icar_pro_2s.yaml`, báo từng bước (Quyền · Bluetooth · Vgate · Kết nối Vgate · Xe) kèm lỗi gì / cách sửa;
  3. xe trả lời (`link.state = up`) thì sau 1,5 s tự vào màn Chọn bài.
  - Lỗi thì ở lại, gateway tự thử lại ở nền. Nút: Thử lại, Chạy giả lập / Dùng xe thật, Chẩn đoán (màn hình OBD Gateway cũ).
  - Trạng thái đọc qua hợp đồng v1 (`get_status`: link state + detail) bằng client SDK, giống UI luyện tập. UI vẫn chỉ nói chuyện với gateway qua `ws://127.0.0.1:8765`, hợp đồng v1 không đổi.
- `scripts/pi_install.bat`: cài một APK, mở `SetupActivity`. Còn app UI riêng cũ trên Pi thì chỉ nhắc gỡ, không tự gỡ.
- **Kiểm chứng**:
  - `StartupTest` (6 test): thứ tự bước, hành động và gợi ý cho từng lỗi, chờ đúng hồ sơ, giả lập không cần Bluetooth, tự chọn Vgate.
  - Chạy thử trên máy ảo Android 16 (API 36, 1280×800): xin quyền → "Cần ghép đôi Vgate" (máy ảo không có Vgate) → Chạy giả lập → tự vào Chọn bài → Chuẩn bị (mọi điều kiện an toàn xanh); Back về màn khởi động không tự vào lại; Chẩn đoán mở được.
  - **Chưa thử trên Pi với Vgate và xe thật.**

### Tự nhận xe không cần chọn tay: VIN + vân tay chẩn đoán
- **Vấn đề**: app đi kèm Vgate bắt chọn dòng xe trước khi đo. Ở obdpi, Tự nhận theo VIN chỉ biết chắc **hãng** (WMI). Ký tự 4–8 mỗi hãng mã hoá một kiểu, có xe không trả lời VIN, và bảng WMI cũ chỉ có Kia.
- **Giới hạn không vượt được**: "byte nào là cần số" của một dòng xe **chưa từng dò** thì không tự suy ra được, vì cần trạng thái thật để so (P/R/N/D…). Car Scanner có cơ sở dữ liệu riêng (tải về, mã hoá) nên không dùng được. obdpi dò **một lần** cho mỗi dòng xe, sau đó tự nhận.
- **`vehicle.fingerprint`** (cả 2 bản): tối đa 8 câu hỏi chỉ đọc. Đúng hết thì +3 điểm. Một câu trả lời "không có" (NRC 11/12/31) hoặc sai độ dài thì hồ sơ bị loại, kể cả khi VIN khớp. Không ai trả lời thì chưa kết luận.
- **An toàn khi hỏi xe chưa biết**: VIN mâu thuẫn thì không hỏi gì. VIN khớp thì hỏi cả kiểu riêng của hãng (`6F1`, `750+xx`). Không có VIN thì **chỉ** hỏi ECU chẩn đoán chuẩn ISO 15765-4 (`7E0..7E7`). Tối đa 32 câu mỗi lần kết nối, đi qua whitelist chỉ-đọc.
- **Hồ sơ tạo từ phiên dò** tự có `fingerprint` (các câu hỏi chứa tín hiệu, kèm độ dài phản hồi), nên lần sau cắm vào chính xe đó thì tự nhận, kể cả khi không đọc được VIN.
- **Android**:
  - Transport hỏi vân tay lúc kết nối (`ElmConfig.fingerprints`, không đọc từ YAML).
  - `GatewayService` đổi hồ sơ theo `Vehicles.autoChoice`. Không có bằng chứng thì giữ hồ sơ đang chạy. Hồ sơ đang chạy chỉ chưa trả lời vân tay thì chỉ đổi khi hồ sơ khác được vân tay xác nhận. Tối đa 3 lần đổi mỗi lần Start.
  - Ô Xe đổi tên thành "Tự nhận (VIN + vân tay)". Kết quả vân tay không gửi cho UI, hợp đồng v1 giữ nguyên.
- **Python**: `run --vehicle auto` đọc VIN và hỏi vân tay trước (`vehicles.identify`).
- **Dò dữ liệu chẩn đoán tự chọn hãng theo VIN**: `udsscan --scheme auto` là mặc định; Android thêm lựa chọn "Tự nhận theo VIN" (mặc định). `data/wmi.json` thêm khoảng 170 WMI của các hãng phổ biến (theo danh sách Wikibooks), trong đó `RL4` = Toyota Việt Nam. Hãng chưa hỗ trợ hoặc không có VIN thì báo để chọn tay.
- **BMW**:
  - **Sửa lỗi**: BMW sản xuất ở châu Âu để `0` ở ký tự 10 của VIN (không ghi năm model). Trước đây `years` coi đó là "ngoài khoảng" nên loại `bmw_fg`, và xe BMW nhập từ Đức rơi về OBD chung. Giờ VIN không ghi năm thì `years` không cộng, không loại (cả 2 bản).
  - `bmw_fg.yaml`: thêm WMI `WB5` (BMW i SUV), `5UM`, `3MF`, `3MW`, `98M`, `ABM`, `MMF` (Thái Lan), `PM1` (Malaysia), đủ 16 mã BMW của `data/wmi.json`. Thêm ga dự phòng PID 49 khi xe không có 5A.
  - Hồ sơ BMW dò ra có vân tay trên `6F1` + địa chỉ ECU (ví dụ `22D107` ở hộp số 18, kèm độ dài). Vân tay này chỉ gửi khi VIN khớp `vin_pattern`.
- **Kiểm chứng**:
  - `test_fingerprint.py` / `FingerprintTest`: luật điểm, câu nào được gửi, hỏi `ToyotaFakeElm`, transport báo vân tay, không VIN thì không hỏi `750`, `autoChoice`. Hồ sơ sinh từ phiên dò Toyota tự nhận lại đúng xe khi không có VIN.
  - `test_bmw_profile_found_by_vin_and_fingerprint` / `bmwProfileFoundByVinAndFingerprint`: hồ sơ dò BMW (VIN châu Âu) thắng `bmw_fg` 7–2. Cùng mã VIN mà hộp số trả "không có" thì về `bmw_fg`. Không VIN thì không gửi câu `6F1`.
  - `test_bmw_profile_covers_bmw_wmis_and_vins_without_year` / `bmwProfileCoversBmwWmisAndVinsWithoutYear`: danh sách WMI khớp `wmi.json`; VIN Đức / Thái / Malaysia / Mexico đều về `bmw_fg`.
  - **Chưa thử trên xe thật.**

### Vios trên Vgate chỉ đọc được rpm: chuyển sang hỏi–đáp chẩn đoán (Toyota 0x21 / 0x22)
- **Triệu chứng** (APK 0.4.0 trên điện thoại + Vgate + Vios): chỉ có vòng tua; cần số, phanh, ga… không có.
- **Nguyên nhân**:
  - 7 tín hiệu thao tác không có trong OBD-II chuẩn.
  - Hồ sơ Vios không được tự chọn (chỉ có `years`, chưa có `vin_pattern`).
  - PID 5A (ga) thường không có trên Toyota.
  - Vgate không có lọc STN: nghe 8 ID của DBC thực tế mở mask `0x002` (~1024/2048 ID), nên `BUFFER FULL` liên tục.
- **Học từ app đi kèm Vgate** (Car Scanner, .NET MAUI): chỉ quan sát hành vi, không dùng thư viện hay dữ liệu của app (bản quyền thương mại; .NET/JNI không liên kết được; dữ liệu cảm biến được mã hoá và tải về khi chạy). App đọc Toyota bằng `21xx` / `22xxxx` tới `7E0/7E1/…` và thân xe sau `750` (`ATSH750 + ATCEA + ATCRA758`), không nghe bus, nên chạy được trên Vgate.
- **Thay đổi (cả 2 bản)**:
  - `READ_ONLY_SERVICES` thêm `0x21` (KWP ReadDataByLocalIdentifier, chỉ đọc). Lệnh ghi (`04 10 11 14 27 2E 2F 31 3B 3E`) vẫn bị từ chối, kể cả với địa chỉ Toyota.
  - Poll thêm khoá `ext_rx` (byte địa chỉ cần bỏ ở đầu phản hồi, mặc định `F1` kiểu BMW; Toyota `750+xx` = chính địa chỉ ECU). Cần có `ext_addr`.
  - Một vòng poll chỉ hỏi ECU **một lần** cho mỗi request trùng (nhiều tín hiệu cùng nằm trong `21A7`…); request lỗi cũng chỉ tính một lần.
  - PID dự phòng: nhiều dòng PID cùng `signal` thì chỉ dòng đầu tiên xe hỗ trợ được chạy. `vgate_icar_pro_2s.yaml` thêm `49` (vị trí bàn đạp ga D, `calib: [15, 80]`: ước lượng, cần đo lại) sau `5A`.
  - Dò dữ liệu chẩn đoán có **scheme** `bmw` | `toyota` (`udsscan --scheme toyota`; Android: màn hình đổi tên **Dò dữ liệu chẩn đoán**, có ô Hãng xe). Toyota: 10 ECU chẩn đoán cố định (nguồn openpilot) + `750+00..FF`, quét LID `2101–21FF`. Không quét bừa dải 7xx. File phiên v2 thêm `scheme`; file v1 (BMW) vẫn đọc được.
- **Mới (chỉ Python)**: `python main.py btsnoop <btsnoop_hci.log> [--transcript] [--yaml]` đọc Bluetooth HCI snoop log của Android, ghép ACL → L2CAP → RFCOMM → dòng ELM. In bảng (header/CRA/CEA × request, byte đã đổi) và khung dòng poll. Quy trình ở `docs/REVERSE_ENGINEERING.md` §6.3.
- **Màn hình chính (Android)**: thêm dòng "PID xe hỗ trợ" và dòng `ELM <mode> · poll ok/lỗi · vòng N ms · BUFFER FULL n · monitor dừng n`, để thấy ngay adapter có bị tràn không.
- `vehicles/toyota_vios.yaml`: thêm ghi chú chọn tay, PID 49 dự phòng và khối **mẫu** poll chẩn đoán (comment, LID còn để trống `21XX`).
- **Kiểm chứng**:
  - Python và Kotlin đều xanh. Test mới: `test_toyota_poll.py` / `ToyotaPollTest`, `test_uds_scan_toyota.py` / `UdsScanToyotaTest`, `test_btsnoop.py`.
  - `ToyotaFakeElm` (cả 2 bản) chỉ trả lời khi SH/CEA/CRA/flow control đặt đúng kiểu Toyota.
  - **Chưa thử trên Vios thật**: LID/byte của từng tín hiệu phải dò trên xe (màn hình Dò dữ liệu chẩn đoán, hoặc HCI snoop với Car Scanner).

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
