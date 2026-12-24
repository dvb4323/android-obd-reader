# Cài đặt trên Raspberry Pi 4 chạy Raspberry Pi OS (PHƯƠNG ÁN DỰ PHÒNG)

> **Nền chính của đề tài là Android**: xem [ANDROID_SETUP.md](ANDROID_SETUP.md) (AOSP 16 hoặc LineageOS 23.2 + app OBD Gateway).
> Chỉ dùng tài liệu này khi Android trên Pi gặp sự cố không khắc phục được (ví dụ Bluetooth SPP), hoặc khi cần SocketCAN (Path C: đấu dây USB-CAN). Bản Python phát cùng hợp đồng v1, nên UI không phải sửa.

## 1. Hệ điều hành
- **Raspberry Pi OS 64-bit (Bookworm)**, ghi thẻ bằng Raspberry Pi Imager. Trong Imager, bật sẵn SSH, đặt user/password và WiFi.
- Dev từ Windows: dùng **VS Code + Remote-SSH** (`ssh <user>@<pi>.local`).

## 2. Cài obdpi
```bash
git clone <repo-của-bạn> ~/ODB_Pi && cd ~/ODB_Pi
bash scripts/setup_pi.sh                    # cài apt + venv + obdpi + systemd (chưa start)
```

## 3. Pair Vgate iCar Pro 2S (PIN 1234)
Cắm Vgate vào cổng OBD, bật khoá điện hoặc nổ máy, rồi chạy:
```bash
bluetoothctl
  power on
  agent on
  default-agent
  scan on                 # chờ thấy "Android-Vlink" và ghi lại MAC, ví dụ 8C:DE:52:xx:xx:xx
  scan off
  pair 8C:DE:52:xx:xx:xx  # nhập PIN 1234 khi được hỏi
  trust 8C:DE:52:xx:xx:xx # để tự kết nối lại sau khi reboot
  quit
```
> Đừng chạy lệnh `connect` trong `bluetoothctl`. obdpi tự mở kết nối RFCOMM. Nếu điện thoại đang kết nối Vgate thì phải ngắt điện thoại trước.

Sau đó điền MAC vào `config/vgate_icar_pro_2s.yaml`, mục `transport.elm.link.mac`.

## 4. Phase 0 trên Pi (nếu chưa làm trên Windows)
```bash
.venv/bin/python main.py probe --rfcomm 8C:DE:52:xx:xx:xx --channel auto
```

## 5. Chạy
```bash
# chạy tay để xem log
.venv/bin/python main.py run -c config/vgate_icar_pro_2s.yaml
# hoặc chạy dạng service (tự chạy khi Pi khởi động, tự restart khi lỗi)
sudo systemctl start obdpi
journalctl -u obdpi -f
```
Kiểm tra nhanh từ laptop cùng mạng: mở `examples/web_monitor.html` và nhập `ws://<ip-pi>:8765`.

## 6. Phương án dây (SocketCAN)
- **USB-CAN (CANable / candleLight, driver `gs_usb`)**: cắm là chạy, có sẵn interface `can0`.
- **MCP2515 HAT**: thêm vào `/boot/firmware/config.txt`, ví dụ
  `dtparam=spi=on` và `dtoverlay=mcp2515-can0,oscillator=12000000,interrupt=25` (giá trị **theo thạch anh và chân của board**, xem tài liệu nhà sản xuất HAT).
- Bật ở chế độ **chỉ nghe**: `bash scripts/can0_up.sh` (500 kbit/s, `listen-only on`). Sau đó chạy `.venv/bin/python main.py run -c config/socketcan.yaml`.
- Đấu nối: OBD chân **6 = CAN-H**, **14 = CAN-L**, **4/5 = GND**. **Không** nối chân 16 (+12V) vào board.

## 7. Nguồn điện và độ bền khi gắn trên xe
- Dùng bộ hạ áp **12 V → 5 V/3 A** chất lượng tốt, hoặc adapter USB-C cho ô tô loại ≥15 W. Pi4 thiếu nguồn sẽ throttle và có thể làm hỏng thẻ SD.
- **Tắt máy an toàn:** dùng UPS HAT hoặc mạch báo ignition (ACC) để gọi `shutdown`. Rút điện đột ngột nhiều lần sẽ hỏng thẻ SD.
- Bật **Overlay File System (read-only root)** trong `raspi-config` → Performance. Đặt `logging.dir` trỏ ra USB riêng, ví dụ `/media/usb/obdpi-logs` (đường dẫn tuyệt đối). Nếu thư mục log không ghi được, obdpi vẫn chạy (không ghi log) và báo lỗi trong `get_status.log_error`.
- Log **tự dọn**: `logging.keep_mb` (mặc định 2000 MB) là tổng dung lượng tối đa, `logging.min_free_mb` giữ chỗ trống tối thiểu trên ổ. Chỉ file do obdpi tạo (`YYYYMMDD_HHMMSS...log/csv`, `probe_*.json`) mới bị xoá, file cũ nhất xoá trước. Đĩa vẫn đầy thì obdpi tạm ngừng ghi log, dữ liệu cho UI vẫn chạy.
- Pi không có RTC nên đồng hồ có thể sai khi không có mạng. Timestamp tương đối trong log vẫn đúng. Nếu cần giờ thật thì gắn thêm RTC.

## 8. Đo số liệu cho báo cáo (chạy trên Pi4)
```bash
.venv/bin/python main.py bench                       # năng lực xử lý pipeline (frame/s, µs/frame)
.venv/bin/python main.py soak --minutes 60           # chạy song song với service: tần số, khoảng trống, độ trễ, interlock
```
Báo cáo `soak_*.json` nằm trong `logs/`. Khi service chết vì lỗi lạ, obdpi thoát với mã 1 và systemd tự khởi động lại sau 3 s. Xem lịch sử bằng `journalctl -u obdpi --since today | grep -i "transport chết"`.

## 9. Màn hình cho chương trình tập lái
- Màn 7" DSI hoặc HDMI. UI của teammate chạy cùng Pi và kết nối `ws://127.0.0.1:8765`.
- Nếu UI là web: chạy Chromium ở chế độ kiosk (`chromium-browser --kiosk file:///home/<user>/ui/index.html`) và tự khởi động bằng systemd user service hoặc autostart.
