# ODB_Pi: gateway dữ liệu xe cho hệ thống tập lái (Android trên Raspberry Pi 4)

Lớp dưới của hệ thống **tập lái trên màn hình riêng**. Raspberry Pi 4 chạy **Android** (AOSP 16; LineageOS 23.2 cũng được), kết nối Bluetooth với adapter OBD-II **Vgate iCar Pro 2S**, đọc và **log bản tin CAN** của xe thật, giải mã **góc vô-lăng, phanh, ga, cần số, phanh tay, xi-nhan, dây an toàn, cửa**, rồi phát cho app luyện tập (do teammate làm) qua **WebSocket JSON**.

Kèm theo là **khóa an toàn**: thử thách chỉ được chạy khi xe **nổ máy, đứng yên, ở số N** và (xe số tự động) **đã kéo phanh tay**.

```
 Xe (số tự động) ── OBD-II ── Vgate iCar Pro 2S ── Bluetooth SPP ──┐
                                                                  ▼
┌──────────── Raspberry Pi 4 · AOSP 16 (Android 16) ─────────────────────────────────────┐
│ app "OBD Gateway" (android/) — PHẦN CỦA BẠN                                            │
│   foreground service · tự chạy khi bật nguồn · tự khởi động lại khi lỗi                │
│   ELM327 (monitor | poll | hybrid) → DBC → state + interlock → log candump             │
│   WebSocket ws://127.0.0.1:8765 — hợp đồng v1 (docs/CONTRACT.md), 30 Hz                │
│                                   ▼                                                    │
│ app UI luyện tập + thử thách — TEAMMATE (dùng SDK android/client), màn hình HDMI       │
└────────────────────────────────────────────────────────────────────────────────────────┘
 Laptop (Python, repo này): probe · record · analyze --rank (dò tín hiệu) · mock · soak
```

## Repo gồm 2 phần

| Phần | Ngôn ngữ | Chạy ở đâu | Dùng để |
|---|---|---|---|
| **[`android/`](android/README.md)** | Kotlin | **Pi4 Android** (và máy ảo Android) | **Sản phẩm chính**: gateway + SDK cho UI teammate |
| `src/obdpi/` + `main.py` | Python | Laptop Windows (và Raspberry Pi OS: dự phòng) | Dò tín hiệu (Phase 0/2), xe giả lập trên PC, đo độ ổn định, bản tham chiếu cho test |

Hai bản đọc **cùng** `config/*.yaml`, `vehicles/*.yaml`, `dbc/*.dbc`, ghi **cùng** định dạng log, và phát **cùng** hợp đồng v1. Điều này được bảo đảm bằng test: cả hai đối chiếu với [`docs/contract_v1.json`](docs/contract_v1.json), và DBC Kotlin được đối chiếu với vector của cantools.

## Phân vai và làm việc song song

| | Bạn (lớp dưới, repo này) | Teammate (UI và thử thách) |
|---|---|---|
| Dựa vào | Xe thật, Vgate, Pi4 Android, laptop | **[docs/CONTRACT.md](docs/CONTRACT.md)** + xe giả lập (app hồ sơ `mock.yaml`, hoặc `python main.py mock`) |
| Việc chính | Phase 0 probe → dò tín hiệu → `dbc/vehicle.dbc` → chạy ổn định trên Pi | App UI (launcher), logic thử thách, chấm điểm, hiển thị lý do interlock |
| Không cần | Biết UI làm thế nào | Biết gì về ELM, CAN, DBC, Bluetooth |

Teammate **chỉ dùng WebSocket hoặc SDK** ([Kotlin](android/client/src/main/kotlin/com/obdpi/client/VehicleClient.kt), [Python](src/obdpi/client.py)). Vì vậy bạn có thể đổi adapter, đổi DBC, đổi xe mà UI không phải sửa gì. Xe giả lập sinh CAN frame thật và đi qua **đúng pipeline** như xe thật.

## Bắt đầu nhanh

**Android (gateway thật):**
- **APK dựng sẵn, tất cả trong một** (gateway + UI luyện tập "Nhịp lái"): [release/obdpi-nhiplai-0.5.0-debug.apk](release/obdpi-nhiplai-0.5.0-debug.apk), bản debug tự ký, Android 8.0+, cài được lên điện thoại, máy ảo hoặc Pi. Mở app là tự xin quyền, tự kết nối xe (báo từng bước) rồi vào luyện tập. Hướng dẫn: [release/README.md](release/README.md).
- Build và chạy trên máy ảo: xem [android/README.md](android/README.md).
- Cài lên Pi4 (AOSP 16): xem [docs/ANDROID_SETUP.md](docs/ANDROID_SETUP.md), hoặc `scripts\pi_install.bat <IP của Pi>` sau khi build.
- Nhiều hãng xe: mỗi xe một hồ sơ `vehicles/<id>.yaml`, tự nhận theo VIN, thêm xe không cần build lại: xem [docs/VEHICLES.md](docs/VEHICLES.md).

> ⚠ Trên Windows, đường dẫn có dấu tiếng Việt làm Gradle lỗi. Hãy để repo trong thư mục không dấu, ví dụ `D:\Thesis\Final_Thesis\ODB_Pi`.

```bat
cd /d D:\Thesis\Final_Thesis\ODB_Pi\android
gradlew :core:test :client:test :gateway:assembleDebug     :: 107 test + APK
```

**Python (laptop):**
```bash
python -m venv .venv
.venv\Scripts\activate                # Linux: source .venv/bin/activate
pip install -e ".[dev]"
pytest                                # 171 test, ~30 s, không cần phần cứng
python main.py mock                   # xe giả lập + ws://localhost:8765 (cùng kịch bản với app Android)
#   examples/web_monitor.html  ·  python examples/trainer_console.py
```

## Các lệnh Python (trên laptop)

| Lệnh | Dùng khi |
|---|---|
| `python main.py probe --serial COM5` | **Phase 0**: kiểm tra adapter + xe, kết luận Path A/B/C |
| `python main.py record -c config/re_capture.yaml --label s1` | Ghi log CAN có nhãn để dò tín hiệu. Trên Android: hồ sơ `re_capture.yaml` + nút "Đánh dấu" |
| `python main.py analyze logs/x.log --markers logs/x_markers.csv --rank` | Xếp hạng trường ứng viên: vô-lăng, phanh, ga, xi-nhan, **cần số P/R/N/D** (nhãn `gear_*`) + gợi ý `SG_` / `map:` |
| `python main.py replay logs/x.log -c config/vgate_icar_pro_2s.yaml` | Kiểm chứng DBC với log thật. Trên Android: nút "Phát lại log" |
| `python main.py mock` | Teammate dev UI trên PC |
| `python main.py soak --url ws://127.0.0.1:8765 --minutes 60` | Đo độ ổn định của gateway (Android qua `adb forward tcp:8765 tcp:8765`) |
| `python main.py bench` | Đo năng lực xử lý pipeline (frame/s) |
| `python main.py run -c config/vgate_icar_pro_2s.yaml` | Gateway Python: Raspberry Pi OS (dự phòng, [PI_SETUP.md](docs/PI_SETUP.md)) |
| `python main.py run -c config/vgate_icar_pro_2s.yaml --vehicle auto` | Đọc VIN rồi ghép hồ sơ xe khớp nhất (`--vehicle <id>` để chọn tay, `generic` = chỉ PID chuẩn) |
| `python main.py vehicles --vin <VIN> --check` | Liệt kê hồ sơ xe, xem VIN khớp hồ sơ nào, ghép thử mọi hồ sơ |
| `python main.py udsscan --serial COM5` | Dò DID BMW (xe có gateway chặn bus). `--analyze x.json --save-vehicle "Tên xe"` = lưu thành hồ sơ xe |

## Cấu trúc
```
android/               ★ SẢN PHẨM CHÍNH (Gradle, mở bằng Android Studio)
  core/                lõi Kotlin thuần: hợp đồng, config, DBC, ELM327, transport, state, interlock, log, WebSocket
  client/              SDK cho UI teammate + ví dụ chấm thử thách
  gateway/             app Android: service, Bluetooth RFCOMM, tự khởi động, màn hình chẩn đoán
config/                hồ sơ ADAPTER: mock · vgate_icar_pro_2s · re_capture · socketcan   (dùng chung Python + Android)
vehicles/              hồ sơ XE (một app cho nhiều hãng xe, tự nhận theo VIN): bmw_fg · ... (docs/VEHICLES.md)
dbc/                   sim_vehicle.dbc (xe giả lập số tự động) · vehicle.dbc (xe thật, điền sau Phase 2)
docs/                  REQUIREMENTS_ANALYSIS · CONTRACT (+ contract_v1.json) · VEHICLES · ANDROID_SETUP · REVERSE_ENGINEERING
                       VGATE_ICAR_PRO_2S · PI_SETUP (dự phòng)
main.py, src/obdpi/    bộ công cụ Python (probe, record, analyze, mock, soak, bench) + gateway Python
examples/              trainer_console.py · web_monitor.html
tests/                 test Python (fake ELM327 mức byte, đầu-cuối WebSocket, đồng bộ hợp đồng...)
scripts/               pi_install.bat (cài APK lên Pi Android qua ADB) · setup_pi.sh, can0_up.sh (Pi OS dự phòng)
systemd/               chỉ cho phương án dự phòng Raspberry Pi OS
```

## Tận dụng gì từ `smart-obd-android`

| Android gốc (Kotlin) | Bản này |
|---|---|
| `ObdJavaApiDataSource.initElm()` (ATE0, ATL0, ATH0, ATST, ATSP0) | `Elm327.initialize()` (Kotlin + Python): giữ chuỗi lệnh, **đổi ATH0 → ATH1** để thấy CAN ID, thêm ATZ, ATS0, ATCAF, ATAT, nhận diện STN |
| RFCOMM SPP + fallback secure/insecure | `BluetoothRfcommLink`: secure → insecure → kênh cố định, có timeout, **báo lỗi thật** khi thất bại |
| Công thức `SpeedCommand`, `RPMCommand`, `EngineCoolantTemperatureCommand`... | `obd/Obd.kt`, `obd/pids.py` (thêm 0x49, 0x4A, 0x5A cho bàn đạp ga) |
| `TroubleCodesCommand` + `DtcInfo` + `dtc_p0xx_fr.json` | `Dtc` / `DtcDatabase` (dùng chung file JSON) |
| `VinDecoder` / `VinYearResolver` + `wmi.json`, `plant_codes.json`, `kia_vds.json` | `Vin` (thuật toán năm theo chu kỳ 30 năm) |
| `BluetoothConnectionState` + `StateFlow` | `LinkState` + `VehicleStateStore`; phía UI là `VehicleClient.snapshots: StateFlow` |
| Hai ViewModel poll tuần tự ~13 lệnh mỗi vòng | `ElmTransport`: monitor CAN có filter, poll có lịch `every`, hybrid |

**Lỗi của bản gốc đã sửa khi port** (không mang sang):
- Kết nối thất bại vẫn đặt `isConnected = true`.
- Đọc DTC 2 lần mỗi vòng 100 ms.
- 3 instance data source cùng mở socket SPP.
- Giá trị trả về kèm đơn vị.
- Tên thiết bị hard-code.
- Không có reconnect.
- ~0,5–1 Hz mỗi tín hiệu.

## Trạng thái

- [x] **Nền Android**: app OBD Gateway (Kotlin, 3 module), chạy trên máy ảo Android 16:
  - service foreground `connectedDevice`, tự chạy khi khởi động, tự khởi động lại khi lỗi;
  - xe giả lập 29,85 Hz, 0 seq bị nhảy trong 90 s;
  - ELM327 qua TCP với ELM327-emulator: VIN, PID, 20 171 lần poll không lỗi.
- [x] Driver ELM327/Vgate:
  - init, query ISO-TP, monitor có filter (ELM + STN), tự khởi động lại khi `BUFFER FULL`;
  - chặn lệnh ghi;
  - parse theo độ rộng ID của protocol (chống frame giả do Bluetooth).
- [x] Bộ đọc DBC Kotlin cho kết quả khớp cantools (Intel/Motorola, có dấu, multiplex, ID 29-bit).
- [x] **Xe số tự động**:
  - interlock chỉ cho số N, máy nổ, đứng yên, phanh tay kéo; fail nhanh / phục hồi chậm;
  - xe giả lập theo đúng thao tác số tự động;
  - `analyze --rank` tìm cần số P/R/N/D.
- [x] Hợp đồng v1 dùng chung cho 2 bản (`contract_v1.json` + test); SDK Kotlin + Python; ví dụ chấm thử thách.
- [x] **Nhiều hãng xe**: hồ sơ xe `vehicles/<id>.yaml` ghép lên hồ sơ adapter, tự nhận theo VIN, nhập file trên app; file xe không chạm được interlock.
- [x] Dò DID BMW (UDS 0x22, địa chỉ mở rộng) ngay trên Pi, lưu kết quả thành hồ sơ xe.
- [x] Test: 159 test Android (core + client 107, UI luyện tập 46, màn hình khởi động 6) + 171 test Python.
- [ ] **Phase 0 trên xe thật** với Vgate: `python main.py probe`.
- [ ] Chạy OBD Gateway trên Pi4 (AOSP 16, đã flash) với Vgate thật (rủi ro K1, [REQUIREMENTS_ANALYSIS](docs/REQUIREMENTS_ANALYSIS.md)).
- [ ] Phase 2: `dbc/vehicle.dbc` + `decoder.signals` (vô-lăng, phanh, ga, cần số, phanh tay, xi-nhan, dây an toàn, cửa).
- [ ] Đo trên Pi4: `soak --minutes 60`, độ trễ đầu-cuối bằng camera.
- [ ] Tích hợp với app UI của teammate trên Pi (kiosk).

## An toàn
- **Chỉ đọc**: code chặn mọi service ghi (xoá DTC, ghi DID, IO control, routine, session/security) ở cả hai bản.
- Interlock **fail-safe**:
  - thiếu dữ liệu thì coi là không an toàn;
  - UI bắt buộc dừng thử thách khi `interlock.ok = false`;
  - hỏng thì dừng ngay, nhưng chỉ cho chạy lại sau 1 s ổn định.
- **Xe số tự động ở N không có chốt giữ xe như ở P**: config xe thật bắt buộc kéo phanh tay. Lúc chuyển số luôn đạp phanh.
- Đạp ga ở số N làm vọt vòng tua. Thử thách nên có giới hạn, có cảnh báo `rpm_high`, và luôn có người hướng dẫn ngồi cạnh.

## Ghi công
Phần logic ELM/OBD và dữ liệu JSON (DTC, VIN) được port từ **smart-obd-android** của Marouen Klai, dự án công bố cho mục đích học tập và portfolio. Tác giả gốc không cho phép:
- phát hành lên store;
- gắn thương hiệu mới để phân phối như sản phẩm riêng;
- thương mại hoá khi chưa xin phép.

Repo này dùng cho đồ án học tập. Nếu public repo, hãy giữ phần ghi công này. Thư viện dùng trong app Android:
- [Java-WebSocket](https://github.com/TooTallNate/Java-WebSocket) (MIT);
- [snakeyaml-engine](https://bitbucket.org/snakeyaml/snakeyaml-engine) (Apache 2.0);
- OkHttp, kotlinx.coroutines, kotlinx.serialization (Apache 2.0).
