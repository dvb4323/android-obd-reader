# Nhịp lái 0.5.0: APK dựng sẵn, tất cả trong một

File `obdpi-nhiplai-0.5.0-debug.apk` gói **cả hệ thống tập lái vào một ứng dụng**:
- **Gateway** (lớp dưới): đọc xe qua Vgate iCar Pro 2S (Bluetooth), kiểm tra an toàn (interlock), phát dữ liệu theo hợp đồng v1, 30 Hz, tại `ws://127.0.0.1:8765`.
- **UI luyện tập "Nhịp lái"** (của teammate): chọn bài, chuẩn bị, luyện tập, chấm điểm, lịch sử. UI vẫn đọc xe qua hợp đồng v1 như trước.

Chỉ cần cài **một** APK này trên Pi. Không cần cài app UI riêng nữa.

Thông số APK:
- Bản debug tự ký, cần Android 8.0+ (minSdk 26). Đã chạy thử trên máy ảo Android 16 (API 36).
- Package `com.obdpi.gateway`, versionCode 5. Cài đè được lên bản 0.4.0 nếu bản đó build trên cùng máy.
- SHA-256 `b503433b1c9fe0988eee1685dc4deebab45ea50d8e4c576ba0782bc729294f74`.

## 1. Cài đặt

| Máy | Cách cài |
|---|---|
| Pi 4 (AOSP 16) | Từ thư mục gốc repo, chạy `scripts\pi_install.bat <IP của Pi>`. Script cài APK, cấp quyền, miễn tối ưu pin và mở app. |
| Điện thoại | Chép file `.apk` sang máy, mở nó và cho phép "cài ứng dụng không rõ nguồn gốc". Nếu Play Protect cảnh báo, chọn **Vẫn cài đặt**. |
| Máy ảo Android Studio (API 34–36) | Kéo file `.apk` thả vào cửa sổ máy ảo, hoặc chạy `adb install -r obdpi-nhiplai-0.5.0-debug.apk`. |

Lỗi **"Xung đột gói"** hoặc `INSTALL_FAILED_UPDATE_INCOMPATIBLE` nghĩa là máy đang có bản do máy khác build (khóa ký khác). Gỡ bản cũ rồi cài lại:
```bat
adb uninstall com.obdpi.gateway
```
Máy còn app UI riêng cũ (`com.obdpi.trainer`) thì nên gỡ đi (`adb uninstall com.obdpi.trainer`), để không có hai icon Nhịp lái.

## 2. Mở app: tự làm theo 3 bước

Trước lần đầu, ghép đôi Vgate một lần:
1. Cắm Vgate vào cổng OBD và bật khoá điện.
2. Vào Cài đặt → Bluetooth và ghép đôi `Android-Vlink` với PIN `1234`.

Sau đó bấm icon **Nhịp lái**:
1. **Quyền**: app tự xin quyền Bluetooth (Thiết bị ở gần) và quyền thông báo.
2. **Kết nối xe**: app tự bật Bluetooth, tự chọn Vgate và chạy gateway. Màn hình báo từng bước bằng ✓ / ✗ / …:

   | Bước | Lỗi thường gặp | App báo cách sửa |
   |---|---|---|
   | Quyền | Bị từ chối | Nút **Cấp quyền** / **Mở cài đặt ứng dụng** |
   | Bluetooth | Đang tắt | Nút **Bật Bluetooth** |
   | Vgate | Chưa ghép đôi / có nhiều thiết bị | Nút **Mở cài đặt Bluetooth** / **Chọn Vgate** |
   | Kết nối Vgate | Vgate chưa cắm, app khác đang giữ Vgate | "Kiểm tra Vgate đã cắm… tắt app OBD khác…" |
   | Xe | Khoá điện chưa bật | "Bật khoá điện (ON) hoặc nổ máy" |

   - App tự chọn Vgate theo MAC đã lưu, hoặc theo thiết bị **duy nhất** đã ghép đôi có tên giống adapter OBD.
   - Gateway chạy với hồ sơ `vgate_icar_pro_2s.yaml`, Xe = Tự nhận (VIN + vân tay).
   - Khi lỗi, app **ở lại** màn này, còn gateway tự thử lại ở nền. Kết nối được là app tự đi tiếp, không cần bấm gì.
3. **Luyện tập**: xe trả lời thì "Kết nối xe OK", và sau 1,5 s app tự vào màn **Chọn bài**.
   - Bấm Back từ đó sẽ về lại màn khởi động. Màn này có nút **Vào luyện tập**, và không tự vào lại.

Các nút khác trên màn khởi động:
- **Thử lại**: chạy lại gateway ngay, không chờ.
- **Chạy giả lập** / **Dùng xe thật**: thử không cần xe hay Bluetooth. Lần mở app sau sẽ thử xe thật trở lại.
- **Chẩn đoán**: màn hình OBD Gateway cũ. Ở đây bạn chọn hồ sơ / xe / Vgate bằng tay, xem dữ liệu sống, **Dò dữ liệu chẩn đoán**, và bật tự chạy khi Pi khởi động.

## 3. Chạy thử không cần xe

Mở app và bấm **Chạy giả lập**. App vào màn Chọn bài với nhãn "Kết nối · Mô phỏng".
- Xe giả lập chạy lặp một kịch bản 60 s: P → N, đánh lái, phanh, ga, vào D (interlock chặn), xi-nhan, nhả phanh tay (interlock chặn).
- Các nút **Số D / Về N / Phanh / Xi-nhan T / Nhả p.tay / Reset** nằm trong **Chẩn đoán**, dùng để thử các ca biên.

Điều khiển bằng adb:
```bat
adb shell am start -n com.obdpi.gateway/.SetupActivity
adb shell am start-foreground-service -n com.obdpi.gateway/.GatewayService -a com.obdpi.gateway.START --es profile mock.yaml
adb shell am startservice -n com.obdpi.gateway/.GatewayService -a com.obdpi.gateway.STOP
```
Xem dữ liệu từ PC:
1. Chạy `adb forward tcp:8765 tcp:8765`.
2. Mở `examples/web_monitor.html`, hoặc chạy `python examples/trainer_console.py`.

## 4. Trên xe thật: dữ liệu sẽ có những gì

- **OBD chung** chỉ có vòng tua, tốc độ, ga. Không có cần số và phanh tay, nên `interlock.ok = false` với lý do `gear_unknown` / `parking_brake_unknown`.
  - Đây là **thiết kế an toàn**: màn Chuẩn bị báo "chưa an toàn" và không cho bắt đầu bài.
- Cần số, phanh, phanh tay của BMW / Toyota phải dò **một lần** trên chính xe: **Chẩn đoán** → **Dò dữ liệu chẩn đoán** → lưu hồ sơ. Từ lần sau, chế độ Tự nhận chọn đúng hồ sơ đó.
  - Hướng dẫn: `docs/REVERSE_ENGINEERING.md` §6 và `docs/VEHICLES.md`.
- Hồ sơ **chưa được kiểm chứng trên xe thật**.
- Trên điện thoại: Cài đặt → Ứng dụng → Nhịp lái → Pin → **Không hạn chế**. Với Xiaomi, bật thêm **Tự khởi động**. Nếu không, máy sẽ tắt gateway khi màn hình tắt. Trên Pi, script đã làm việc này.

## 5. Với người làm UI (teammate)

- UI nằm ở module thư viện `android/trainer`. File code giữ nguyên chỗ, chỉ đổi `build.gradle.kts` và manifest.
- APK UI riêng để phát triển một mình (có test bench ở bản debug): `gradlew :trainer-app:installDebug`.
- Hợp đồng **vẫn là v1** (`docs/CONTRACT.md`). UI vẫn kết nối `ws://127.0.0.1:8765` qua `VehicleClient`.
- Ở chế độ Tự nhận, gateway có thể tự khởi động lại (thường **một lần**, tối đa 3 lần mỗi lần Start) để chuyển sang hồ sơ xe khớp với xe.
  - WebSocket ngắt vài giây, `VehicleClient` tự nối lại (0,5 → 5 s).
  - Trong lúc đó `latest()` trả `null`, nên bài tập phải tạm dừng.

## 6. Sự cố thường gặp

| Hiện tượng | Kiểm tra |
|---|---|
| Kẹt ở "Kết nối Vgate" | Vgate đã cắm và có đèn chưa? App OBD khác (Car Scanner, Torque…) có đang giữ Vgate không? Rút ra cắm lại. |
| "Xe không trả lời" | Bật khoá điện (ON) hoặc nổ máy |
| Gateway tự tắt khi khóa màn hình | Chưa đặt Pin → Không hạn chế |
| Trên xe thật chỉ có vòng tua | Vào Chẩn đoán xem dòng `ELM … BUFFER FULL n`. Nếu `n` tăng liên tục, dùng **Dò dữ liệu chẩn đoán** (mục 4) |
| Cần log | `adb logcat -s obdpi` |

Build lại từ mã nguồn (nhánh `all-in-one`): xem `android/README.md`, lệnh `gradlew :gateway:assembleDebug`.
