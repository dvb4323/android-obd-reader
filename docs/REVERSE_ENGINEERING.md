# Reverse-engineer vô-lăng / ga / phanh / cần số (Phase 2)

Mục tiêu: điền `dbc/vehicle.dbc` và `decoder.signals` trong config. Cùng một DBC và config dùng được cho cả app Android (nền chính) lẫn bản Python.

> **Tra opendbc trước khi tự dò.** [opendbc](https://github.com/commaai/opendbc) (giấy phép MIT) có DBC cho nhiều xe Toyota, Honda, Hyundai/Kia, Mazda, Nissan, Ford, VW... Nếu xe của bạn có trong đó, tìm sẵn tên message cần số (thường có chữ `GEAR`, `PRNDL`, `TCU`, `TRANS`), góc lái (`STEER_ANGLE`, `SAS`) và phanh. Sau đó chỉ cần **xác nhận** bằng log thay vì dò từ đầu. Lưu ý: DBC của opendbc thường mô tả bus phía sau camera ADAS. Cổng OBD của xe đời mới thường nằm sau gateway, nên không phải message nào cũng thấy được: `probe` sẽ cho biết. Xe VinFast và nhiều xe khác **không có** DBC công khai, nên phải tự dò.

## 0. An toàn khi ghi log
- Xe **đứng yên**, **kéo phanh tay**, cần số **P/N**, có người ngồi ghế lái. Mọi thao tác đều làm khi xe không lăn bánh.
- **Xe số tự động**: lúc chuyển số P→R→N→D thì **luôn giữ chân phanh** (xe số tự động phải đạp phanh mới ra khỏi P). Ở R/D xe có lực bò: không nhả phanh.
- obdpi chỉ nghe (monitor) hoặc gửi request đọc. Nó không bao giờ ghi gì lên bus.

## 1. Ghi log có nhãn
```bash
python main.py record -c config/re_capture.yaml --label session1      # laptop (Windows: link serial COMx)
```
Trên **Android** (Pi hoặc máy tính bảng): app OBD Gateway → hồ sơ `re_capture.yaml` → Start. Mỗi thao tác thì gõ nhãn vào ô "Nhãn mốc", bấm **Đánh dấu**, rồi `adb pull` thư mục `logs` về laptop (xem [ANDROID_SETUP.md](ANDROID_SETUP.md) §8).

Mỗi khi bắt đầu một thao tác, gõ nhãn rồi Enter. Ví dụ:

|         Nhãn        |             Thao tác (mỗi thao tác 10–20 s)                             |
|---------------------|-------------------------------------------------------------------------|
| `idle`              | Không động vào gì. **Luôn ghi nhãn này đầu tiên** (dùng làm baseline)   |
| `steer_left_slow`   | Đánh lái từ từ hết sang trái, giữ 2 s, rồi trả về                       |
| `steer_right_slow`  | Tương tự với bên phải                                                   |
| `brake`             | Đạp và nhả phanh 5 lần, mỗi lần giữ khoảng 1 s                          |
| `accel`             | Nhấp ga nhẹ (đang ở N), 0 → khoảng 30% → 0, làm 5 lần                   |
| `gear_P` `gear_R` `gear_N` `gear_D` | **Mỗi vị trí cần số một nhãn**: giữ phanh, chuyển sang vị trí đó, chờ 1 s rồi mới đánh dấu, giữ 5 s. Đi P → R → N → D → N → P (lặp lại nhãn đã có cũng được: giúp xác nhận). Có S/L/M thì thêm `gear_S`... |
| `turn_left`         | Bật xi-nhan trái 5 s, tắt 3 s, lặp 2 lần                                |
| `turn_right`        | Tương tự xi-nhan phải. Thêm `hazard` (đèn khẩn cấp) nếu muốn            |
| `seatbelt`          | Tháo rồi cài dây an toàn ghế lái 3 lần                                  |
| `parking_brake`     | Nhả rồi kéo phanh tay 3 lần (giữ chân phanh). **Quan trọng với xe số tự động**: interlock mặc định yêu cầu phanh tay khi ở N |
| `door`              | Mở rồi đóng cửa lái 3 lần (xe đứng yên, máy nổ)                        |
| `idle_end`          | Không động vào gì                                                       |

Kết quả nằm trong `logs/`: file `*_session1.log` (dạng candump) và `*_session1_markers.csv`.

> Nếu Vgate báo nhiều `BUFFER FULL` vì bus quá tải: chạy probe để có danh sách ID, chia thành 2–3 nhóm, đặt `monitor_all: false` và `monitor_ids: [...]` cho từng nhóm, rồi ghi lại từng nhóm.

## 2. Phân tích trên Windows
```bash
python main.py analyze logs/<file>.log --markers logs/<file>_markers.csv --rank
```
- Bảng đầu liệt kê từng ID kèm tần số (Hz), DLC, và các byte có thay đổi. Cột `C` đánh dấu byte nghi là **counter** (tăng dần mod 16). Byte counter không phải tín hiệu, nhưng nó cho biết message nào là message định kỳ.
- Phần "Ứng viên theo marker" liệt kê các byte **đứng yên trong `idle` nhưng thay đổi trong `steer_*`, `brake`...**. Đây là ứng viên tín hiệu.
- Phần **"Xếp hạng ứng viên (`--rank`)"** chấm điểm từng trường so với nhãn đầu tiên (baseline) và in sẵn dòng `SG_` gợi ý:
  - **analog** (góc lái, ga, áp suất phanh): byte đơn và cặp 16-bit LE/BE (tự chọn có/không dấu). Điểm cao khi trường **đứng yên ở `idle`** và **thay đổi mượt** trong nhãn. Ghép sai byte hoặc sai endianness tạo bậc thang nhảy nên bị điểm thấp; byte ngẫu nhiên, checksum và counter bị loại.
  - **bit** (công tắc phanh, xi-nhan, dây an toàn, phanh tay, cửa): đổi trạng thái ≥ 2 lần trong nhãn và 0 lần ở `idle`. Chỉ xét byte dạng "cờ" (≤ 16 giá trị khác nhau).
  - Ví dụ với xe giả lập, nhãn `steer` ra hạng 1 là `ID 0C0 byte 0-1 LE có dấu ... -> SG_ X : 0|16@1-`, đúng với DBC. **Luôn xác nhận lại** bằng `--id ... --csv` và vẽ đồ thị: điểm cao chỉ là ứng viên. Ví dụ tốc độ đánh lái cũng được điểm cao trong nhãn `steer`.
  - Xi-nhan thường đọc được **đèn** (nhấp nháy ~1,5 Hz) chứ không phải công tắc. Khai báo `hold_true_s: 0.8` trong mapping để obdpi tự lọc nhấp nháy thành `turn_signal = LEFT/RIGHT` liên tục.
- Phần **"Cần số xe số tự động (nhãn gear_*)"** xuất hiện khi log có nhãn `gear_*`. Cần số là tín hiệu **liệt kê**: mỗi vị trí một giá trị, giữ nguyên suốt cả đoạn. Vì vậy công cụ tìm trường bit thoả 3 điều kiện:
  - ổn định trong từng đoạn;
  - cùng nhãn thì cùng giá trị;
  - khác nhãn thì khác giá trị.

  Kết quả in sẵn dòng `SG_` và `map:` để dán vào config. Ví dụ với xe giả lập:
  ```
     0.90  ID 2B0 byte 0 bit 0-1: P=0 R=1 N=2 D=3  -> SG_ GEAR : 0|2@1+   gear: { ..., map: { 0: "P", 1: "R", 2: "N", 3: "D" } }
  ```
  Trường được in là **dải bit thật sự thay đổi** giữa các vị trí đã ghi. Nếu xe có thêm S/L/M mà bạn chưa ghi nhãn thì trường thật có thể rộng hơn (thường 3–4 bit). Khi đó ghi thêm nhãn rồi chạy lại.
- Xuất một ID ra CSV để vẽ bằng Excel: `--id 2B0 --csv 2B0.csv`. File có sẵn cột `u16_b0b1_be` và `s16_b0b1_le` để thử nhanh 2 cách đọc 16-bit.
- Muốn trực quan hơn thì mở file `.log` bằng **SavvyCAN** (Windows): File → Load log (định dạng candump hoặc "Linux candump"), rồi dùng Sniffer hoặc Graph.

## 3. Dấu hiệu nhận biết (kinh nghiệm chung, cần xác nhận trên xe của bạn)
| Tín hiệu  |                                                                         Thường thấy                                                                         |
|-----------|-------------------------------------------------------------------------------------------------------------------------------------------------------------|
| Góc lái   | 16 bit có dấu, factor 0.1 °/bit (đôi khi 0.04375), tần số 50–100 Hz. Giá trị đổi dấu khi qua tâm. Có thể có thêm byte tốc độ đánh lái và counter/checksum   |
| Phanh     | 1 bit bật/tắt (công tắc đèn phanh), có thể kèm 1 byte áp suất dầu phanh                                                                                     |
| Ga        | 1 byte, 0 khi nhả. Đối chiếu với PID 0x5A hoặc 0x49 (`probe` hoặc chế độ poll) để tìm scale                                                                 |
| Cần số (số tự động) | Giá trị liệt kê 3–4 bit, đổi đúng lúc gạt cần P/R/N/D, tần số 10–50 Hz, thường ở message của hộp số (TCM) hoặc cụm đồng hồ. **Cần phân biệt 2 tín hiệu**: *vị trí cần số* (P/R/N/D, đúng cái interlock cần) và *số đang gài* (1–6, chỉ đổi khi xe chạy). Không thấy trên bus thì thử UDS 0x22 tới TCM (thường `7E1` → `7E9`) |
| Xi-nhan   | 2 bit cạnh nhau (trái/phải) trong message của cụm đồng hồ hoặc BCM, nhấp nháy ~1,5 Hz khi bật. Đèn khẩn cấp thì cả 2 bit cùng nhấp nháy                       |
| Dây an toàn / phanh tay / cửa | 1 bit bật/tắt, đổi đúng lúc thao tác. Thường nằm ở message thân xe (body CAN) hoặc cụm đồng hồ (vì đồng hồ phải hiện đèn báo). Không thấy thì có thể nằm sau gateway, hoặc là dây cứng nối thẳng vào đồng hồ (xe đời cũ) |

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
    steer_deg:     { message: SAS, signal: STEER_ANGLE, invert: false }   # đánh lái TRÁI phải ra số DƯƠNG
    gear:          { message: TCU, signal: GEAR_SEL, map: { 0: "P", 7: "R", 6: "N", 5: "D" } }   # lấy map từ --rank
    parking_brake: { message: CLU, signal: PARK_BRAKE_SW }
```
Nếu sau Phase 2 không tìm được phanh tay trên bus thì đặt `interlock.require_parking_brake: false`, và đưa bước "kéo phanh tay" vào quy trình của người hướng dẫn.
Khi khai báo xong, obdpi **tự lấy các ID trong mapping để làm filter trên Vgate**, nhờ vậy giảm tải Bluetooth.

## 5. Kiểm chứng bằng replay (không cần ra xe)
```bash
python main.py replay logs/<file>.log -c config/vgate_icar_pro_2s.yaml
```
Mở `examples/web_monitor.html` và xem vô-lăng, phanh, số có chạy đúng theo nhãn không. Trên Android: copy log vào thư mục `logs` của app, rồi dùng nút **Phát lại log** (decoder lấy theo hồ sơ đang chọn). Nên thêm test trong `tests/` cho từng tín hiệu (xem `tests/test_decoder_state.py`) để về sau sửa DBC không làm hỏng tín hiệu đã chạy đúng.

## 6. Path B: xe có gateway (probe báo `NO_BROADCAST`)
- Tín hiệu chỉ đọc được bằng **UDS 0x22 ReadDataByIdentifier** gửi tới ECU (EPS/SAS, ECM, TCM). Cần biết **request ID** (ví dụ `7D0`) và **DID** (ví dụ `F010`).
- Cách tìm DID: cắm **OBD Y-splitter**, một nhánh nối máy chẩn đoán của gara đang xem live data góc lái, nhánh còn lại cắm Vgate và chạy `record` (monitor). Trong log sẽ thấy request `22 xx xx` và phản hồi `62 xx xx ...`.
- Khai báo trong `transport.elm.poll` (mode `poll` hoặc `hybrid`):
  ```yaml
  - { name: steer_deg, header: "7D0", request: "22F010", byte: 0, length: 2, signed: true, scale: 0.1 }
  ```
- Tốc độ khoảng 10–20 Hz cho mỗi DID, đủ cho bài tập vô-lăng ở mức cơ bản.

### 6.1. BMW F/G (ví dụ X3 F25 / G01): tự dò DID ngay trên Pi
Cổng OBD của BMW đời F/G chỉ có **D-CAN chẩn đoán** (CAN 11-bit 500k, protocol `6`) nằm sau gateway ZGM/BDC. Nghe thụ động không thấy gì, và BMW dùng **địa chỉ mở rộng** chứ không dùng `7E0/7E8`:
- tester gửi ở CAN ID **`6F1`**, byte dữ liệu đầu tiên là **địa chỉ ECU** (ví dụ `18`);
- ECU trả lời ở **`0x600 + địa chỉ`** (ví dụ `618`), byte đầu là `F1` (địa chỉ tester).

Driver ELM xử lý việc này khi request có `ext_addr`. Nó bật `AT CEA <ecu>`, lọc nhận bằng `AT CRA 6xx` và tự đặt flow control (`AT FC SH 6F1`, `AT FC SD <ecu> 30 00 00`, `AT FC SM 1`). Không có flow control đúng thì ECU chỉ gửi frame đầu của phản hồi dài.

Danh sách DID của BMW không công khai, nên dò trên chính chiếc xe:

| Bước | App OBD Gateway (trên Pi) | Laptop (Python) |
|---|---|---|
| Mở công cụ | nút **Dò dữ liệu chẩn đoán** ở màn hình chính, Hãng xe = BMW | `python main.py udsscan --serial COM5` (Pi OS: `--rfcomm <MAC>`) |
| 1. Tìm ECU | **1. Tìm ECU** (hỏi `22F186` tới 00–EF, ~1 phút) | tự chạy |
| 2. Quét DID | chọn dải, rồi **2. Quét DID** | `--preset nhanh/chuan/day_du` hoặc `--ranges D000-DFFF` |
| 3. Chụp | giữ xe ở một trạng thái, bấm nút nhãn | gõ nhãn rồi Enter |
| 4. Phân tích | **4. Phân tích + gợi ý YAML** | gõ `a`, hoặc `q` để kết thúc |

- ECU được quét DID mặc định (đổi được bằng **Chọn ECU** hoặc `--ecus`) là các ECU tìm thấy trong danh sách ưu tiên: `18` EGS (hộp số), `29` DSC (phanh), `30` EPS (lái), `60` KOMBI (đồng hồ), `40` FEM/BDC (thân xe), `02` SZL, `1C` ICM, `01` ACSM. **Tên các ECU chỉ là gợi ý theo tài liệu cộng đồng, chưa kiểm chứng trên xe của bạn.**
- Thời gian quét phụ thuộc độ trễ Bluetooth, khoảng 40–60 ms mỗi DID:
  - dải `nhanh` (D000–DFFF) mất khoảng 3–5 phút mỗi ECU;
  - dải `chuan` thêm 4000–5FFF;
  - dải `day_du` (0000–FFFF) mất khoảng 1 giờ mỗi ECU.

  Có thể dừng giữa chừng. Kết quả được lưu dần, và lần sau mở lại phiên (**Mở phiên cũ** / `--resume`) thì bỏ qua các dải đã quét.
- Nhãn chụp có dạng `nhóm_trạngthái`:

  | Nhóm | Nhãn | Tín hiệu |
  |---|---|---|
  | gear | `gear_P`, `gear_R`, `gear_N`, `gear_D` | `gear` |
  | brake | `brake_on`, `brake_off` | `brake_on` |
  | park | `park_on`, `park_off` | `parking_brake` |
  | steer | `steer_left`, `steer_center`, `steer_right` | `steer_deg` |
  | belt | `belt_on`, `belt_off` | `seatbelt_on` |
  | door | `door_open`, `door_closed` | `door_open` |

  **Chụp mỗi trạng thái 2 lần, xen kẽ các trạng thái khác** (ví dụ P, R, N, D, N, P, D, R). Byte nào đổi giữa hai lần chụp cùng trạng thái là nhiễu hoặc bộ đếm, và sẽ bị loại.
- Kết quả phân tích:
  - Với mỗi nhóm có ứng viên `ECU · DID · byte/bit/word`, công cụ in một dòng `poll` dán thẳng vào hồ sơ, ví dụ:
    ```yaml
    - { name: gear, header: "6F1", ext_addr: "18", rx: "618", request: "22D107", byte: 1, length: 1, map: { 1: "P", 2: "R", 3: "N", 4: "D" } }
    ```
  - Bit bị đảo (0 = đang kéo) được gợi ý bằng `map: { 0: "true", 1: "false" }`.
  - Góc lái chỉ được gợi ý dấu (dương = trái). **Hệ số `scale` (độ/bit) phải tự đo**: đánh lái đúng 90°, rồi chia cho độ thay đổi của giá trị thô.
- File phiên `logs/uds_<thời gian>.json` và báo cáo `_report.txt` có **cùng định dạng ở cả hai bản**. Có thể dò trên Pi, `adb pull /sdcard/Android/data/com.obdpi.gateway/files/obdpi/logs/uds_....json`, rồi chạy `python main.py udsscan --analyze <file>` trên laptop. File có VIN, và `logs/` đã nằm trong `.gitignore`.
- **An toàn**:
  - Chỉ gửi `0x22` qua `query()`, nên whitelist chỉ-đọc vẫn có hiệu lực. Không mở phiên chẩn đoán, không security access, không ghi.
  - Xe phải đứng yên, kéo phanh tay, bật khoá điện ON. Quét lâu khi máy tắt sẽ hao ắc quy.
  - Gateway phải dừng trong lúc dò vì nó giữ kết nối Bluetooth; app sẽ hỏi trước khi dừng.
- Sau khi dán dòng gợi ý vào hồ sơ: Start gateway, đổi trạng thái thật và xem màn hình chính hiển thị đúng chưa. Một tín hiệu số hoặc phanh tay sai sẽ làm interlock mất tác dụng.

### 6.2. Toyota (ví dụ Vios XP150) trên adapter không lọc được CAN (Vgate iCar Pro 2S)
Vios có bus CAN mở ở cổng OBD, nhưng Vgate (ELM327 thuần, không có lệnh lọc STN) chỉ lọc được bằng mask: nghe 8 ID của `dbc/toyota_vios.dbc` thực tế phải mở khoảng 1024/2048 ID, adapter báo `BUFFER FULL` liên tục và chỉ còn PID (rpm). Cách chắc chắn với Vgate là **hỏi–đáp chẩn đoán**, giống các app chẩn đoán thương mại: mỗi câu hỏi được lọc nhận bằng `ATCRA` đúng một ID, không nghe bus.

Toyota có hai kiểu địa chỉ:
- **ECU chẩn đoán 11-bit** (`7E0` động cơ, `7E1` hộp số, `7B0` ABS/VSC, `7C0` đồng hồ, `7A1` trợ lực lái, `780` túi khí…): gửi ở ID đó, ECU trả lời ở **ID + 8** (`7E9`, `7B8`…). Danh sách lấy từ openpilot (MIT); chức năng ghi kèm là gợi ý, chưa kiểm chứng trên Vios.
- **ECU thân xe sau gateway `750`**: byte dữ liệu đầu là **địa chỉ ECU** (ví dụ `40` = thân xe chính), ECU trả lời ở `758` với byte đầu là chính địa chỉ đó. Driver bật `ATCEA <addr>`, `ATCRA 758` và flow control `ATFCSH750 / ATFCSD<addr>300000 / ATFCSM1`. Trong YAML khai báo `ext_addr` + `ext_rx`.

Dữ liệu riêng của Toyota đời XP150 chủ yếu qua **service 0x21** (KWP ReadDataByLocalIdentifier, `21xx` → `61 xx …`), đời mới hơn qua `0x22`. Cả hai đều chỉ đọc và nằm trong whitelist `READ_ONLY_SERVICES`.

Dò trên chính chiếc xe (cùng công cụ với BMW, chọn hãng Toyota):

| Bước | App OBD Gateway | Laptop (Python) |
|---|---|---|
| Mở công cụ | **Dò dữ liệu chẩn đoán** → Hãng xe = Tự nhận theo VIN (mặc định) hoặc Toyota | `python main.py udsscan --serial COM5` (mặc định `--scheme auto`) hoặc `--scheme toyota` |
| 1. Tìm ECU | **1. Tìm ECU**: hỏi `2101` tới 10 ECU chuẩn + `750+00..FF` (~1–2 phút) | tự chạy |
| 2. Quét LID | **2. Quét DID**, dải "Chuẩn" = `2101–21FF` (~10–20 giây mỗi ECU) | `--preset chuan` hoặc `--ranges 2101-21FF,220100-2201FF` |
| 3. Chụp | giữ xe ở một trạng thái, bấm nút nhãn (như bảng §6.1) | gõ nhãn rồi Enter |
| 4. Phân tích | **4. Phân tích + gợi ý YAML** | gõ `a` |
| 5. Hồ sơ xe | **5. Lưu thành hồ sơ xe** | `--save-vehicle "Vios của tôi"` |

- Khoá ECU trong phiên: `7E1`, `750+40`. Request ghi đủ (`2181`, `22F186`). File phiên `uds_*.json` có `"scheme": "toyota"`, đọc được ở cả hai bản. File BMW cũ (v1, không có `scheme`) vẫn đọc như trước.
- Dòng gợi ý có dạng:
  ```yaml
  - { name: gear, header: "7E1", rx: "7E9", request: "2181", byte: 0, length: 1, map: { 1: "P", 2: "R", 3: "N", 4: "D" } }
  - { name: door_open, header: "750", ext_addr: "40", ext_rx: "40", rx: "758", request: "21A7", byte: 0, length: 1, bit: 2 }
  ```
  Nhiều dòng cùng request (ví dụ cửa và dây an toàn cùng nằm trong `21A7` của `750+40`) chỉ hỏi ECU **một lần** mỗi vòng poll.
- Công cụ **không** quét bừa dải `700–7FF`: frame gửi trùng ID của một message thật trên bus có thể bị ECU khác hiểu nhầm. Muốn thử ECU khác, nhập tay (`--ecus 7E1 7D0`, hoặc ô **Chọn ECU** sau khi tìm).
- **Hãng tự nhận theo VIN**: WMI `RL4` (Toyota Việt Nam), `MR0..MR3`, `MHF`, `JT…`, Lexus → Toyota; `WBA`, `WBS`, `WBX`, `WBY`, `5UX`, MINI… → BMW (bảng `src/obdpi/data/wmi.json`, theo danh sách WMI của Wikibooks). Hãng khác hoặc xe không trả lời VIN thì công cụ báo và yêu cầu chọn tay. Với `--ecus` / `--ranges` phải chọn `--scheme`, vì định dạng phụ thuộc hãng.
- Hồ sơ sinh ra dùng `mode: poll`, có `vin_pattern` (8 ký tự đầu VIN) và **`fingerprint`**: các câu hỏi chứa tín hiệu tìm được, kèm độ dài phản hồi. Lần sau cắm vào chính chiếc xe này, gateway tự nhận ra nó, kể cả khi xe không trả lời VIN (`docs/VEHICLES.md`, "Tự nhận xe"). Hồ sơ `toyota_vios.yaml` có sẵn khối mẫu (comment) để dán dòng tìm được. Giữ DBC cho adapter có lọc STN.

### 6.3. Học lệnh từ app khác qua Bluetooth HCI snoop log
App chẩn đoán thương mại đã biết sẵn lệnh cho nhiều dòng xe. Ta **không** chép code hay dữ liệu của app, mà quan sát lệnh nó gửi tới **chính xe của mình** qua Bluetooth, rồi tự viết dòng poll tương ứng.

1. Điện thoại Android: **Developer options → Enable Bluetooth HCI snoop log**, rồi tắt và bật lại Bluetooth.
2. Mở app (ví dụ Car Scanner, chọn hồ sơ Toyota), kết nối Vgate, mở màn hình xem dữ liệu trực tiếp (live data). Làm **từng thao tác một** và ghi lại giờ: P → R → N → D, đạp/nhả phanh, kéo/nhả phanh tay, mở/đóng cửa, cài/tháo dây an toàn.
3. Tắt snoop log, lấy file: `adb bugreport bug.zip`, mở zip, lấy `FS/data/misc/bluetooth/logs/btsnoop_hci.log` (vị trí khác nhau theo máy). Chép vào `logs/`.
4. Phân tích:
   ```bash
   python main.py btsnoop logs/btsnoop_hci.log                 # bảng: ngữ cảnh (ATSH/ATCRA/ATCEA) × request, số lần, byte đã đổi
   python main.py btsnoop logs/btsnoop_hci.log --transcript    # toàn bộ lệnh/phản hồi theo thời gian, đối chiếu giờ thao tác
   python main.py btsnoop logs/btsnoop_hci.log --yaml          # khung dòng poll cho các byte có đổi
   ```
   Công cụ ghép ACL → L2CAP → RFCOMM, tách dòng ELM, nhớ `ATSH`/`ATCRA`/`ATCEA`/`ATH` để giải mã phản hồi (cả khi app tắt header).
5. Đối chiếu byte đổi với thời điểm thao tác, đặt `name` cho đúng tín hiệu, dán vào hồ sơ xe và **kiểm chứng trên xe** như §6.1.

Lưu ý:
- File snoop chứa VIN và có thể chứa dữ liệu Bluetooth khác của điện thoại. Chỉ để trong `logs/` (đã nằm trong `.gitignore`), không gửi lên mạng.
- App thương mại có cả lệnh **ghi** (xoá lỗi `14`, `2E`, security access `27`, reset `11`…). Chỉ dùng lệnh đọc (`21`, `22`, mode `01`/`09`). Whitelist của obdpi từ chối mọi lệnh khác, kể cả khi dán nhầm vào YAML.
- Cách làm này chỉ quan sát lưu lượng giữa điện thoại của mình và xe của mình. Không dịch ngược, nhúng hay phân phối thư viện hoặc cơ sở dữ liệu của app.

## 7. Path C: đấu dây sau gateway
Dùng USB-CAN hoặc CAN HAT nối vào bus CAN nội bộ, ví dụ ở giắc gateway hoặc giắc cảm biến góc lái. Cách này **can thiệp vật lý vào xe**: cần chủ xe đồng ý, có người có chuyên môn điện ô tô làm cùng, và luôn bật `listen-only`. Phần mềm chỉ cần đổi `transport.type: socketcan`.
