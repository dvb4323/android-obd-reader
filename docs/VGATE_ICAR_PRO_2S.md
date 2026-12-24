# Vgate iCar Pro 2S: có dùng được cho Pi4 không?

**Kết luận ngắn:** **DÙNG ĐƯỢC, và nên dùng nó trước khi mua thêm phần cứng.** Vgate kết nối với Pi4 qua Bluetooth Classic SPP (RFCOMM). Trên Pi chạy Android (nền chính), app OBD Gateway dùng `BluetoothSocket` với UUID SPP `00001101-...`, giống cách các app OBD Android vẫn làm. Trên Raspberry Pi OS, bản Python dùng socket RFCOMM của BlueZ. Adapter chắc chắn làm được phần poll PID, VIN, DTC và UDS. Khả năng **nghe CAN thụ động có lọc ID** (thứ cần cho vô-lăng, phanh, cần số) thì *nhiều khả năng* làm được, nhưng phải xác nhận bằng `python main.py probe` trên xe thật. Chỉ mua thêm adapter khác khi probe cho thấy không đạt.

## 1. Thông số đã xác minh được

| Hạng mục | Thông tin | Nguồn |
|---|---|---|
| Bluetooth | 5.2 (một số listing ghi 5.3) | Vgate store, eBay |
| Cách kết nối | **Android/Windows:** tìm thiết bị `Android-Vlink`, **pair với PIN `1234`**, rồi kết nối trong app. **iOS:** không pair, kết nối trong app | Vgate store |
| Suy ra | Adapter là **dual-mode**: Classic SPP cho Android/Windows (pair bằng PIN là cơ chế của Classic) và BLE cho iOS. Pi4 dùng nhánh Classic SPP | Suy luận từ hướng dẫn pair |
| Firmware | Tương thích lệnh ELM327 **v2.3**, phần cứng v2.3 | Manual (manuals.plus), review iamcarhacker |
| Bộ lọc | "Up to **208** groups pass, block, and flow control filters" | Vgate store |
| Tốc độ | Quảng cáo "baudrate 3 Mbps". Reviewer đo **~21 ms/phản hồi** (vLinker MS là ~7 ms) | Vgate store, iamcarhacker |
| Nguồn điện | Hoạt động ~34 mA, **tự ngủ ~3 mA**, tự thức dậy | Vgate store |
| Firmware update | Có cập nhật online. Hàng nhái không cập nhật được | Vgate store |
| Phạm vi app | Chỉ có OBD generic phía động cơ (không có full-system, coding). **Không ảnh hưởng** vì obdpi tự nói chuyện với adapter bằng AT command | iamcarhacker |

**Chưa có tài liệu nào xác nhận:** hành vi của `ATMA` (monitor), kích thước buffer, và adapter có hỗ trợ lệnh kiểu STN (`STFAP`/`STMA`) hay không. Cách nói "pass/block/flow control filters" trùng với thuật ngữ của chip STN (OBDLink), nên có thể có. **obdpi tự dò lúc chạy** (`STI`, `STFAP`, rồi `STFPA`) và nếu không có thì quay về filter ELM chuẩn (`ATCRA` / `ATCF` + `ATCM`).

## 2. Dùng được cho việc gì

| Việc | Đánh giá | Ghi chú |
|---|---|---|
| Pi4 kết nối qua Bluetooth | ✅ | **Android**: ghép đôi PIN 1234 trong Settings, chọn `Android-Vlink` trên app. Kết nối thử lần lượt SPP secure → insecure → kênh cố định. **Pi OS**: BlueZ pair rồi mở RFCOMM kênh 1 (`channel: auto` thử kênh 1..5) |
| Poll PID: rpm, tốc độ, bàn đạp ga (0x5A/0x49), nhiệt độ, điện áp | ✅ | ~21 ms/PID. Với `fast_response`, vòng 3 PID chính đạt khoảng 10 Hz |
| VIN, DTC | ✅ | Đọc 1 lần khi kết nối |
| UDS 0x22 (Path B, xe có gateway) | ✅ (về mặt lệnh) | Cần biết DID của hãng. Xem REVERSE_ENGINEERING.md |
| **Nghe CAN có lọc 4–10 ID** (vô-lăng, phanh, số) | ⚠️ Cần probe | Khoảng 5 ID × 50–100 Hz = 250–500 frame/s, nằm trong khả năng của một adapter ELM v2.3 tốt |
| Nghe **toàn bộ** bus 500k không lọc | ❌ Không trông đợi | Khoảng 2000–3000 frame/s là quá sức mọi adapter Bluetooth dạng ELM, sẽ bị `BUFFER FULL`. obdpi tự khởi động lại monitor nên log vẫn có, chỉ bị thủng. Khi reverse-engineer nên ghi theo nhóm ID, hoặc dùng USB-CAN |

## 3. Lưu ý thực tế khi cắm thường trực trên xe

1. **Mỗi lúc chỉ 1 thiết bị kết nối SPP.** Khi Pi đang kết nối, điện thoại sẽ không kết nối được, và ngược lại. Hãy tắt app Android hoặc Bluetooth của điện thoại khi test Pi.
2. **Tự ngủ khi tắt xe.** Pi sẽ thấy `link_down` và tự kết nối lại với backoff (1 s, tăng dần tới 15 s). Không cần can thiệp.
3. **Dòng ngủ 3 mA** là chấp nhận được. Nếu xe để lâu nhiều ngày thì nên rút adapter.
4. **Kiểm tra hàng thật.** Chạy `probe` và xem các dòng `ATI`, `AT@1`, `STI`. Bản thật trả `ELM327 v2.3`. Clone kém thường trả `v1.5` hoặc `v2.1` và lỗi lặt vặt.
5. **Đừng gửi lệnh ghi.** obdpi chặn ở mức code: chỉ cho phép các service đọc `01 02 03 06 07 09 0A 19 22`. Mọi lệnh như `04` (xoá lỗi) hay `2E`/`2F`/`31` đều bị từ chối.

## 4. Dùng trên Windows (Phase 0, chưa cần Pi)

1. Settings → Bluetooth → Add device → `Android-Vlink` → PIN `1234`.
2. Vào *More Bluetooth settings* → tab **COM Ports**. Ghi lại cổng **Outgoing** của `Android-Vlink`, ví dụ `COM5`.
3. Chạy `python main.py probe --serial COM5` lúc **xe đang nổ máy**, rồi đánh lái nhẹ và đạp phanh trong 10 s nghe thụ động.
4. Đọc phần **KẾT LUẬN**:
   - `BROADCAST_VISIBLE` → Path A: dùng Vgate ở mode `monitor` hoặc `hybrid`.
   - `NO_BROADCAST` → xe có gateway: Path B (UDS) hoặc Path C (đấu dây sau gateway bằng USB-CAN).
   - `PARTIAL` → thử lại, rồi quyết định.

## 4b. Kết nối trên Android (Pi AOSP hoặc điện thoại): ghép đôi một lần, app tự kết nối

App đi kèm Vgate cần hai bước "kết nối". Thực chất đó là hai việc khác nhau, và OBD Gateway cũng làm giống như vậy:

| Bước | Ở đâu | Làm mấy lần | Ý nghĩa |
|---|---|---|---|
| 1. **Ghép đôi** (pair) | Cài đặt → Bluetooth → `Android-Vlink`, PIN `1234` | **Một lần duy nhất**. Android nhớ cả khi khởi động lại | Trao khóa. Chưa có dữ liệu đi qua |
| 2. **Mở kênh dữ liệu** (RFCOMM/SPP) | Trong app: **Chọn thiết bị** → **Start** | **App tự làm** mỗi lần Start, khi mất kết nối, và khi Pi khởi động (nếu bật tự chạy) | Kênh để gửi lệnh ELM327 |

Không cần bấm "Kết nối" ở Cài đặt Bluetooth. Vgate chỉ có SPP, nên Android không có cấu hình nào để kết nối ở đó. Danh sách Chọn thiết bị chỉ hiện thiết bị **đã ghép đôi**.

**Vgate chỉ nhận một kết nối dữ liệu tại một thời điểm.** Trong lúc OBD Gateway đang giữ kết nối thì:
- màn hình Dò DID không kết nối được (app sẽ hỏi có dừng gateway không);
- app OBD khác, điện thoại hay laptop cũng không kết nối được.

Ngược lại cũng vậy: tắt hoặc ngắt các app và thiết bị khác trước khi Start gateway.

Gateway được thiết kế để kết nối lại nhiều lần mà không cần thao tác. Từ 0.4.0, khi dừng hoặc khởi động lại gateway trong lúc đang kết nối dở:
- socket dở dang bị cắt ngay (trước đây nó có thể kết nối xong sau đó và giữ Vgate);
- lần mở lại chờ đủ 1 s cho Vgate nhả kết nối cũ;
- màn hình Dò DID tự trả Bluetooth khi gateway Start.

**Kết nối được một lần rồi không vào được nữa**: xem log bằng `adb logcat -s obdpi`.

| Log | Nguyên nhân, cách xử lý |
|---|---|
| `RFCOMM SPP ... lỗi: read failed, socket might closed or timeout` rồi `đã kết nối (SPP insecure / kênh 1)` | Bình thường: cách đầu bị từ chối, cách sau được |
| `Không kết nối được Vgate ... (SPP, SPP insecure, kênh 1)` lặp lại | Vgate đang bị thiết bị hoặc app khác giữ, hoặc adapter kẹt phiên cũ. **Rút Vgate ra khoảng 10 s rồi cắm lại.** Nếu vẫn lỗi, tắt rồi bật Bluetooth trên Pi |
| `Transport elm không dừng trong 5.0s` | Bản trước 0.4.0: kết nối dở chưa bị cắt khi dừng. Cài bản mới |
| `Chưa cấp quyền Bluetooth` / `MAC ... không hợp lệ` | Bấm "Cấp quyền", hoặc "Chọn thiết bị" lại |
| Kết nối được nhưng `NO DATA` / `UNABLE TO CONNECT` | Bluetooth đã thông, nhưng xe chưa bật khóa điện (ON) hoặc protocol sai. Không phải lỗi Bluetooth |

## 5. Khi nào mới cần adapter khác?

| Triệu chứng sau khi probe hoặc chạy thử | Giải pháp |
|---|---|
| Có broadcast, nhưng **kể cả khi đã lọc** vẫn liên tục `BUFFER FULL`, mất >20% frame | OBDLink MX+ (STN, Bluetooth), hoặc USB-CAN |
| `NO_BROADCAST` và không tìm được DID UDS | USB-CAN (CANable/candleLight) đấu vào CAN phía sau gateway |
| Cần log toàn bus để reverse-engineer nhanh | USB-CAN, cắm thẳng laptop Windows và dùng SavvyCAN (`interface: slcan`/`gs_usb`) |

Kiến trúc obdpi tách lớp transport, nên đổi adapter **chỉ cần đổi config**, phần decode, state, WebSocket và UI của teammate không phải sửa gì.

## Nguồn
- [Vgate iCar Pro 2S: trang sản phẩm Vgate (vgatemall.com)](https://vgatemall.com/products-detail/i-80)
- [Vgate iCar Pro 2S Review (iamcarhacker.com)](https://iamcarhacker.com/?p=38791)
- [Vgate iCar Pro 2S: manuals.plus (thông số v2.3, 4095 bytes/lần đọc)](https://manuals.plus/ae/1005007442883364)
- [Listing eBay ghi Bluetooth 5.3](https://www.ebay.com/itm/355959365087)
