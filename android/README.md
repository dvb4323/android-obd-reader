# OBD Gateway cho Android (nền chính của đề tài)

Lớp dưới của hệ thống tập lái, chạy **trên Android** (Raspberry Pi 4 cài AOSP 16 của KonstaKANG, Android 16; LineageOS 23.2 cũng được):

```
 Xe ── OBD-II ── Vgate iCar Pro 2S ── Bluetooth SPP ──┐
                                                      ▼
┌──── APK "Nhịp lái" (module :gateway, com.obdpi.gateway) — gateway + UI trong MỘT app ──┐
│ SetupActivity (icon Nhịp lái): xin quyền -> tự kết nối xe, báo từng bước -> vào UI   │
│ GatewayService (foreground, tự chạy khi khởi động, tự khởi động lại khi lỗi)       │
│  └─ core.Gateway — MỘT thread "engine" xử lý mọi dữ liệu (không lock, không race)  │
│       transport: ElmTransport (Bluetooth RFCOMM | TCP) · Simulator · Replay        │
│       → CanDecoder (DBC) → VehicleStateStore + SafetyInterlock → candump log       │
│       → WebSocket ws://0.0.0.0:8765 — hợp đồng v1 (docs/CONTRACT.md), 30 Hz        │
│ MainActivity ("Chẩn đoán"): chọn hồ sơ + xe, chọn Vgate, Start/Stop, dữ liệu sống   │
│                                                      ▼  ws://127.0.0.1:8765         │
│ Thư viện :trainer — UI luyện tập "Nhịp lái" của TEAMMATE (đọc xe qua SDK :client)   │
└────────────────────────────────────────────────────────────────────────────────────┘
```

| Module | Loại | Nội dung |
|---|---|---|
| [`core`](core/src/main/kotlin/com/obdpi/core) | Kotlin/JVM thuần (không phụ thuộc Android) | Hợp đồng, config YAML, DBC, decoder, state, interlock, driver ELM327, transport, logger, WebSocket server, `Gateway`. Test chạy trên PC |
| [`client`](client/src/main/kotlin/com/obdpi/client) | Kotlin/JVM thuần | **SDK cho UI của teammate**: `VehicleClient` (OkHttp + coroutines Flow), model hợp đồng v1, ví dụ chấm thử thách |
| [`gateway`](gateway/src/main) | App Android (**APK tất cả trong một**) | Màn hình khởi động `SetupActivity` (quyền → kết nối xe → UI), foreground service, Bluetooth RFCOMM tới Vgate, đồng bộ config/hồ sơ xe/DBC, tự nhận xe (VIN + vân tay), nhập hồ sơ xe, khởi động cùng máy, màn hình chẩn đoán. Nhúng thư viện `trainer` |
| [`trainer`](trainer/src/main) | Thư viện Android | UI luyện tập "Nhịp lái" (teammate): chọn bài, chuẩn bị, luyện tập, chấm điểm, lịch sử. Chỉ đọc xe qua hợp đồng v1 (`client`). Bản debug có test bench (`src/debug`) |
| [`trainer-app`](trainer-app) | App Android (vỏ mỏng) | APK UI riêng `com.obdpi.trainer` để teammate phát triển / thử UI một mình (có test bench ở bản debug). Trên Pi không cần |

`core` là bản Kotlin của các file trong `src/obdpi/` (Python), giữ nguyên thuật toán. Hai bản đọc **cùng** file `config/*.yaml`, `vehicles/*.yaml`, `dbc/*.dbc` và dữ liệu VIN/DTC, ghi **cùng** định dạng log candump. Hợp đồng được test đối chiếu với [`docs/contract_v1.json`](../docs/contract_v1.json).

| Python (`src/obdpi/`) | Kotlin (`core/`, `gateway/`) |
|---|---|
| `contract.py` · `models.py` | `Contract.kt` · `Models.kt` |
| `config.py` | `config/Config.kt` (snakeyaml-engine, cũng báo lỗi key lạ; ghép hồ sơ xe) |
| `vehicles.py` | `vehicle/Vehicles.kt` (thư viện hồ sơ xe, chấm điểm VIN) |
| `decoder.py` (cantools) | `dbc/Dbc.kt` (bộ đọc DBC riêng, cho kết quả khớp cantools) + `Decoder.kt` |
| `state.py` · `interlock.py` | `StateStore.kt` · `Interlock.kt` |
| `elm/protocol.py` · `elm/link.py` | `elm/Elm327.kt` · `elm/Link.kt` + `gateway/BluetoothRfcommLink.kt` |
| `transports/elm.py`, `simulator.py`, `replay.py` | `transport/ElmTransport.kt`, `SimulatorTransport.kt`, `ReplayTransport.kt` |
| `logger.py` | `log/Loggers.kt` |
| `app.py` + `publisher.py` (asyncio + websockets) | `Gateway.kt` (thread engine) + `server/WsServer.kt` (Java-WebSocket) |
| systemd + `setup_pi.sh` | `GatewayService.kt` + `BootReceiver.kt` |
| `client.py` | `client/VehicleClient.kt` |
| (chỉ có ở Python) `probe`, `record`, `analyze --rank`, `bench`, `soak`, SocketCAN | Công cụ dò tín hiệu **chạy trên laptop**, không cần đưa lên Android |

## Yêu cầu

- Android Studio **Koala 2024.1.1** trở lên (JDK 17 đi kèm). Project dùng AGP 8.5.1, Gradle 8.7, Kotlin 2.0.21; compileSdk/targetSdk 34, minSdk 26.
- Android SDK Platform 34.
- **Đường dẫn project phải không có dấu tiếng Việt** (xem mục bên dưới).

### ⚠ Đường dẫn có dấu tiếng Việt trên Windows
Java trên Windows không nạp được classpath có ký tự ngoài bảng mã hệ thống. Vì vậy `gradlew` báo `Could not find or load main class org.gradle.wrapper.GradleWrapperMain`, và test báo `ClassNotFoundException`. Chọn **một** trong hai cách:
```bat
:: Cách 1: để repo trong thư mục không dấu, ví dụ D:\Thesis\Final_Thesis\ODB_Pi
:: Cách 2: tạo "lối tắt" (junction) không dấu trỏ vào thư mục hiện tại, rồi mở D:\obdpi\android bằng Android Studio
mklink /J D:\obdpi "D:\<thư mục có dấu>\ODB_Pi"
```

## Build, test

### Mở màn Chọn bài của Trainer

**APK tất cả trong một (từ 0.5.0, dùng cho Pi):** `gradlew.bat :gateway:installDebug`, rồi mở **Nhịp lái**:
1. App tự xin quyền Bluetooth + thông báo.
2. App tự bật Bluetooth, tìm Vgate đã ghép đôi (một thiết bị tên giống adapter OBD thì tự chọn), chạy gateway với `vgate_icar_pro_2s.yaml` và báo từng bước: Quyền · Bluetooth · Vgate · Kết nối Vgate · Xe. Lỗi thì nói lỗi gì / sửa thế nào; gateway tự thử lại, kết nối được là tự đi tiếp.
3. Xe trả lời (`link.state = up`): tự vào màn Chọn bài. Back từ đó về lại màn khởi động (có nút Vào luyện tập, Chạy giả lập, Chẩn đoán).

Logic quyết định ở `gateway/.../Startup.kt` (test `StartupTest`, chạy trên PC).

**APK UI riêng (teammate):** trong Android Studio chọn module `trainer-app` rồi bấm Run, hoặc `gradlew.bat :trainer-app:installDebug`. Mở **Nhịp lái** để chọn một trong ba bài và đọc hướng dẫn. Để có dữ liệu, chạy gateway với `mock.yaml` trên cùng thiết bị, hoặc dùng test bench bên dưới. Nhãn nguồn chuyển sang **Mô phỏng** khi ứng dụng nhận được dữ liệu mới. Các bài vẫn mở được hướng dẫn khi gateway chưa kết nối. Không cài APK này chung máy với APK tất cả trong một: hai icon Nhịp lái.

#### Thử Trainer độc lập (không cần gateway, PC hay xe)

Bản debug của `trainer-app` có sẵn nguồn thử: bấm **Thử không cần gateway** ở góc dưới màn hình (APK tất cả trong một không có nút này: dùng **Chạy giả lập** ở màn khởi động). Trainer chạy chính `core.Gateway` với xe giả lập trong tiến trình của mình (cổng 8766, không đụng OBD Gateway ở 8765), nên dữ liệu vẫn đi qua giải mã CAN, khóa an toàn và WebSocket như thật. Xe đứng yên ở N, kéo phanh tay và chỉ thay đổi theo bảng điều khiển:

| Điều khiển | Tác dụng |
|---|---|
| **Giữ để đạp phanh** hoặc phím cách | Đạp phanh trong lúc giữ, nhả tay là nhả phanh |
| Thanh **Ga** hoặc giữ phím 1–9 | Đạp ga 0–100 %, hoặc 10–90 % bằng phím |
| **Số N/D**, **Phanh tay** | Làm mất điều kiện an toàn để xem màn Chuẩn bị và Tạm dừng |
| **Ngắt 3 giây** | Mất kết nối giữa lượt rồi tự kết nối lại |

Mã nằm trong [`trainer/src/debug`](trainer/src/debug/kotlin/com/obdpi/trainer/bench); `BenchApp` được khai báo trong `trainer-app/src/debug/AndroidManifest.xml`, nên bản release và APK tất cả trong một không chạy phần này. Chạy `gradlew :trainer:testDebugUnitTest` để kiểm tra cả luật chấm bài lẫn đường dữ liệu đầu-cuối.

```bat
cd /d D:\Thesis\Final_Thesis\ODB_Pi\android
gradlew :core:test :client:test          :: 107 test JVM, ~20 s, không cần thiết bị
gradlew :trainer:testDebugUnitTest :gateway:testDebugUnitTest   :: luật chấm bài + màn hình khởi động
gradlew :gateway:assembleDebug           :: APK tất cả trong một -> gateway\build\outputs\apk\debug\gateway-debug.apk (~3 MB)
gradlew :trainer-app:assembleDebug       :: (tuỳ chọn) APK UI riêng của teammate
```
Hoặc mở thư mục `android/` bằng Android Studio, rồi Run `gateway`.

Bộ test gồm:
- **ELM**: port từ `tests/test_elm.py`, có FakeElm mức byte.
- **DBC**: vector đối chiếu với cantools, gồm Intel/Motorola, có dấu, multiplex, ID 29-bit.
- **Config**: đọc mọi file trong `config/`.
- **Hợp đồng**: đối chiếu với `contract_v1.json`.
- **State/interlock**: cho xe số tự động.
- **Đầu-cuối**: `Gateway` + xe giả lập + WebSocket ↔ SDK `client`, đo được ~30 Hz.
- **Log**: candump/replay/mark/dọn log.
- **Ví dụ chấm thử thách**.

## Chạy thử không cần xe, không cần Pi (máy ảo Android)

1. Tạo máy ảo Android 14+ (API 34–36) trong Device Manager của Android Studio.
2. Cài app và cấp quyền:
   ```bat
   adb install -r gateway\build\outputs\apk\debug\gateway-debug.apk
   adb shell pm grant com.obdpi.gateway android.permission.POST_NOTIFICATIONS
   ```
3. Mở app **Nhịp lái**, bấm **Chạy giả lập** (hoặc vào **Chẩn đoán**, chọn hồ sơ `mock.yaml`, bấm **Start**). Xe giả lập số tự động chạy kịch bản 60 s:
   - ở P, đạp phanh rồi chuyển sang N;
   - đánh lái, phanh, ga;
   - vào D (interlock chặn);
   - xi-nhan;
   - nhả phanh tay (interlock chặn).

   Các nút "Số D / Về N / Phanh..." dùng để thử ca biên.
4. Xem dữ liệu từ PC:
   ```bat
   adb forward tcp:8765 tcp:8765
   ```
   - mở `examples/web_monitor.html` bằng trình duyệt, hoặc
   - chạy `python examples/trainer_console.py`, hoặc
   - đo độ ổn định: `python main.py soak --url ws://127.0.0.1:8765 --minutes 5`.

Đã kiểm chứng trên máy ảo **Android 16 (API 36)**, cùng API level với AOSP 16 / LineageOS 23.2 cho Pi 4:
- Service chạy foreground loại `connectedDevice`.
- `soak` 90 s: **29,85 Hz**, 0 seq bị nhảy, 0 lần kết nối lại, mọi tín hiệu `valid` 100%, đủ 8 loại event của kịch bản.
- Với hồ sơ ELM qua TCP tới [ELM327-emulator](https://github.com/Ircama/ELM327-emulator) trên PC (`10.0.2.2:35000`): khởi tạo AT, dò protocol CAN 11/500, đọc VIN (ISO-TP nhiều frame), bitmap PID, poll 20 171 lần không lỗi.

## Điều khiển bằng intent / adb (không cần chạm màn hình)

```bat
adb shell am start-foreground-service -n com.obdpi.gateway/.GatewayService -a com.obdpi.gateway.START --es profile vgate_icar_pro_2s.yaml
adb shell am start-foreground-service -n com.obdpi.gateway/.GatewayService -a com.obdpi.gateway.START --es profile vgate_icar_pro_2s.yaml --es replay /sdcard/Android/data/com.obdpi.gateway/files/obdpi/logs/<file>.log
adb shell am startservice -n com.obdpi.gateway/.GatewayService -a com.obdpi.gateway.STOP
adb logcat -s obdpi
```
App UI của teammate cũng có thể bật gateway khi đang ở foreground. Từ Android 11, app UI phải khai báo `<queries><package android:name="com.obdpi.gateway" /></queries>` trong manifest thì mới gọi được app khác:
```kotlin
startForegroundService(Intent("com.obdpi.gateway.START").setClassName("com.obdpi.gateway", "com.obdpi.gateway.GatewayService"))
```

Thư mục làm việc trên máy: `/sdcard/Android/data/com.obdpi.gateway/files/obdpi/`. Trong đó có `config/`, `vehicles/`, `dbc/` (chép từ APK) và `logs/`. Bạn có thể sửa hoặc thêm file bằng `adb push` mà không cần build lại. Khi cài APK mới:
- file **chưa sửa** được cập nhật theo APK;
- file **đã sửa tay** được giữ nguyên.

Xoá file đó nếu muốn lấy lại bản trong APK.

## Dành cho teammate làm UI

1. **Cách tổ chức**:
   - **Cách A (khuyên dùng):** thêm module app UI vào chính project này, ví dụ `include(":trainer")` trong `settings.gradle.kts`, kèm `implementation(project(":client"))`. Cả nhóm build chung một project, cài hai APK lên Pi.
   - **Cách B:** project riêng, copy thư mục `android/client` sang. Module này chỉ phụ thuộc OkHttp, coroutines và kotlinx-serialization.
2. **Manifest của app UI**: cần quyền `INTERNET`, và cho phép cleartext tới máy cục bộ. Android 9+ chặn `ws://` nếu không khai báo.
   ```xml
   <uses-permission android:name="android.permission.INTERNET" />
   <application android:usesCleartextTraffic="true" ...>
   ```
3. **Dùng SDK** (chạy 30 Hz, tự kết nối lại):
   ```kotlin
   class TrainerActivity : ComponentActivity() {
       private val client = VehicleClient("ws://127.0.0.1:8765")
       override fun onCreate(b: Bundle?) {
           super.onCreate(b)
           client.start()
           lifecycleScope.launch {
               repeatOnLifecycle(Lifecycle.State.STARTED) {
                   client.snapshots.collect { s -> if (s != null) render(s) }   // vô-lăng, phanh, số...
               }
           }
           lifecycleScope.launch { client.events.collect { e -> onEvent(e) } } // gear_changed, brake_pressed...
       }
       override fun onDestroy() { client.close(); super.onDestroy() }
   }
   ```
   Lúc chấm điểm, mỗi khung hình gọi `client.latest()`. Hàm trả `null` nếu dữ liệu đã cũ hơn 0,5 s. Ví dụ chấm điểm theo đúng 4 quy tắc của hợp đồng (dừng khi `interlockOk == false`, chỉ dùng giá trị `isValid`) nằm ở [`client/.../sample/SampleChallenges.kt`](client/src/main/kotlin/com/obdpi/client/sample/SampleChallenges.kt), có test kèm theo.
4. **Kiosk trên Pi**: đặt app UI làm ứng dụng Home (launcher), giữ màn hình sáng bằng `FLAG_KEEP_SCREEN_ON`. Gateway là service riêng, tự chạy khi khởi động, nên UI chỉ việc kết nối tới.

Màn hình chẩn đoán của gateway ([`MainActivity.kt`](gateway/src/main/kotlin/com/obdpi/gateway/MainActivity.kt)) cũng nhận dữ liệu qua chính `VehicleClient`. Đây là ví dụ chạy thật của cách dùng SDK.

## Quyền và hành vi trên Android

| Quyền | Vì sao |
|---|---|
| `BLUETOOTH_CONNECT` (cấp lúc chạy) | Mở RFCOMM tới Vgate đã ghép đôi (Android 12+) |
| `FOREGROUND_SERVICE_CONNECTED_DEVICE` + `CHANGE_NETWORK_STATE` | Service chạy nền liên tục (Android 14+ bắt buộc khai báo loại). `CHANGE_NETWORK_STATE` là quyền thường, giúp hồ sơ mock/replay chạy được cả khi chưa cấp Bluetooth |
| `INTERNET` | WebSocket server |
| `RECEIVE_BOOT_COMPLETED` | Tự chạy khi Pi khởi động (nếu bật trong app) |
| `WAKE_LOCK` | Giữ CPU chạy khi tắt màn hình |
| `POST_NOTIFICATIONS` | Thông báo trạng thái (không bắt buộc) |

Kết nối Bluetooth thử lần lượt 3 cách: SPP UUID (secure), SPP insecure, rồi kênh RFCOMM cố định (`channel`). Nhiều adapter clone chỉ nhận một trong ba. Kết nối thất bại thì báo lỗi kèm lý do, rồi tự thử lại với backoff 1 → 15 s.
