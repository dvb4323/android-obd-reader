# Reverse-engineer vô-lăng / ga / phanh / cần số (Phase 2)

Mục tiêu: điền `dbc/vehicle.dbc` và `decoder.signals` trong config. Xe VinFast và nhiều xe khác **không có DBC công khai** (opendbc), nên phải tự tìm.

## 0. An toàn khi ghi log
- Xe **đứng yên**, **kéo phanh tay**, cần số **P/N**, có người ngồi ghế lái. Mọi thao tác đều làm khi xe không lăn bánh.
- Lúc chuyển số P→R→N→D thì **giữ chân phanh**.
- obdpi chỉ nghe (monitor) hoặc gửi request đọc. Nó không bao giờ ghi gì lên bus.

## 1. Ghi log có nhãn
```bash
python -m obdpi record -c config/re_capture.yaml --label session1
```
Mỗi khi bắt đầu một thao tác, gõ nhãn rồi Enter. Ví dụ:

|         Nhãn        |             Thao tác (mỗi thao tác 10–20 s)                             |
|---------------------|-------------------------------------------------------------------------|
| `idle`              | Không động vào gì. **Luôn ghi nhãn này đầu tiên** (dùng làm baseline)   |
| `steer_left_slow`   | Đánh lái từ từ hết sang trái, giữ 2 s, rồi trả về                       |
| `steer_right_slow`  | Tương tự với bên phải                                                   |
| `brake`             | Đạp và nhả phanh 5 lần, mỗi lần giữ khoảng 1 s                          |
| `accel`             | Nhấp ga nhẹ (đang ở N), 0 → khoảng 30% → 0, làm 5 lần                   |
| `gear`              | Giữ phanh, chuyển P → R → N → D → N → P, mỗi vị trí giữ 3 s             |
| `idle_end`          | Không động vào gì                                                       |

Kết quả nằm trong `logs/`: file `*_session1.log` (dạng candump) và `*_session1_markers.csv`.

> Nếu Vgate báo nhiều `BUFFER FULL` vì bus quá tải: chạy probe để có danh sách ID, chia thành 2–3 nhóm, đặt `monitor_all: false` và `monitor_ids: [...]` cho từng nhóm, rồi ghi lại từng nhóm.

## 2. Phân tích trên Windows
```bash
python -m obdpi analyze logs/<file>.log --markers logs/<file>_markers.csv
```
- Bảng đầu liệt kê từng ID kèm tần số (Hz), DLC, và các byte có thay đổi. Cột `C` đánh dấu byte nghi là **counter** (tăng dần mod 16). Byte counter không phải tín hiệu, nhưng nó cho biết message nào là message định kỳ.
- Phần "Ứng viên theo marker" liệt kê các byte **đứng yên trong `idle` nhưng thay đổi trong `steer_*`, `brake`...**. Đây là ứng viên tín hiệu.
- Xuất một ID ra CSV để vẽ bằng Excel: `--id 2B0 --csv 2B0.csv`. File có sẵn cột `u16_b0b1_be` và `s16_b0b1_le` để thử nhanh 2 cách đọc 16-bit.
- Muốn trực quan hơn thì mở file `.log` bằng **SavvyCAN** (Windows): File → Load log (định dạng candump hoặc "Linux candump"), rồi dùng Sniffer hoặc Graph.

## 3. Dấu hiệu nhận biết (kinh nghiệm chung, cần xác nhận trên xe của bạn)
| Tín hiệu  |                                                                         Thường thấy                                                                         |
|-----------|-------------------------------------------------------------------------------------------------------------------------------------------------------------|
| Góc lái   | 16 bit có dấu, factor 0.1 °/bit (đôi khi 0.04375), tần số 50–100 Hz. Giá trị đổi dấu khi qua tâm. Có thể có thêm byte tốc độ đánh lái và counter/checksum   |
| Phanh     | 1 bit bật/tắt (công tắc đèn phanh), có thể kèm 1 byte áp suất dầu phanh                                                                                     |
| Ga        | 1 byte, 0 khi nhả. Đối chiếu với PID 0x5A hoặc 0x49 (`probe` hoặc chế độ poll) để tìm scale                                                                 |
| Cần số    | Giá trị enum 3–4 bit, đổi giá trị đúng lúc chuyển P/R/N/D. Ghi lại giá trị raw tương ứng từng vị trí                                                        |

## 4. Viết DBC và mapping
Ví dụ, giả sử tìm được góc lái ở ID `0x2B0`, byte 0–1 little-endian có dấu, 0.1 °/bit:
```
BO_ 688 SAS: 8 VEHICLE
 SG_ STEER_ANGLE : 0|16@1- (0.1,0) [-780|780] "deg" Vector__XXX
```
(`688` = 0x2B0. `@1` = little-endian/Intel, `@0` = big-endian/Motorola. `-` = có dấu.)

Sau đó khai báo trong `config/vgate_icar_pro_2s.yaml`:
```yaml
decoder:
  dbc: ../dbc/vehicle.dbc
  signals:
    steer_deg: { message: SAS, signal: STEER_ANGLE, invert: false }   # đánh lái TRÁI phải ra số DƯƠNG
    gear:      { message: TCU, signal: GEAR_SEL, map: { 0: "P", 7: "R", 6: "N", 5: "D" } }
```
Khi khai báo xong, obdpi **tự lấy các ID trong mapping để làm filter trên Vgate**, nhờ vậy giảm tải Bluetooth.

## 5. Kiểm chứng bằng replay (không cần ra xe)
```bash
python -m obdpi replay logs/<file>.log -c config/vgate_icar_pro_2s.yaml
```
Mở `examples/web_monitor.html` và xem vô-lăng, phanh, số có chạy đúng theo nhãn không. Nên thêm test trong `tests/` cho từng tín hiệu (xem `tests/test_decoder_state.py`) để về sau sửa DBC không làm hỏng tín hiệu đã chạy đúng.

## 6. Path B: xe có gateway (probe báo `NO_BROADCAST`)
- Tín hiệu chỉ đọc được bằng **UDS 0x22 ReadDataByIdentifier** gửi tới ECU (EPS/SAS, ECM, TCM). Cần biết **request ID** (ví dụ `7D0`) và **DID** (ví dụ `F010`).
- Cách tìm DID: cắm **OBD Y-splitter**, một nhánh nối máy chẩn đoán của gara đang xem live data góc lái, nhánh còn lại cắm Vgate và chạy `record` (monitor). Trong log sẽ thấy request `22 xx xx` và phản hồi `62 xx xx ...`.
- Khai báo trong `transport.elm.poll` (mode `poll` hoặc `hybrid`):
  ```yaml
  - { name: steer_deg, header: "7D0", request: "22F010", byte: 0, length: 2, signed: true, scale: 0.1 }
  ```
- Tốc độ khoảng 10–20 Hz cho mỗi DID, đủ cho bài tập vô-lăng ở mức cơ bản.

## 7. Path C: đấu dây sau gateway
Dùng USB-CAN hoặc CAN HAT nối vào bus CAN nội bộ, ví dụ ở giắc gateway hoặc giắc cảm biến góc lái. Cách này **can thiệp vật lý vào xe**: cần chủ xe đồng ý, có người có chuyên môn điện ô tô làm cùng, và luôn bật `listen-only`. Phần mềm chỉ cần đổi `transport.type: socketcan`.
