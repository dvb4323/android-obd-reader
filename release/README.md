# OBD Gateway 0.4.0: APK dựng sẵn

File `obdpi-gateway-0.4.0-debug.apk` là lớp dưới của hệ thống tập lái:
- đọc xe qua Vgate iCar Pro 2S (Bluetooth);
- kiểm tra an toàn (interlock);
- phát dữ liệu theo hợp đồng v1, 30 Hz, tại `ws://127.0.0.1:8765`.

App UI (`:trainer`) kết nối tới địa chỉ mặc định đó (`VehicleClient.DEFAULT_URL`). Vì vậy **phải cài gateway trên cùng máy với app UI**.

Thông số APK:
- Bản debug tự ký, cần Android 8.0+ (minSdk 26).
- Package `com.obdpi.gateway`, versionCode 4.
- SHA-256 `e0fd48fb3c893b94007173984565c87959ce5807cf69503f3ad2f9941d59e5c1`.

## 1. Cài đặt

| Máy | Cách cài |
|---|---|
| Điện thoại | 1. Trên GitHub, mở file `.apk` rồi bấm nút tải (Download raw file).<br>2. Mở file vừa tải và cho phép trình duyệt hoặc app Files "cài ứng dụng không rõ nguồn gốc".<br>3. Play Protect cảnh báo thì chọn **Vẫn cài đặt**. |
| Máy ảo Android Studio (API 34–36) | Kéo file `.apk` thả vào cửa sổ máy ảo, hoặc chạy `adb install -r obdpi-gateway-0.4.0-debug.apk`. |
| Pi 4 (AOSP 16) | Từ thư mục gốc repo, chạy `scripts\pi_install.bat <IP của Pi>`. Script cài cả `trainer-debug.apk` nếu đã build. |

Lỗi **"Xung đột gói"** hoặc `INSTALL_FAILED_UPDATE_INCOMPATIBLE` nghĩa là máy đang có bản gateway do máy khác build (khóa ký khác). Gỡ bản cũ rồi cài lại:
```bat
adb uninstall com.obdpi.gateway
```

## 2. Chạy thử không cần xe (xe giả lập)

1. Mở app **OBD Gateway**, bấm **Cấp quyền Bluetooth và thông báo**. Với xe giả lập chỉ cần quyền thông báo.
2. Hồ sơ chọn `mock.yaml`, rồi bấm **Start**. Thanh thông báo hiện `ws://127.0.0.1:8765 · …`.
3. Mở app UI, nó tự kết nối.
   - Xe giả lập chạy lặp một kịch bản 60 s: P → N, đánh lái, phanh, ga, vào D (interlock chặn), xi-nhan, nhả phanh tay (interlock chặn).
   - Các nút **Số D / Về N / Phanh / Xi-nhan T / Nhả p.tay / Reset** dùng để thử các ca biên.

Điều khiển bằng adb, không cần chạm màn hình:
```bat
adb shell am start-foreground-service -n com.obdpi.gateway/.GatewayService -a com.obdpi.gateway.START --es profile mock.yaml
adb shell am startservice -n com.obdpi.gateway/.GatewayService -a com.obdpi.gateway.STOP
```
Xem dữ liệu từ PC:
1. Chạy `adb forward tcp:8765 tcp:8765`.
2. Mở `examples/web_monitor.html`, hoặc chạy `python examples/trainer_console.py`.

## 3. Chạy trên xe thật

1. Cắm Vgate vào cổng OBD và bật chìa khóa. Vào Cài đặt → Bluetooth, ghép đôi `Android-Vlink` với PIN `1234`.
   - Vgate chỉ nhận **một** kết nối một lúc. Tắt các app OBD khác (Car Scanner, Torque…), và không để Pi kết nối cùng lúc.
2. Chọn trong app:
   - Hồ sơ: `vgate_icar_pro_2s.yaml`.
   - Xe: **Tự nhận (VIN + vân tay)**, **OBD chung**, hoặc chọn tay (ví dụ **Toyota Vios**). Sau khi dò xe bằng **Dò dữ liệu chẩn đoán** và lưu hồ sơ, chế độ Tự nhận chọn đúng hồ sơ đó mỗi lần cắm vào xe.
   - **Chọn thiết bị** → `Android-Vlink`.
3. Bấm **Start**.
4. Trên điện thoại: Cài đặt → Ứng dụng → OBD Gateway → Pin → **Không hạn chế**. Xiaomi bật thêm **Tự khởi động**. Nếu không, máy tắt gateway khi màn hình tắt.

Dữ liệu sẽ có những gì:
- **OBD chung** chỉ có vòng tua, tốc độ, ga. Không có cần số và phanh tay, nên `interlock.ok = false` với lý do `gear_unknown` / `parking_brake_unknown`. Đây là **thiết kế an toàn**: UI phải hiện "chưa an toàn" và không cho chạy bài.
- Hồ sơ **Toyota Vios** đọc cần số, phanh tay, vô-lăng, phanh, xi-nhan, dây an toàn, cửa bằng cách **nghe CAN**. Cách này cần adapter có lọc STN. **Với Vgate** thì adapter tràn bộ đệm (`BUFFER FULL` trên màn hình chính) và chỉ còn rpm. Các tín hiệu đó phải lấy bằng **hỏi–đáp chẩn đoán**: dò bằng nút **Dò dữ liệu chẩn đoán** (Hãng xe = Toyota), rồi dán dòng tìm được vào hồ sơ (`docs/REVERSE_ENGINEERING.md` §6.2). Hồ sơ **chưa được kiểm chứng trên xe thật** (xem `docs/VEHICLES.md`).

## 4. Bản 0.4.0 có gì mới với app UI

- Hợp đồng **vẫn là v1** (`docs/CONTRACT.md`). Chỉ thêm khóa:
  - `vehicle.profile` = `{"id","name"}` trong `hello` / `vehicle_info` / `get_vehicle_info`;
  - `vehicle_profile` trong `get_status`.

  `VehicleClient` trên nhánh `trainer` có `ignoreUnknownKeys = true`, nên **không cần sửa code**.
- Ở chế độ **Tự nhận (VIN + vân tay)**, gateway có thể tự khởi động lại (thường **một lần**, tối đa 3 lần mỗi lần Start) sau khi đọc VIN và vân tay, để chuyển sang hồ sơ xe khớp với xe.
  - WebSocket sẽ ngắt vài giây. `VehicleClient` tự nối lại (0,5 → 5 s).
  - Trong lúc đó `latest()` trả `null`, nên bài tập phải tạm dừng, đúng như quy tắc hiện có.

## 5. Sự cố thường gặp

| Hiện tượng | Kiểm tra |
|---|---|
| App UI không nhận dữ liệu | Gateway đã Start chưa (thanh thông báo có `ws://127.0.0.1:8765`)? App UI có quyền `INTERNET` và `android:usesCleartextTraffic="true"` không? |
| Không kết nối được Vgate | Đã ghép đôi chưa? Có app hoặc máy nào khác đang giữ kết nối không? Đã cấp quyền Bluetooth chưa? |
| Gateway tự tắt khi khóa màn hình | Chưa đặt Pin → Không hạn chế |
| Trên xe thật chỉ có vòng tua | Xem dòng `ELM … BUFFER FULL n` trên màn hình chính. Nếu `n` tăng liên tục, adapter không lọc kịp CAN: dùng poll chẩn đoán (mục 3) |
| Cần log | `adb logcat -s obdpi` |

Build lại từ mã nguồn (nhánh `bmw-uds`): xem `android/README.md`, lệnh `gradlew :gateway:assembleDebug`.
