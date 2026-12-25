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

## Tự nhận xe: VIN + vân tay

VIN chỉ chắc chắn cho biết **hãng và nơi lắp ráp** (3 ký tự đầu, WMI; ví dụ `RL4` = Toyota Motor Vietnam). Ký tự 4–8 mỗi hãng mã hoá một kiểu, không có chuẩn chung, nên VIN không phân biệt được hai dòng xe cùng nhà máy (Vios / Innova / Corolla Cross…). Ngoài ra có xe không trả lời VIN (09 02). Vì vậy hồ sơ có thể khai báo thêm **vân tay**: vài câu hỏi CHỈ ĐỌC mà chỉ đúng dòng xe đó trả lời dương tính.

```yaml
vehicle:
  name: "Vios của tôi"
  vin_pattern: "^RL4B29F3"
  fingerprint:                                   # tối đa 8 câu; hồ sơ tạo từ phiên dò tự có
    - { header: "7E1", rx: "7E9", request: "2181", length: 3 }           # length: số byte dữ liệu sau "61 81"
    - { header: "750", ext_addr: "40", ext_rx: "40", rx: "758", request: "21A7", length: 8 }
```

Điểm khớp của mỗi hồ sơ (0 = không khớp):

| Luật | Điểm |
|---|---|
| `vin_pattern` khớp | 4 (có `vin_pattern` thì **chỉ** xét pattern, không xét `wmi`) |
| không có `vin_pattern`, `wmi` chứa 3 ký tự đầu VIN | 2 |
| vân tay: mọi câu được phép hỏi đều trả lời dương tính (đúng `length` nếu có) | +3 |
| vân tay: một câu trả lời "không có" (NRC 11/12/31) hoặc sai độ dài | **0**, kể cả khi VIN khớp |
| có `years` (và đọc được VIN) | +1 nếu năm model nằm trong khoảng, **0** nếu nằm ngoài. VIN không ghi năm (BMW sản xuất ở châu Âu để `0` ở ký tự 10): không cộng, không loại |
| có luật VIN mà VIN đọc được không khớp | 0 (VIN mạnh hơn vân tay) |
| không có `vin_pattern`, `wmi` lẫn `fingerprint` | 0 (chỉ chọn tay) |

Câu hỏi nào được gửi tới một chiếc xe **chưa biết** (an toàn trước hết):
- VIN đọc được và **không khớp** luật VIN của hồ sơ: không hỏi gì.
- VIN khớp: hỏi mọi câu của hồ sơ, kể cả kiểu riêng của hãng (`6F1` + địa chỉ BMW, `750` + địa chỉ Toyota).
- Không đọc được VIN, hoặc hồ sơ không có luật VIN: **chỉ** hỏi ECU chẩn đoán chuẩn ISO 15765-4 (`7E0`..`7E7`, trả lời ở +8). Mọi xe OBD-II dành các ID này cho chẩn đoán, nên câu hỏi không trùng message thật trên bus.
- Tối đa 32 câu mỗi lần kết nối (mọi hồ sơ cộng lại, câu trùng chỉ gửi một lần). Tất cả đi qua whitelist chỉ-đọc.
- Không ai trả lời (ECU chưa thức, NRC "đang bận") thì **chưa kết luận**: không cộng, không trừ điểm.

Gateway chọn hồ sơ có điểm cao nhất. Hoà điểm thì file có tên đứng trước (theo thứ tự chữ cái) thắng. Ví dụ với VIN `WBAWY3105L...`:
- hồ sơ `x3_cua_toi` (`vin_pattern: "^WBAWY310"`) được 4 điểm;
- hồ sơ chung `bmw_fg` (`wmi: WBA`, `years: [2008, 2035]`) được 3 điểm;
- vậy `x3_cua_toi` được chọn.

Một chiếc BMW khác (VIN không khớp pattern) vẫn về `bmw_fg`.

### BMW: tự nhận ra sao

| Tình huống | Kết quả |
|---|---|
| Chưa dò xe, VIN đọc được, WMI của BMW (`WBA`, `WBS`, `WBX`, `WBY`, `WB5`, Mỹ `4US/5UM/5UX/5YM`, Mexico `3MF/3MW`, Brazil `98M`, Nam Phi `ABM`, Trung Quốc `LBV`, Thái Lan `MMF`, Malaysia `PM1`) | `bmw_fg`: chỉ PID chuẩn (rpm, tốc độ, ga…), protocol 6 cố định |
| Đã dò xe (hồ sơ có `vin_pattern` + `fingerprint`), cắm lại đúng chiếc đó | Hồ sơ đã dò: 4 (VIN) + 3 (vân tay) = 7 điểm, thắng `bmw_fg` (2–3 điểm) |
| Cùng 8 ký tự đầu VIN nhưng ECU trả "không có" DID của vân tay (phần mềm / hộp số khác) | Hồ sơ đã dò bị loại, về `bmw_fg` |
| BMW không đọc được VIN | OBD chung. Vân tay BMW gửi trên `6F1` + địa chỉ ECU, không phải ECU chuẩn `7E0..7E7`, nên không bao giờ gửi tới xe chưa biết. Chọn tay Xe = hồ sơ BMW |

- BMW châu Âu (nhập từ Đức) để `0` ở ký tự 10 của VIN, tức VIN không ghi năm model. `years` khi đó không kiểm được: không cộng, không loại. Trước bản này, `bmw_fg` bị loại oan với những xe đó.
- Ký tự 4–8 của VIN BMW là mã riêng của hãng (dòng xe, thân, động cơ). Không có bảng tra công khai, nên hồ sơ dò ra dùng chính 8 ký tự đầu VIN của chiếc xe đã dò.
- WMI của xe bạn không có trong danh sách: thêm vào `wmi` của `vehicles/bmw_fg.yaml` trên máy (không cần build lại APK), hoặc chọn tay.

- **Android**: ô "Xe" có các lựa chọn:
  - "Tự nhận (VIN + vân tay)" (mặc định). Gateway kết nối, đọc VIN rồi hỏi vân tay của các hồ sơ có `fingerprint`. Nếu hồ sơ khớp khác hồ sơ đang chạy, gateway chạy lại với hồ sơ đó và nhớ lại cho lần Start sau.
    - Không đọc được VIN và vân tay không ai trả lời: giữ hồ sơ đang chạy.
    - Hồ sơ đang chạy không bị bác bỏ (VIN không mâu thuẫn, vân tay không sai) mà điểm không thấp hơn: giữ. Vân tay của nó lần này chưa ai trả lời: chỉ đổi khi hồ sơ khác được vân tay **xác nhận**.
    - Tối đa 3 lần đổi hồ sơ mỗi lần Start, để không khởi động lại mãi.
  - "OBD chung".
  - Một hồ sơ cụ thể.

  Hồ sơ nạp lỗi bị bỏ qua tới lần Start sau. Hồ sơ adapter tắt `read_vehicle_info` (`re_capture.yaml`) thì giữ nguyên, không ghép hồ sơ xe.
- **Python**:
  ```bash
  python main.py vehicles                                 # liệt kê + luật tự nhận
  python main.py vehicles --vin WBAWY3105L0123456         # xem điểm từng hồ sơ và hồ sơ được chọn
  python main.py vehicles --check                         # ghép thử MỌI hồ sơ lên config/vgate_icar_pro_2s.yaml
  python main.py run -c config/vgate_icar_pro_2s.yaml --vehicle auto     # đọc VIN + vân tay trước rồi chọn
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
| `bmw_fg` | BMW có D-CAN (~2008+, ví dụ X3 F25/G01) | 16 WMI của BMW (Đức, Mỹ, Mexico, Brazil, Nam Phi, Trung Quốc, Thái Lan, Malaysia), năm 2008–2035 (bỏ qua khi VIN không ghi năm) | Chỉ PID chuẩn, protocol 6 cố định. Cần dò DID cho cần số / phanh / phanh tay / góc lái |
| `toyota_vios` | Toyota Vios XP150 số tự động (2014–2023) | Chưa bật (chỉ chọn tay). Điền `vin_pattern` sau khi đọc VIN | Đủ 8 tín hiệu + 2 tín hiệu đối chiếu, `dbc/toyota_vios.dbc` (cần adapter lọc STN). Khối mẫu poll chẩn đoán `21xx` cho Vgate (điền sau khi dò). **Tổng hợp từ tài liệu Toyota khác, chưa kiểm chứng trên Vios** (mục dưới) |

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

### Kiểm chứng trên xe (BẮT BUỘC trước khi dùng cho thử thách)

Xe đứng yên, kéo phanh tay, nổ máy. Chọn hồ sơ `vgate_icar_pro_2s.yaml`, Xe = **Toyota Vios** (chọn tay: hồ sơ chưa có `vin_pattern` thì Tự nhận theo VIN không chọn nó), rồi Start.

1. Dòng **"Xe đọc được"** phải báo protocol CAN 11/500. Ghi VIN lại để điền `vin_pattern`.
2. **Bộ lọc CAN của adapter (kiểm tra đầu tiên)**. Hồ sơ nghe 8 ID nằm rải rác. Adapter có lệnh lọc kiểu STN (`STFAP`) thì lọc đúng 8 ID. Nếu không có, obdpi phải dùng mask ELM chuẩn, mà mask đó cho qua khoảng 1024/2048 ID, gần như cả bus 500k. Adapter Bluetooth không theo kịp lượng đó và sẽ báo `BUFFER FULL` liên tục. Cách nhận biết: chạy `adb logcat -s obdpi`.
   - Không có cảnh báo: adapter lọc được.
   - Có `Filter ELM lỏng ... 1024 ID` và `Monitor bị dừng liên tục`, hoặc `get_status` có `transport.buffer_full` tăng mãi và các tín hiệu CAN cứ "(cũ)": adapter này không lọc được 8 ID. Màn hình chính hiện dòng `ELM … BUFFER FULL n` để thấy ngay. Vgate iCar Pro 2S rơi vào trường hợp này. Hai cách:
     - **Poll chẩn đoán** (không cần mua thêm gì): dò bằng màn hình **Dò dữ liệu chẩn đoán**, Hãng xe = Toyota, hoặc học lệnh từ app khác qua HCI snoop log (`REVERSE_ENGINEERING.md` §6.2, §6.3). Dán dòng tìm được vào khối mẫu trong `toyota_vios.yaml` và đổi `mode: poll`.
     - Adapter STN (OBDLink MX+): dùng nguyên DBC.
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
