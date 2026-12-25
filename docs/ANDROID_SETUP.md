# Cài đặt trên Raspberry Pi 4 chạy Android (nền chính)

Kết quả cuối cùng:
- Pi 4 chạy **AOSP 16 (Android 16, API 36)**, bản build của KonstaKANG. LineageOS 23.2 cũng dùng được (cùng Android 16, cùng API), xem mục 2.2.
- App **OBD Gateway** tự chạy khi bật nguồn, kết nối **Vgate iCar Pro 2S** qua Bluetooth và phát dữ liệu ở `ws://127.0.0.1:8765`.
- **Một APK cho nhiều hãng xe**: mỗi xe một hồ sơ (`vehicles/<id>.yaml`). App đọc VIN và tự chọn hồ sơ khớp. Muốn thêm xe thì nhập file ngay trên app, không cần build lại (mục 7).
- App UI của teammate hiển thị trên màn hình HDMI (không dùng HMI của xe).

> Phương án dự phòng: nếu Android trên Pi gặp sự cố không khắc phục được (ví dụ Bluetooth SPP), dùng Raspberry Pi OS + bản Python theo [PI_SETUP.md](PI_SETUP.md). Hợp đồng v1 vẫn giữ nguyên, UI không phải sửa.

## 1. Phần cứng

| Thứ | Ghi chú |
|---|---|
| Raspberry Pi 4 | Nên dùng 4 GB RAM trở lên |
| Thẻ microSD | 32 GB trở lên, loại A1/A2 (image AOSP giải nén khoảng 15,5 GB). Muốn nhanh và bền hơn thì boot từ SSD USB |
| Nguồn | 5 V / 3 A ổn định. Trên xe dùng bộ hạ áp 12→5 V tốt. Thiếu áp sẽ gây treo và hỏng thẻ |
| Màn hình HDMI | Phải báo EDID (hầu hết màn hình đều có) |
| Chuột + bàn phím USB | Chỉ cần lúc cài đặt. Phím tắt: F1 = Home, F2 = Back |
| Vgate iCar Pro 2S | Bluetooth Classic SPP, PIN `1234`, tên `Android-Vlink` |

## 2. Hệ điều hành

### 2.1 AOSP 16 (KonstaKANG), khuyên dùng

1. Tải bản **AOSP 16 cho rpi4** từ [konstakang.com/devices/rpi4/AOSP16](https://konstakang.com/devices/rpi4/AOSP16/). Kiểm tra checksum ghi trên trang, rồi giải nén ra file `.img`.
2. Ghi file `.img` vào thẻ bằng **Raspberry Pi Imager** (Choose OS → Use custom) hoặc balenaEtcher.
3. Cắm thẻ, màn hình, chuột, bàn phím rồi bật nguồn. Lần đầu khởi động hơi lâu.

Lưu ý về bản build này (ghi rõ trong báo cáo):
- Là bản **không chính thức** (unofficial) của KonstaKANG, dựa trên Android 16 QPR2. Pi 4 chưa có bản Android 17 (bản AOSP 17 hiện chỉ có cho Pi 5).
- Trang ghi **Bluetooth, Wi-Fi, HDMI, USB** và ADB qua USB-C hoạt động. SELinux ở chế độ permissive. Có thể dùng `adb root`.
- Có thành phần giấy phép phi thương mại (CC BY-NC-SA 4.0), phù hợp mục đích học tập.

**App không cần sửa gì riêng cho AOSP.** OBD Gateway là APK thường (minSdk 26, targetSdk 34), không cần ký bằng khoá hệ thống và không cần quyền root. Những gì app dựa vào đều là API chuẩn của Android 16, nên chạy giống hệt trên AOSP và LineageOS:
- foreground service loại `connectedDevice`;
- Bluetooth RFCOMM/SPP;
- `BOOT_COMPLETED`;
- WebSocket trên `127.0.0.1`.

### 2.2 LineageOS 23.2 (KonstaKANG), thay thế

Cũng là Android 16 (API 36). Tải tại [konstakang.com/devices/rpi4/LineageOS23](https://konstakang.com/devices/rpi4/LineageOS23). Bản này **đã ngừng phát triển** (bản cuối 20/05/2026). Các bước từ mục 3 trở đi giống hệt nhau.

## 3. Bật ADB (để cài app từ laptop)

1. Settings → About tablet → bấm **Build number** 7 lần để bật Developer options.
2. Settings → System → **Raspberry Pi settings** → bật **ADB**. Kết nối Pi vào cùng Wi-Fi hoặc LAN với laptop.
3. Xem IP của Pi ở **Settings → About tablet** (mục IP address).
4. Trên laptop: `adb connect <ip-của-pi>` (cổng mặc định 5555) rồi `adb devices`. Lần đầu Pi hiện hộp thoại *Allow USB debugging?*: tick *Always allow* rồi bấm **Allow**.
   - Không qua mạng được thì cắm cáp USB-C từ laptop vào Pi (cổng nguồn của Pi cũng là cổng ADB). Khi đó Pi phải được cấp nguồn đủ qua cáp này hoặc qua GPIO.
   - Laptop không nhận lệnh `adb`: dùng đường dẫn đầy đủ `%LOCALAPPDATA%\Android\Sdk\platform-tools\adb.exe`.
   - `adb connect` báo lỗi 10013/10060: tắt VPN hoặc firewall trên laptop, và kiểm tra hai máy cùng mạng.

## 4. Cài app Nhịp lái (OBD Gateway + UI luyện tập, một APK)

Build APK theo [android/README.md](../android/README.md), rồi dùng script cài đặt. Script làm các việc sau:
- `adb connect`;
- cài `gateway-debug.apk`: từ 0.5.0 là APK **tất cả trong một** (gateway + UI luyện tập "Nhịp lái");
- cấp quyền Bluetooth và thông báo;
- miễn tối ưu pin;
- mở app một lần (để `BootReceiver` hoạt động sau khi khởi động lại).

```bat
set "JAVA_HOME=D:\Android Studio\Android\jbr"
cd /d D:\Thesis\Final_Thesis\ODB_Pi\android
gradlew :gateway:assembleDebug
cd ..
scripts\pi_install.bat 10.170.251.14
```

Làm tay (tương đương script):
```bat
adb connect 10.170.251.14:5555
adb install -r android\gateway\build\outputs\apk\debug\gateway-debug.apk
adb shell pm grant com.obdpi.gateway android.permission.BLUETOOTH_CONNECT
adb shell pm grant com.obdpi.gateway android.permission.POST_NOTIFICATIONS
adb shell dumpsys deviceidle whitelist +com.obdpi.gateway
adb shell am start -n com.obdpi.gateway/.SetupActivity
```
Không dùng script thì app tự xin quyền ở màn hình khởi động.

Nếu `adb install` báo `INSTALL_FAILED_UPDATE_INCOMPATIBLE`, nghĩa là bản cũ được ký bằng khoá khác (ví dụ build trên máy khác). Gỡ bản cũ trước bằng `adb uninstall com.obdpi.gateway` (thư mục `obdpi/` trên máy cũng bị xoá theo).

## 5. Ghép đôi Vgate

1. Cắm Vgate vào cổng OBD, bật khoá điện hoặc nổ máy.
2. Settings → Connected devices → **Pair new device** → `Android-Vlink` → PIN **1234**.
3. **Chỉ một thiết bị được kết nối SPP mỗi lúc**: tắt Bluetooth của điện thoại hoặc app OBD khác đang dùng Vgate.

## 6. Cấu hình và chạy

**Cách thường dùng (0.5.0): bấm icon Nhịp lái.** Màn hình khởi động tự làm theo thứ tự:
1. Xin quyền Bluetooth + thông báo (nếu chưa có).
2. Bật Bluetooth, chọn Vgate đã ghép đôi (một thiết bị tên giống adapter OBD thì tự chọn, nhiều thì hỏi), chạy gateway với `vgate_icar_pro_2s.yaml` và **Xe = lựa chọn đã lưu** (mặc định Tự nhận). Mỗi bước hiện ✓ / ✗ / … : Quyền · Bluetooth · Vgate · Kết nối Vgate · Xe. Bước lỗi kèm lý do và cách sửa (ví dụ "Vgate đã nối nhưng xe chưa trả lời: bật khoá điện"). Gateway tự thử lại, kết nối được là tự đi tiếp.
3. Xe trả lời: tự vào màn **Chọn bài** của UI luyện tập.

Nút **Chạy giả lập** dùng xe giả (không cần Bluetooth). Nút **Chẩn đoán** mở màn hình OBD Gateway bên dưới, để chọn hồ sơ / xe / Vgate bằng tay, xem dữ liệu sống, dò dữ liệu chẩn đoán, bật tự chạy khi khởi động. Hồ sơ adapter chọn ở Chẩn đoán (trừ `mock.yaml`) được màn hình khởi động dùng lại.

**Màn hình Chẩn đoán (OBD Gateway)**, chỉnh tay:
1. **Hồ sơ** (hồ sơ adapter): chọn `vgate_icar_pro_2s.yaml` (xe thật) hoặc `mock.yaml` (xe giả lập).
2. **Xe** (hồ sơ xe): để **Tự nhận (VIN + vân tay)** (mặc định), chọn **OBD chung**, hoặc chọn tay một hồ sơ trong danh sách. Xem mục 7.
3. **Chọn thiết bị**: chọn `Android-Vlink`. MAC này ghi đè `link.mac` trong config.
4. Tick **Tự chạy khi Raspberry Pi khởi động**.
5. Bấm **Start**. Màn hình hiển thị:
   - trạng thái kết nối;
   - **xe đang dùng hồ sơ nào**;
   - interlock;
   - giá trị tín hiệu và log gần nhất.

Khi chưa có hồ sơ xe đầy đủ cho chiếc xe (chưa dò tín hiệu):
- chỉ có **rpm, tốc độ, bàn đạp ga** (qua PID chuẩn);
- interlock báo `gear_unknown` và `parking_brake_unknown`. Đây là đúng thiết kế fail-safe.

## 7. Nhiều hãng xe: hồ sơ xe

Cấu hình được tách làm hai lớp. Chi tiết định dạng ở [VEHICLES.md](VEHICLES.md).

| Lớp | File | Chứa gì |
|---|---|---|
| Hồ sơ adapter | `config/<x>.yaml` | Bluetooth, WebSocket, log, **interlock (an toàn)** |
| Hồ sơ xe | `vehicles/<id>.yaml` | Cách đọc tín hiệu của một dòng xe: protocol, PID/DID cần poll, DBC + mapping, luật **tự nhận** (VIN + vân tay) |

**Tự nhận (VIN + vân tay)** diễn ra như sau:
1. Gateway kết nối và đọc VIN.
2. Nó hỏi thêm **vân tay** của các hồ sơ có `fingerprint`: vài câu hỏi chỉ đọc mà chỉ đúng dòng xe đó trả lời. Không có VIN thì chỉ hỏi ECU chẩn đoán chuẩn `7E0..7E7`.
3. Nó chọn hồ sơ khớp nhất. `vin_pattern` (đúng một chiếc hoặc một dòng xe) thắng `wmi` (cả hãng); vân tay đúng cộng điểm, vân tay sai loại hồ sơ (`docs/VEHICLES.md`).
4. Nếu hồ sơ khớp khác hồ sơ đang chạy, gateway tự chạy lại với hồ sơ đó (vài giây) và nhớ lại cho lần bật sau.

Không hồ sơ nào khớp thì gateway chạy **OBD chung**. Hồ sơ adapter tắt đọc VIN (`re_capture.yaml`, dùng để ghi CAN thô) thì gateway giữ nguyên, không ghép hồ sơ xe.

File hồ sơ xe **không được** chứa `interlock`/`state`/`publisher`/`logging`/`link` (loader từ chối). Vì vậy nhập một file xe lạ không thể nới lỏng an toàn.

**Thêm xe mới (không cần build lại APK):**
- *Dò ngay trên Pi* (BMW và xe có gateway chặn bus):
  1. Mở **Dò dữ liệu chẩn đoán** (Hãng xe: tự nhận theo VIN, hoặc chọn BMW / Toyota) và làm các bước 1–4.
  2. Bấm **5. Lưu thành hồ sơ xe** và đặt tên.
  3. Hồ sơ mới tự nhận đúng chiếc xe đó theo VIN + vân tay (cả khi xe không trả lời VIN).
- *Nhập file*: chép `xe.yaml` (và `xe.dbc` nếu có) vào USB hoặc thư mục Download của Pi, rồi bấm **Nhập file** cạnh ô "Xe". App kiểm tra file, ghép thử lên hồ sơ adapter, rồi lưu `.yaml` vào `vehicles/` và `.dbc` vào `dbc/`. File sai thì app báo lỗi và không lưu gì.
  ```bat
  adb push xe.yaml /sdcard/Download/
  ```
- *adb push thẳng* vào thư mục làm việc:
  ```bat
  adb push vehicles\xe_cua_toi.yaml /sdcard/Android/data/com.obdpi.gateway/files/obdpi/vehicles/
  ```
  Lưu ý: trong Git Bash phải đặt `MSYS_NO_PATHCONV=1`, nếu không đường dẫn `/sdcard` sẽ bị đổi thành đường dẫn Windows.
- *Đưa vào repo* (`vehicles/`, `dbc/`), rồi build và cài lại APK. Khi hồ sơ đã ổn định, khuyên dùng cách này vì file được quản lý bằng git và cũng chạy được với bản Python (`run --vehicle <id>`).

File đã sửa tay trên máy sẽ **không** bị APK mới ghi đè.

## 8. Ghi log để dò tín hiệu ngay trên Pi

Có thể dò tín hiệu bằng Pi Android thay cho laptop:
1. Chọn hồ sơ `re_capture.yaml` (nghe toàn bus) hoặc `vgate_icar_pro_2s.yaml`.
2. Với mỗi thao tác, gõ nhãn vào ô "Nhãn mốc" (`idle`, `steer_left_slow`, `gear_P`, `gear_R`, `gear_N`, `gear_D`...) rồi bấm **Đánh dấu**.
3. Lấy log về laptop:
   ```bat
   adb pull /sdcard/Android/data/com.obdpi.gateway/files/obdpi/logs logs_pi
   ```
4. Phân tích như trong [REVERSE_ENGINEERING.md](REVERSE_ENGINEERING.md):
   ```bat
   python main.py analyze logs_pi\<file>.log --markers logs_pi\<file>_markers.csv --rank
   ```

Định dạng log và markers giống hệt bản Python. BMW F/G không phát dữ liệu thân xe ra cổng OBD: dùng màn hình **Dò DID BMW** (REVERSE_ENGINEERING.md §6.1).

## 9. App UI của teammate và chế độ kiosk

- Cài APK UI. `scripts\pi_install.bat` tự cài nếu đã build module `:trainer`. App UI kết nối `ws://127.0.0.1:8765` (xem [CONTRACT.md](CONTRACT.md) và [android/README.md](../android/README.md#dành-cho-teammate-làm-ui)). UI biết đang chạy hồ sơ xe nào qua `vehicle.profile` trong `hello`.
- Đặt app UI làm ứng dụng **Home** (Settings → Apps → Default apps → Home app) để Pi bật lên là vào thẳng màn hình luyện tập.
- Gateway tự chạy nhờ `BootReceiver` và service `START_STICKY`, không cần mở app OBD Gateway. Điều kiện:
  - app đã được mở **ít nhất một lần** sau khi cài (script đã làm);
  - đã tick "Tự chạy khi Raspberry Pi khởi động".

## 10. Đo số liệu cho chương Thực nghiệm

```bat
adb forward tcp:8765 tcp:8765
python main.py soak --url ws://127.0.0.1:8765 --minutes 60
```
Kết quả gồm:
- tần số `state`, khoảng trống giữa hai bản tin, seq bị nhảy, số lần kết nối lại;
- số lần interlock đổi trạng thái, số event, tỉ lệ `valid`.

Lưu ý: số "độ trễ" trong báo cáo `soak` chỉ đúng khi client và gateway chạy trên **cùng một máy**, vì đồng hồ của Pi và laptop lệch nhau. Muốn đo độ trễ đầu-cuối (đạp phanh → UI) thì dùng camera 240 fps.

`get_status` (nút trên app, hoặc lệnh WebSocket) cho biết:
- `fps` (frame CAN/s), `decode_errors`, `buffer_full`, `round_ms` (chu kỳ poll);
- `signal_age_s`, `service_restarts`;
- `vehicle_profile` (hồ sơ xe đang chạy).

## 11. Xử lý sự cố

| Hiện tượng | Nguyên nhân thường gặp | Cách xử lý |
|---|---|---|
| "Chưa chọn Vgate: MAC ... không hợp lệ" | Chưa chọn thiết bị | Bấm "Chọn thiết bị" |
| "Chưa cấp quyền Bluetooth" | Thiếu `BLUETOOTH_CONNECT` | Nút cấp quyền, hoặc `adb shell pm grant ...` |
| "Không kết nối được Vgate ... (SPP, SPP insecure, kênh 1)" | Vgate chưa có điện, chưa ghép đôi, hoặc điện thoại đang chiếm | Bật khoá điện, ghép đôi lại, tắt Bluetooth điện thoại |
| Link `no_data`, "ECU không trả lời" | Xe tắt máy, khoá điện OFF | Nổ máy. Gateway tự kết nối lại với backoff 1 → 15 s |
| `buffer_full` tăng nhanh | Nghe quá nhiều ID qua Bluetooth | Thu hẹp `decoder.signals` / `monitor_ids`, xem [VGATE_ICAR_PRO_2S.md](VGATE_ICAR_PRO_2S.md) |
| "Lỗi config: ..." | YAML sai / key lạ | Sửa đúng dòng được báo. Gateway không tự lặp lại khi gặp lỗi config |
| "Lỗi config: hồ sơ xe ... " | Hồ sơ xe chọn tay bị lỗi | Sửa hoặc nhập lại file. Ở chế độ tự nhận, hồ sơ lỗi bị bỏ qua (chạy OBD chung) tới lần Start sau |
| Tự nhận không đổi hồ sơ | Không đọc được VIN (một số xe không trả 09 02), hoặc hồ sơ adapter tắt `read_vehicle_info` | Chọn tay hồ sơ xe trong ô "Xe" |
| Không thấy nút **Nhập file** mở được trình chọn file | Thiếu app Files (DocumentsUI) | `adb push` thẳng vào `obdpi/vehicles/` (mục 7) |
| Không tự chạy sau khi khởi động lại | Chưa mở app lần nào sau khi cài, hoặc chưa tick tự chạy | Mở app một lần, tick "Tự chạy khi Raspberry Pi khởi động" |
| UI không kết nối được `ws://127.0.0.1:8765` | App UI thiếu quyền `INTERNET` hoặc chưa cho phép cleartext | Xem [android/README.md](../android/README.md#dành-cho-teammate-làm-ui) |
| Xem log chi tiết | | `adb logcat -s obdpi`, hoặc khung "Log gần nhất" trên app |
