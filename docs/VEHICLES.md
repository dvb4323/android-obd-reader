# Hồ sơ xe: một app cho nhiều hãng xe

Gateway đọc xe qua Vgate iCar Pro 2S. Phần **chung cho mọi xe** khác với phần **riêng của từng dòng xe**, nên cấu hình được tách làm hai lớp:

| Lớp | Thư mục | Chứa gì | Ai quyết định |
|---|---|---|---|
| **Hồ sơ adapter** | `config/<x>.yaml` | Bluetooth (`transport.elm.link`), WebSocket (`publisher`), log (`logging`), **an toàn** (`interlock`, `state`) | Người làm đồ án, theo yêu cầu GVHD |
| **Hồ sơ xe** | `vehicles/<id>.yaml` | Mô tả xe + luật tự nhận theo VIN (`vehicle`), cách đọc tín hiệu (`transport.elm`: protocol, mode, poll PID/DID), giải mã CAN (`decoder`: DBC + mapping) | Dò được trên từng xe |

Khi chạy, hồ sơ xe được **ghép đè** lên hồ sơ adapter. Nhờ vậy một APK dùng được cho nhiều hãng xe. Thêm xe chỉ là thêm một file, không cần build lại, giống app đi kèm adapter OBD.

Python và Kotlin dùng chung định dạng, chung luật ghép và chung luật chấm điểm:
- Python: `src/obdpi/config.py` + `src/obdpi/vehicles.py`.
- Kotlin: `core/config/Config.kt` + `core/vehicle/Vehicles.kt`.

## Định dạng

```yaml
vehicle:
  name: "BMW X3 G01 của tôi"      # bắt buộc: tên hiển thị (app, hello.vehicle.profile.name)
  make: BMW                        # tuỳ chọn
  model: X3                        # tuỳ chọn
  wmi: ["WBA", "5UX"]              # tuỳ chọn: 3 ký tự đầu VIN (hãng) -> tự nhận
  years: [2018, 2025]              # tuỳ chọn: năm model theo ký tự 10 của VIN
  vin_pattern: "^WBATR910"         # tuỳ chọn: regex trên VIN, cụ thể hơn wmi (có thì wmi bị bỏ qua)
  notes: "Ghi chú hiện trên app"

transport:
  elm:                             # mọi key của transport.elm TRỪ link (xem config/vgate_icar_pro_2s.yaml)
    protocol: "6"
    mode: poll
    poll:
      - { pid: "0C" }
      - { pid: "0D" }
      - { name: gear, header: "6F1", ext_addr: "18", rx: "618", request: "22XXXX", byte: 0, length: 1, map: { 1: "P", 2: "R", 3: "N", 4: "D" } }

decoder:                           # tuỳ chọn: xe phát CAN ra cổng OBD (không có gateway chặn)
  dbc: ../dbc/xe_cua_toi.dbc       # tương đối theo thư mục của FILE XE
  signals:
    gear: { message: TCU, signal: GEAR_SEL, map: { 0: "P", 7: "R", 6: "N", 5: "D" } }
```

### Luật ghép
- Mapping được ghép đệ quy. List và giá trị đơn **thay thế** hẳn, ví dụ `poll` của file xe thay cả danh sách `poll` của adapter.
- `decoder` được thay **cả khối**, vì mapping tín hiệu phải đi cùng đúng file DBC của nó.
- `decoder.dbc` tương đối được tính theo thư mục chứa file xe.
- Hồ sơ adapter loại xe giả lập (`mock.yaml`) không ghép hồ sơ xe. Bản Python báo lỗi; app Android bỏ qua lựa chọn xe.

### Giới hạn an toàn (loader từ chối file vi phạm)
- Chỉ được có ba mục `vehicle`, `transport`, `decoder`. Có `interlock` / `state` / `publisher` / `logging` là lỗi. Vì vậy nhập một file xe lạ **không thể nới lỏng an toàn**: số cho phép, phanh tay bắt buộc và độ tươi dữ liệu luôn lấy từ hồ sơ adapter.
- `transport` chỉ được có `elm`, và `transport.elm.link` (Bluetooth) thuộc về adapter.
- Key lạ vẫn bị bắt như mọi file config khác.
- Lệnh gửi xe vẫn đi qua whitelist chỉ-đọc (`01 02 03 06 07 09 0A 19 22`). File xe không thể thêm lệnh ghi.

## Tự nhận theo VIN

Điểm khớp của mỗi hồ sơ (0 = không khớp):

| Luật | Điểm |
|---|---|
| `vin_pattern` khớp | 4 (có `vin_pattern` thì **chỉ** xét pattern, không xét `wmi`) |
| không có `vin_pattern`, `wmi` chứa 3 ký tự đầu VIN | 2 |
| có `years` | +1 nếu năm model nằm trong khoảng, **0** nếu nằm ngoài |
| không có `vin_pattern` lẫn `wmi` | 0 (chỉ chọn tay) |

Gateway chọn hồ sơ có điểm cao nhất. Hoà điểm thì file có tên đứng trước (theo thứ tự chữ cái) thắng. Ví dụ với VIN `WBAWY3105L...`:
- hồ sơ `x3_cua_toi` (`vin_pattern: "^WBAWY310"`) được 4 điểm;
- hồ sơ chung `bmw_fg` (`wmi: WBA`, `years: [2008, 2035]`) được 3 điểm;
- vậy `x3_cua_toi` được chọn.

Một chiếc BMW khác (VIN không khớp pattern) vẫn về `bmw_fg`.

- **Android**: ô "Xe" có các lựa chọn:
  - "Tự nhận theo VIN" (mặc định). Gateway kết nối và đọc VIN. Nếu hồ sơ khớp khác hồ sơ đang chạy, gateway chạy lại với hồ sơ đó và nhớ lại cho lần Start sau.
  - "OBD chung".
  - Một hồ sơ cụ thể.

  Hồ sơ nạp lỗi bị bỏ qua tới lần Start sau. Hồ sơ adapter tắt `read_vehicle_info` (`re_capture.yaml`) thì giữ nguyên, không ghép hồ sơ xe.
- **Python**:
  ```bash
  python main.py vehicles                                 # liệt kê + luật tự nhận
  python main.py vehicles --vin WBAWY3105L0123456         # xem điểm từng hồ sơ và hồ sơ được chọn
  python main.py vehicles --check                         # ghép thử MỌI hồ sơ lên config/vgate_icar_pro_2s.yaml
  python main.py run -c config/vgate_icar_pro_2s.yaml --vehicle auto     # đọc VIN trước rồi chọn
  python main.py run -c config/vgate_icar_pro_2s.yaml --vehicle bmw_fg   # chọn tay
  python main.py replay logs/x.log -c config/re_capture.yaml --vehicle xe_cua_toi
  ```

## Tạo hồ sơ cho xe mới

1. **Thử OBD chung trước.** Chọn "OBD chung" và Start. Nếu rpm, tốc độ, ga hiện lên thì protocol chuẩn chạy được. Ghi lại protocol mà `get_status` báo, rồi đặt `protocol` cố định trong hồ sơ để kết nối nhanh hơn.
2. **Tìm tín hiệu thân xe** (cần số, phanh, phanh tay, góc lái). Có hai cách tuỳ xe:
   - *Xe phát CAN ra cổng OBD*: ghi log bằng `re_capture.yaml`, rồi `analyze --rank` → viết DBC → `decoder` ([REVERSE_ENGINEERING.md](REVERSE_ENGINEERING.md)).
   - *Xe có gateway chặn bus (BMW F/G...)*: dùng màn hình **Dò DID BMW** (hoặc `python main.py udsscan`), rồi bấm **5. Lưu thành hồ sơ xe** (hoặc `--save-vehicle "Tên xe"`). Hồ sơ được tạo sẵn với:
     - `vin_pattern` = 8 ký tự đầu VIN;
     - protocol 6, mode poll;
     - PID chuẩn;
     - dòng DID tốt nhất cho mỗi tín hiệu tìm được.
3. **Kiểm chứng trên xe** trước khi dùng cho thử thách. Đổi trạng thái thật (về N, kéo phanh tay, đạp phanh, đánh lái) và xem giá trị trên màn hình gateway. Nếu tín hiệu số N hoặc phanh tay sai, interlock mất tác dụng.
4. Đưa file vào `vehicles/` của repo (và DBC vào `dbc/`), rồi chạy `pytest` để chắc nó ghép được lên mọi hồ sơ adapter (`test_shipped_vehicles_load_on_every_elm_profile`).

## Hồ sơ có sẵn

| id | Xe | Tự nhận | Có gì |
|---|---|---|---|
| `bmw_fg` | BMW có D-CAN (~2008+, ví dụ X3 F25/G01) | WMI `WBA WBS WBX WBY 5UX 5YM 4US LBV`, năm 2008–2035 | Chỉ PID chuẩn, protocol 6 cố định. Cần dò DID cho cần số / phanh / phanh tay / góc lái |
| `toyota_vios` | Toyota Vios XP150 số tự động (2014–2023) | Chưa bật (chỉ chọn tay). Điền `vin_pattern` sau khi đọc VIN | Đủ 8 tín hiệu + 2 tín hiệu đối chiếu, `dbc/toyota_vios.dbc`. **Tổng hợp từ tài liệu Toyota khác, chưa kiểm chứng trên Vios** (mục dưới) |
| `toyota_vios_obd` | Toyota Vios số tự động có gateway chặn CAN ở cổng OBD | Chưa bật (chỉ chọn tay) | Chỉ hỏi (poll): rpm, tốc độ, bàn đạp ga (thang tập), phanh, góc vô-lăng, đang ở D/R hay không. Số N và phanh tay do người hướng dẫn xác nhận. Chưa có: xi-nhan, dây an toàn, cửa |

Xe không khớp hồ sơ nào thì chạy **OBD chung** (đúng hồ sơ adapter): PID chuẩn chạy được trên mọi xe từ khoảng năm 2008. Interlock báo `gear_unknown` / `parking_brake_unknown` cho tới khi xe có hồ sơ đầy đủ. Đây là đúng thiết kế fail-safe.

## Hồ sơ Toyota Vios: nguồn và kiểm chứng

Không có tài liệu CAN công khai nào cho riêng Vios. `dbc/toyota_vios.dbc` được tổng hợp từ các đời Toyota cùng thời; Vios XP150 là bản sedan của Yaris XP150. Mỗi dòng dưới đây ghi rõ nguồn. Bản đồ bit đã được kiểm bằng test (`test_toyota_vios_profile_decodes_reference_frames` / `VehicleTest.toyotaViosProfileDecodesReferenceFrames`): Python (cantools) và Kotlin giải mã cùng frame mẫu ra cùng giá trị.

| Tín hiệu | CAN | Bố trí | Nguồn | Tin cậy |
|---|---|---|---|---|
| `gear` | `0x3BC` GEAR_PACKET | `13\|6@0+`, P=32 R=16 N=8 D=0 S=1 | opendbc `_toyota_2017.dbc`; tên Toyota `ECT1S92` (B_P/B_R/B_N bit 13/12/11, `toyota_2017_ref_pt.dbc`); Highlander 2015 (0x3BC = PRND) | Cao |
| `parking_brake` | `0x620` BODY_CONTROL_STATE | bit 60, 1 = đang kéo | opendbc + openpilot `carstate.py` (`== 1`); P1kachu Yaris (bit 59 đếm từ MSB = bit 60) | Cao |
| `brake_on` | `0x224` BRAKE_MODULE | bit 5 | opendbc `toyota_new_mc_pt.dbc`; P1kachu Yaris (0x224 bit 2 từ MSB); toyothack (0x224 byte 0) | Cao |
| `steer_deg` | `0x025` STEER_ANGLE_SENSOR | `3\|12@0-` ×1.5°, dương = trái | opendbc; Highlander 2015 (×1.5°) | Trung bình: chỉ có trên xe có cân bằng điện tử (VSC) |
| `accel_pct` | `0x2C1` ENG1S01 | byte 6 ×0.5 % (`EACCP`) | `toyota_2017_ref_pt.dbc`; toyothack (byte 6) | Trung bình: đối chiếu với `accel_pid_pct` |
| `turn_signal` | `0x614` BLINKERS_STATE | `29\|2@0+`, 1 trái 2 phải 3 tắt | opendbc + openpilot `carstate.py` | Trung bình |
| `seatbelt_on` | `0x620` | bit 62 = "chưa cài" → `1 - giá trị` | opendbc + openpilot `carstate.py` | Trung bình |
| `door_open` | `0x620` | bit 45..42 (4 cửa) gộp, ≥ 1 = có cửa mở | opendbc + openpilot (`any(...)`); P1kachu Yaris (đổi chỗ FL/FR → dùng tổng) | Cao |
| `speed_can_kph` (đối chiếu) | `0x0B4` SPEED | byte 5–6 ×0.01 km/h | opendbc, cydia2020, toyothack, P1kachu Yaris | Cao |
| `rpm_can` (đối chiếu) | `0x1C4` ENGINE_RPM | `7\|16@0-` ×0.78125 | opendbc; Highlander 2015 | Thấp với Vios: đời cũ (Yaris, toyothack) dùng `0x2C4` |

`rpm` và `speed_kph` mà interlock dùng vẫn lấy từ **PID chuẩn** (0C, 0D), luôn đúng trên mọi xe. CAN chỉ dùng cho các tín hiệu PID không có.

Hai lưu ý khi viết mapping (đã áp dụng trong `toyota_vios.yaml`):
- `invert: true` chỉ đổi dấu số. Với tín hiệu đúng/sai thì `-1` vẫn được làm tròn thành `true`, nên muốn đảo bool phải dùng `scale: -1, offset: 1`.
- Gộp nhiều bit thành một bool: khai báo một signal nhiều bit trong DBC rồi dùng `threshold: 1`.

### Vios có gateway ở cổng OBD (`toyota_vios_obd`, đo trên xe thật 24-12-2026)

- Nghe thụ động chỉ thấy 2 message cố định (`0x45A`, `0x4E0`, 1 Hz, nội dung không đổi), nên `toyota_vios.yaml` không dùng được trên xe này. Phải hỏi (poll).
- Phanh và vô-lăng lấy từ module phanh (`7B0`, trả lời ở `7B8`) bằng service `21`. Tìm ra nhờ log của app Car Scanner ("[ABS] Stop Light SW"), không dò mù.

| Tín hiệu | Request | Giải mã | Kiểm chứng lúc đỗ |
|---|---|---|---|
| `brake_on` | `211F` | byte 0, bit 7 (`40` = nhả, `C0` = đạp) | Lần 1: thấy 7 lần đạp, từ 0,2 s tới 7,4 s. Lần 2: đạp 5, thấy 5. `215A` byte 0 bit 3 đổi cùng lúc |
| `steer_deg` | `2106` | (byte 1–2 − `0x8000`) × 0,1 độ, bước 1,5 độ | Quay trái -> dương (tới +115), quay phải -> âm (tới −94). Trả lái bằng tay về giữa: đọc được từ −3 tới +6. Điểm 0 lúc chạy thẳng và độ chính xác của góc: chưa đo |

- `in_drive` (PID `65`, byte 1 bit 1): 1 khi ở D/R, 0 khi ở P/N. Lần thử cần số lúc đỗ: thấy đủ 3 lần vào D/R. **P và N giống nhau.**
- Số N và phanh tay: người hướng dẫn xác nhận tay (`interlock.manual`, xem [CONTRACT.md](CONTRACT.md)). Thêm xe khác vào `manual_confirm_vehicles` chỉ khi đã kiểm `in_drive` trên chính xe đó.
- `accel_pct` (PID `49`) là **thang tập**, không phải % hành trình thật: raw 16.08 (nhả) = 0 %, raw 36.08 = 100 %. Lúc đạp hết chưa đo được. Đo ngày 26-12-2026 ở số P, máy nổ: raw 19.1–21.1 (= 15–25 %) cho khoảng 830–1.930 vòng/phút, vòng tua dao động dù chân ga giữ yên. Nếu tính theo hành trình thật thì vùng 15–25 % có thể vượt 2.500 vòng/phút khi xe không tải. Mỗi nấc cảm biến khoảng 2 %.
- `brake_on` là công tắc đèn phanh: chỉ có đạp / không đạp, không có lực đạp.
- Service `21` vẫn bị chặn, trừ đúng hai request trên (`READ_ONLY_EXACT`). Mỗi request mới phải có bằng chứng từ xe thật.
- Mỗi vòng hỏi khoảng 0,12 s, nên một lần đạp được ghi nhận trễ tối đa cỡ đó (chưa kể Bluetooth). Phải tính tới khi chấm bài phản xạ phanh.

### Kiểm chứng trên xe (BẮT BUỘC trước khi dùng cho thử thách)

Xe đứng yên, kéo phanh tay, nổ máy. Chọn hồ sơ `vgate_icar_pro_2s.yaml`, Xe = **Toyota Vios**, rồi Start.

1. Dòng **"Xe đọc được"** phải báo protocol CAN 11/500. Ghi VIN lại để điền `vin_pattern`.
2. **Bộ lọc CAN của adapter (kiểm tra đầu tiên)**. Hồ sơ nghe 8 ID nằm rải rác. Adapter có lệnh lọc kiểu STN (`STFAP`) thì lọc đúng 8 ID. Nếu không có, obdpi phải dùng mask ELM chuẩn, mà mask đó cho qua khoảng 1024/2048 ID, gần như cả bus 500k. Adapter Bluetooth không theo kịp lượng đó và sẽ báo `BUFFER FULL` liên tục. Cách nhận biết: chạy `adb logcat -s obdpi`.
   - Không có cảnh báo: adapter lọc được.
   - Có `Filter ELM lỏng ... 1024 ID` và `Monitor bị dừng liên tục`, hoặc `get_status` có `transport.buffer_full` tăng mãi và các tín hiệu CAN cứ "(cũ)": adapter này không lọc được 8 ID. Khi đó cần adapter STN (OBDLink MX+), hoặc sửa transport để mỗi cửa sổ monitor chỉ nghe 1 ID bằng `ATCRA` (lọc chính xác) và luân phiên qua các ID. Cách sau chưa được viết.
3. Dòng **"Phụ:"**:
   - `rpm_can` phải gần bằng **Vòng tua** (PID). Nếu không có `rpm_can`, xe dùng ID khác (có thể `0x2C4`), nhưng các tín hiệu khác vẫn có thể đúng.
   - `accel_pid_pct` phải tăng cùng lúc với **Ga** khi nhấp ga.
4. Làm từng thao tác và xem giá trị trên màn hình:

   | Thao tác | Phải thấy |
   |---|---|
   | Giữ phanh, chuyển P → R → N → D | Cần số đổi đúng P R N D. Bất kỳ sai lệch nào thì **không dùng** hồ sơ này |
   | Nhả rồi kéo phanh tay | Phanh tay NHẢ → KÉO |
   | Đạp / nhả phanh | Phanh ĐẠP / nhả |
   | Đánh lái hết sang trái | Vô-lăng **dương** khoảng +500° (âm thì thêm `invert: true` cho `steer_deg`) |
   | Xi-nhan trái / phải | LEFT / RIGHT |
   | Tháo dây an toàn, mở cửa lái | Dây an toàn CHƯA, Cửa MỞ |
   | Chạy chậm ~10 km/h (bãi trống) | `speed_can_kph` gần bằng **Tốc độ** |

5. **Độ tươi**. Trên màn hình, giá trị kèm "(cũ)" là dữ liệu đã quá hạn. Nếu **cần số** hoặc **phanh tay** hay hiện "(cũ)" và interlock nhảy `gear_unknown` / `parking_brake_unknown`, nghĩa là xe gửi message đó chậm hơn ngưỡng 0.5 s của tín hiệu CAN. Xem `signal_age_s` trong `get_status` để biết khoảng cách thật. Khi đó interlock vẫn **chặn (an toàn)**, nên chưa nguy hiểm, nhưng thử thách sẽ không chạy được. Cách sửa là nới ngưỡng riêng cho các tín hiệu đó ở hồ sơ ADAPTER (`state.stale_overrides`). Đây là quyết định về an toàn, chỉ nên làm sau khi đã đo và được GVHD đồng ý. File xe không thể tự làm việc này.
6. Tín hiệu nào sai hoặc không có: ghi log bằng `re_capture.yaml` (REVERSE_ENGINEERING.md §1), chạy `analyze --rank`, rồi sửa đúng dòng đó trong `dbc/toyota_vios.dbc` hoặc `vehicles/toyota_vios.yaml`.

Vios thế hệ mới (2023+, nền DNGA do Daihatsu phát triển) có thể dùng bản đồ CAN khác hẳn. Hồ sơ này khai báo `years: [2014, 2023]`, và với xe ngoài khoảng đó nên ghi log và dò lại từ đầu.

Nguồn:
- [commaai/opendbc](https://github.com/commaai/opendbc) (MIT): `opendbc/dbc/generator/toyota/_toyota_2017.dbc`, `toyota_new_mc_pt.dbc`, `toyota_nodsu_pt.dbc`; `opendbc/dbc/toyota_2017_ref_pt.dbc`; `opendbc/car/toyota/carstate.py`
- [P1kachu/talking-with-cars: toyota-yaris.md](https://github.com/P1kachu/talking-with-cars/blob/master/notes/toyota-yaris.md)
- [fabiobaltieri/toyothack](https://github.com/fabiobaltieri/toyothack)
- [cydia2020/toyota-can-bus-multitool](https://github.com/cydia2020/toyota-can-bus-multitool)
- [Home Assistant: decoding a 2015 Toyota Highlander CAN bus](https://community.home-assistant.io/t/project-decoding-my-toyotas-can-bus-from-scratch-to-rebuild-the-factory-app-read-only-in-ha/1020667)
