# Cài đặt trên Raspberry Pi 4 chạy Android (nền chính)

Kết quả cuối cùng:
- Pi 4 chạy **LineageOS 23.2 (Android 16)**.
- App **OBD Gateway** tự chạy khi bật nguồn, kết nối **Vgate iCar Pro 2S** qua Bluetooth và phát dữ liệu ở `ws://127.0.0.1:8765`.
- App UI của teammate hiển thị trên màn hình HDMI (không dùng HMI của xe).

> Phương án dự phòng: nếu Android trên Pi gặp sự cố không khắc phục được (ví dụ Bluetooth SPP), dùng Raspberry Pi OS + bản Python theo [PI_SETUP.md](PI_SETUP.md). Hợp đồng v1 vẫn giữ nguyên, UI không phải sửa.

## 1. Phần cứng

| Thứ | Ghi chú |
|---|---|
| Raspberry Pi 4 | Tối thiểu 2 GB RAM (yêu cầu của bản LineageOS), nên dùng 4 GB |
| Thẻ microSD | 32 GB trở lên, loại A1/A2. Muốn nhanh và bền hơn thì boot từ SSD USB |
| Nguồn | 5 V / 3 A ổn định. Trên xe dùng bộ hạ áp 12→5 V tốt. Thiếu áp sẽ gây treo và hỏng thẻ |
| Màn hình HDMI | Phải báo EDID (hầu hết màn hình đều có). Mặc định 1920×1080 |
| Chuột + bàn phím USB | Chỉ cần lúc cài đặt. Phím tắt: F1 = Home, F2 = Back |
| Vgate iCar Pro 2S | Bluetooth Classic SPP, PIN `1234`, tên `Android-Vlink` |

## 2. Cài LineageOS 23.2 (KonstaKANG)

1. Tải `lineage-23.2-20260520-UNOFFICIAL-KonstaKANG-rpi4.zip` từ [konstakang.com/devices/rpi4/LineageOS23](https://konstakang.com/devices/rpi4/LineageOS23). Kiểm tra SHA-256 ghi trên trang, rồi giải nén ra file `.img`.
2. Ghi file `.img` vào thẻ bằng **Raspberry Pi Imager** (Choose OS → Use custom) hoặc balenaEtcher.
3. Cắm thẻ, màn hình, chuột, bàn phím rồi bật nguồn. Lần đầu khởi động hơi lâu.
4. Đổi độ phân giải (nếu cần) trong `/boot/resolution.txt` trên thẻ. Xoá file này thì dùng độ phân giải mặc định của màn hình.

Lưu ý về bản build này (ghi rõ trong báo cáo):
- Là bản **không chính thức** của KonstaKANG, và **đã ngừng phát triển** (bản cuối 20/05/2026). Dùng cho đồ án vẫn ổn vì image cố định, không cần cập nhật.
- Trang ghi **Bluetooth, Wi-Fi, HDMI, USB** hoạt động. SELinux ở chế độ permissive. Không hỗ trợ mã hoá userdata.
- Có thành phần giấy phép phi thương mại (CC BY-NC-SA 4.0), phù hợp mục đích học tập.

## 3. Bật ADB qua mạng (để cài app từ laptop)

1. Settings → About tablet → bấm **Build number** 7 lần để bật Developer options.
2. Settings → System → **Raspberry Pi settings** → bật **ADB**. Kết nối Pi vào cùng Wi-Fi hoặc LAN với laptop.
3. Trên laptop: `adb connect <ip-của-pi>` rồi `adb devices`.

## 4. Cài app OBD Gateway

Build APK theo [android/README.md](../android/README.md) (`gradlew :gateway:assembleDebug`), rồi chạy:
```bat
adb install -r gateway-debug.apk
adb shell pm grant com.obdpi.gateway android.permission.BLUETOOTH_CONNECT
adb shell pm grant com.obdpi.gateway android.permission.POST_NOTIFICATIONS
```
Cũng có thể cấp quyền ngay trong app bằng nút "Cấp quyền Bluetooth và thông báo".

## 5. Ghép đôi Vgate

1. Cắm Vgate vào cổng OBD, bật khoá điện hoặc nổ máy.
2. Settings → Connected devices → **Pair new device** → `Android-Vlink` → PIN **1234**.
3. **Chỉ một thiết bị được kết nối SPP mỗi lúc**: tắt Bluetooth của điện thoại hoặc app OBD khác đang dùng Vgate.

## 6. Cấu hình và chạy

Mở app **OBD Gateway**:
1. **Hồ sơ**: chọn `vgate_icar_pro_2s.yaml` (xe thật) hoặc `mock.yaml` (xe giả lập).
2. **Chọn thiết bị**: chọn `Android-Vlink`. MAC này ghi đè `link.mac` trong config.
3. Tick **Tự chạy khi Raspberry Pi khởi động**.
4. Bấm **Start**. Màn hình hiển thị trạng thái kết nối, interlock, giá trị tín hiệu và log gần nhất.

Trước Phase 2 (chưa có DBC của xe):
- chỉ có **rpm, tốc độ, bàn đạp ga** (qua PID);
- interlock báo `gear_unknown` và `parking_brake_unknown`. Đây là đúng thiết kế fail-safe.

## 7. Cập nhật config / DBC sau khi dò tín hiệu (Phase 2)

Có 2 cách:
- **Sửa trong repo** (`config/vgate_icar_pro_2s.yaml`, `dbc/vehicle.dbc`), build lại và cài APK. Khuyên dùng cách này vì file được quản lý bằng git.
- **Thử nhanh không cần build**: dùng `adb push`. Lưu ý trong Git Bash phải đặt `MSYS_NO_PATHCONV=1`, nếu không đường dẫn `/sdcard` sẽ bị đổi thành đường dẫn Windows.
  ```bat
  adb push dbc\vehicle.dbc /sdcard/Android/data/com.obdpi.gateway/files/obdpi/dbc/vehicle.dbc
  adb push config\vgate_icar_pro_2s.yaml /sdcard/Android/data/com.obdpi.gateway/files/obdpi/config/
  ```
  Sau đó bấm Stop rồi Start. File đã sửa tay sẽ **không** bị APK mới ghi đè, nên khi đã ổn định hãy đưa thay đổi về repo.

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

Định dạng log và markers giống hệt bản Python.

## 9. App UI của teammate và chế độ kiosk

- Cài APK UI. App UI kết nối `ws://127.0.0.1:8765` (xem [CONTRACT.md](CONTRACT.md) và [android/README.md](../android/README.md#dành-cho-teammate-làm-ui)).
- Đặt app UI làm ứng dụng **Home** (Settings → Apps → Default apps → Home app) để Pi bật lên là vào thẳng màn hình luyện tập.
- Gateway tự chạy nhờ `BootReceiver` và service `START_STICKY`, không cần mở app OBD Gateway.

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
- `signal_age_s`, `service_restarts`.

## 11. Xử lý sự cố

| Hiện tượng | Nguyên nhân thường gặp | Cách xử lý |
|---|---|---|
| "Chưa chọn Vgate: MAC ... không hợp lệ" | Chưa chọn thiết bị | Bấm "Chọn thiết bị" |
| "Chưa cấp quyền Bluetooth" | Thiếu `BLUETOOTH_CONNECT` | Nút cấp quyền, hoặc `adb shell pm grant ...` |
| "Không kết nối được Vgate ... (SPP, SPP insecure, kênh 1)" | Vgate chưa có điện, chưa ghép đôi, hoặc điện thoại đang chiếm | Bật khoá điện, ghép đôi lại, tắt Bluetooth điện thoại |
| Link `no_data`, "ECU không trả lời" | Xe tắt máy, khoá điện OFF | Nổ máy. Gateway tự kết nối lại với backoff 1 → 15 s |
| `buffer_full` tăng nhanh | Nghe quá nhiều ID qua Bluetooth | Thu hẹp `decoder.signals` / `monitor_ids`, xem [VGATE_ICAR_PRO_2S.md](VGATE_ICAR_PRO_2S.md) |
| "Lỗi config: ..." | YAML sai / key lạ | Sửa đúng dòng được báo. Gateway không tự lặp lại khi gặp lỗi config |
| UI không kết nối được `ws://127.0.0.1:8765` | App UI thiếu quyền `INTERNET` hoặc chưa cho phép cleartext | Xem [android/README.md](../android/README.md#dành-cho-teammate-làm-ui) |
| Xem log chi tiết | | `adb logcat -s obdpi`, hoặc khung "Log gần nhất" trên app |
