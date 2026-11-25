# ODB_Pi: obdpi vehicle gateway cho Raspberry Pi 4

Lớp dưới của hệ thống **tập lái trên màn hình riêng**. Raspberry Pi 4 kết nối Bluetooth với adapter OBD-II (**Vgate iCar Pro 2S**), đọc và **log bản tin CAN** trên xe thật, giải mã **góc vô-lăng, bàn đạp ga, phanh, cần số**, rồi phát cho chương trình tập lái (do teammate làm) qua **WebSocket JSON**. Kèm theo đó là **khóa an toàn**: chương trình chỉ được chạy khi xe nổ máy, đứng yên và để ở số N.

```
 Xe ── OBD-II ──┬─ Vgate iCar Pro 2S (Bluetooth SPP) ─┐
                └─ USB-CAN / CAN HAT (dây, dự phòng) ─┤
                                                     ▼
┌──────────────────────── obdpi (Python, systemd) — LỚP DƯỚI ────────────────────────┐
│ transports/ elm (monitor | poll | hybrid) · socketcan · replay · simulator         │
│      ▼ CanFrame / SignalUpdate                                                     │
│ logger (candump + markers) · decoder (DBC → tín hiệu chuẩn) · state + interlock    │
│      ▼                                                                             │
│ WebSocket ws://<pi>:8765  —  hợp đồng v1 (docs/CONTRACT.md)                         │
└────────────────────────────────────────────────────────────────────────────────────┘
                                                     ▼
                 Driving-trainer UI — TEAMMATE (Python/Pygame/Qt, web kiosk, Godot...)
```

## Phân vai và cách làm việc song song

Hai bên **không làm tuần tự** ("tôi làm xong rồi teammate mới làm"). Hai bên làm **song song quanh một hợp đồng** đã chốt từ đầu:

| | Bạn (lớp dưới, repo này) | Teammate (UI và thử thách) |
|---|---|---|
| Dựa vào | Xe thật, Vgate, Pi | **[docs/CONTRACT.md](docs/CONTRACT.md)** + `python main.py mock` |
| Việc chính | Phase 0 probe → reverse-engineer → `dbc/vehicle.dbc` → chạy ổn định trên Pi | Màn hình, logic thử thách, chấm điểm, xử lý interlock |
| Không cần | Biết UI làm bằng gì | Biết gì về ELM, CAN, DBC, Bluetooth |

Teammate **không import code nội bộ** của obdpi. Teammate chỉ dùng WebSocket, hoặc SDK [`src/obdpi/client.py`](src/obdpi/client.py). Vì vậy bạn có thể sửa ruột (đổi adapter, đổi DBC, đổi xe) mà UI không phải sửa gì. Simulator sinh CAN frame thật và đi qua **đúng pipeline** như xe thật, nên những gì UI chạy được với `mock` cũng sẽ chạy được trên xe.

## Bắt đầu nhanh (Windows hoặc Pi)

```bash
python -m venv .venv
.venv\Scripts\activate                # Pi/Linux: source .venv/bin/activate
pip install -e ".[dev]"
pytest                                # 49 test, khoảng 8 s, không cần phần cứng

python main.py                        # in danh sách lệnh
python main.py mock                   # xe giả lập + WebSocket ws://localhost:8765
#   mở examples/web_monitor.html bằng trình duyệt     -> xem dữ liệu, bấm nút giả lập số D...
#   python examples/trainer_console.py                -> khung chương trình tập lái mẫu
```

Muốn test driver ELM với một adapter giả lập khác (không phải xe giả lập của obdpi), dùng [ELM327-emulator](https://github.com/Ircama/ELM327-emulator):
```bash
pip install ELM327-emulator
python -m elm -n 35000 -s car                 # cửa sổ 1: emulator TCP
python main.py probe --tcp 127.0.0.1:35000    # cửa sổ 2
```

## Các lệnh

| Lệnh | Dùng khi |
|---|---|
| `python main.py probe --serial COM5` (Windows) / `--rfcomm <MAC>` (Pi) | **Phase 0**: kiểm tra adapter + xe, kết luận Path A/B/C |
| `python main.py record -c config/re_capture.yaml --label s1` | Ghi log CAN có nhãn để reverse-engineer |
| `python main.py analyze logs/x.log --markers logs/x_markers.csv` | Tìm byte ứng viên cho vô-lăng, phanh, ga, số |
| `python main.py replay logs/x.log -c config/vgate_icar_pro_2s.yaml` | Kiểm chứng DBC, cho teammate dev với dữ liệu thật |
| `python main.py run -c config/vgate_icar_pro_2s.yaml` | **Service chính trên Pi** (systemd: `scripts/setup_pi.sh`) |
| `python main.py mock` | Teammate dev UI |

Chạy `python main.py` không kèm lệnh để xem danh sách lệnh, `python main.py <lệnh> -h` để xem tham số. `python main.py --version` cho biết bản đang chạy (hữu ích khi kiểm tra Pi). Hai cách gọi `python -m obdpi <lệnh>` và `obdpi <lệnh>` (sau `pip install -e .`) chạy cùng một chương trình.

## Chương trình bắt đầu từ đâu (main)

Điểm vào duy nhất là **[`main.py`](main.py)** ở thư mục gốc, tương đương `main.c` bên MCU. Python được thông dịch nên không có bước biên dịch hay nạp: trên Pi, systemd gọi thẳng `.venv/bin/python main.py run -c <config>` mỗi khi khởi động ([systemd/obdpi.service](systemd/obdpi.service)).

```
main.py                    main(): kiểm tra Python + thư viện → gọi CLI
 └─ src/obdpi/cli.py       main(): đọc lệnh (run/mock/probe/...) → load_config(file yaml)
     └─ src/obdpi/app.py   App(cfg): tạo và nối các khối · App.run(): vòng lặp chính
         ├─ transports/    đọc dữ liệu: Vgate (Bluetooth) | SocketCAN | replay | simulator
         ├─ logger.py      ghi log CAN + CSV
         ├─ decoder.py     CAN frame → tín hiệu (dbc/*.dbc)
         ├─ state.py       trạng thái xe · interlock.py: khóa an toàn
         └─ publisher.py   WebSocket ws://<pi>:8765 → UI của teammate
```

UI và thử thách của teammate là **một chương trình riêng, có `main` riêng**, ví dụ `ui/main.py` (Python) hoặc `ui/index.html` (web). Hai chương trình chỉ nói chuyện qua WebSocket.

## Cấu trúc
```
main.py                ĐIỂM VÀO CHƯƠNG TRÌNH: python main.py <lệnh>
src/obdpi/
  elm/link.py          RFCOMM (Pi) · serial COM (Windows) · TCP (emulator, adapter WiFi)
  elm/protocol.py      driver ELM327 v2.3 + STN: init, query ISO-TP, monitor có filter, chặn lệnh ghi
  obd/                 PID Mode 01, DTC Mode 03, VIN Mode 09 (port từ app Android)
  transports/          elm · socketcan · replay · simulator (cùng interface Transport)
  decoder.py           DBC (cantools) → tín hiệu chuẩn theo mapping trong config
  state.py             trạng thái + valid/stale + event · interlock.py: khóa an toàn
  publisher.py         WebSocket server · client.py: SDK cho teammate
  logger.py            candump log + markers + CSV tín hiệu
  cli.py · app.py      đọc lệnh · lắp ráp và chạy pipeline
  probe.py · analyze.py
config/                mock · vgate_icar_pro_2s · re_capture · socketcan
dbc/                   sim_vehicle.dbc (xe giả lập) · vehicle.dbc (xe thật, điền sau Phase 2)
docs/                  CONTRACT · VGATE_ICAR_PRO_2S · PI_SETUP · REVERSE_ENGINEERING
examples/              trainer_console.py · web_monitor.html
scripts/ systemd/      cài đặt Pi, bật can0 listen-only, service
tests/                 fake ELM327 mức byte + test cho từng lớp
```

## Tận dụng gì từ `smart-obd-android`

| Android (Kotlin) | obdpi (Python) |
|---|---|
| `ObdJavaApiDataSource.initElm()` (ATE0, ATL0, ATH0, ATST, ATSP0) | `elm/protocol.py` `Elm327.initialize()`: giữ chuỗi lệnh, **đổi ATH0 → ATH1** để thấy CAN ID, thêm ATZ, ATS0, ATCAF, ATAT, nhận diện STN |
| RFCOMM SPP + fallback secure/insecure | `elm/link.py` `RfcommLink` (BlueZ socket, `channel: auto`) |
| Công thức của `SpeedCommand`, `RPMCommand`, `EngineCoolantTemperatureCommand`, `AirIntakeTemperatureCommand`, `ThrottlePositionCommand`, `ModuleVoltageCommand` | `obd/pids.py` (thêm 0x49, 0x4A, 0x5A cho bàn đạp ga) |
| `TroubleCodesCommand` + `updateDtcFromString` + `DtcInfo` + `dtc_p0xx_fr.json` | `obd/dtc.py` + `data/dtc_p0xx_fr.json` |
| `VinDecoder` / `VinYearResolver` + `wmi.json`, `plant_codes.json`, `kia_vds.json` | `obd/vin.py` (dùng thuật toán năm theo chu kỳ 30 năm) |
| Interface `ObdDataSource` | `transports/base.py` `Transport` (đẩy event thay vì gọi hàm đọc) |
| `BluetoothConnectionState` + `StateFlow` | `models.LinkState` + `state.VehicleStateStore` |
| Hai ViewModel poll tuần tự ~13 lệnh mỗi vòng | `transports/elm.py`: monitor CAN có filter, poll có lịch `every`, hybrid |

**Lỗi đã sửa khi port** (không mang sang):
- Kết nối thất bại vẫn đặt `isConnected = true`.
- Đọc DTC 2 lần mỗi vòng 100 ms.
- 3 instance data source cùng mở socket SPP.
- `readModuleVoltageNoUnit` trả về giá trị có đơn vị.
- Tên thiết bị hard-code `"MAROUANPC"`.
- Không có reconnect.
- ~0,5–1 Hz mỗi tín hiệu.

**Không dùng:** UI Compose, `geminianalysis/` (LLM), Hilt.

## Vì sao không dùng AOSP
Build AOSP cần máy host Linux mạnh (Windows không build được). Pi4 cũng không phải target chính thức, và quan trọng nhất là AOSP **không giải quyết bài toán CAN**. Raspberry Pi OS + Python có sẵn BlueZ, SocketCAN, `python-can`, `cantools`, systemd, và dev được qua SSH từ Windows. Chi tiết trong phân tích ban đầu.

## Trạng thái

- [x] Driver ELM327/Vgate: init, query ISO-TP, monitor có filter (ELM + STN), tự khởi động lại khi `BUFFER FULL`, chặn lệnh ghi
- [x] Transport: Bluetooth RFCOMM, COM, TCP, SocketCAN, replay, simulator, có reconnect với backoff
- [x] Decoder DBC, state valid/stale, event, interlock N/P + đứng yên + nổ máy
- [x] WebSocket hợp đồng v1, SDK client, ví dụ cho teammate, web monitor
- [x] probe (Phase 0), record + markers, analyze (Phase 2)
- [x] Test: 49 test (fake ELM327 mức byte, simulator → log → replay, WebSocket end-to-end), đã kiểm chứng thêm với ELM327-emulator của bên thứ ba
- [ ] **Phase 0 trên xe thật** với Vgate: `python main.py probe` (việc tiếp theo của bạn)
- [ ] Phase 2: điền `dbc/vehicle.dbc` + `decoder.signals` (vô-lăng, phanh, ga, số)
- [ ] Đo thực tế trên Pi4: độ trễ frame → WebSocket (mục tiêu < 50 ms), soak test 60 phút
- [ ] Nguồn điện trên xe + tắt máy an toàn + overlay FS (docs/PI_SETUP.md)

## An toàn
- obdpi **chỉ đọc**. Code chặn mọi service ghi (xoá DTC, ghi DID, IO control, routine, session/security), SocketCAN chạy `listen-only`.
- Interlock **fail-safe**: thiếu dữ liệu thì coi là không an toàn. UI bắt buộc dừng thử thách khi `interlock.ok = false`.
- Đạp ga ở số N làm vọt vòng tua. Thử thách nên có giới hạn, có cảnh báo `rpm_high`, và luôn có người hướng dẫn ngồi cạnh.

## Ghi công
Phần logic ELM/OBD và dữ liệu JSON (DTC, VIN) được port từ **smart-obd-android** của Marouen Klai, dự án công bố cho mục đích học tập và portfolio. Tác giả gốc không cho phép phát hành lên store, gắn thương hiệu mới để phân phối như sản phẩm riêng, hoặc thương mại hoá khi chưa xin phép. Repo này dùng cho đồ án học tập. Nếu public repo, hãy giữ phần ghi công này.
