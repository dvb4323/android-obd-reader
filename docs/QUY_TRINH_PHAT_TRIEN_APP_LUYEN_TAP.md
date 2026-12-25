# Quy trình phát triển ứng dụng luyện tập ga/phanh

Kế hoạch cho nhóm hai người, dựa trên repo ở commit `320855c`. Đầu ra là ứng dụng Kotlin chạy trên màn hình Raspberry Pi. Học viên chọn bài, nhận hiệu lệnh, thao tác bàn đạp và xem kết quả. Gateway hiện có cung cấp trạng thái xe. Ứng dụng luyện tập quyết định khi nào bắt đầu, tạm dừng và chấm bài.

## 1. Chốt phạm vi và giao diện dữ liệu

Đề xuất thêm module ứng dụng `:trainer` vào project Gradle trong `android/`, dùng `implementation(project(":client"))`. Trên Pi cài hai APK, OBD Gateway và Trainer. Trainer dùng `VehicleClient` qua WebSocket ở `ws://127.0.0.1:8765` khi chạy cùng máy với gateway. Khai báo quyền Internet và cho phép kết nối WebSocket cục bộ theo [hướng dẫn Android](../android/README.md). Người phụ trách gateway tiếp tục quản lý Bluetooth, OBD, DBC và điều kiện an toàn.

Trong buổi đầu, hai người ghi lại image đang chạy trên Pi và thống nhất với GVHD cách nghiệm thu yêu cầu Android Automotive OS. Repo hiện mô tả LineageOS và app Android. Ghi rõ môi trường sử dụng cho từng lần demo. Thống nhất danh sách tín hiệu tối thiểu, ý nghĩa, đơn vị và cách hiển thị khi thiếu tín hiệu theo [hợp đồng dữ liệu](CONTRACT.md).

| Chức năng | Dữ liệu sử dụng | Quyết định cho bản đầu |
|---|---|---|
| Cho phép bắt đầu | Kết nối, snapshot còn mới, `interlock.ok`, `valid` cho từng tín hiệu cần dùng | Khi bị khóa, hiện lý do từ gateway. Các điều kiện hiện tại gồm máy nổ, xe đứng yên theo ngưỡng cấu hình, số N và đã kéo phanh tay |
| Bài phanh | `brake_on`, kiểu boolean | Dùng để phát hiện đạp, nhả và đo thời gian giữ. Đủ cho hai bài phanh bên dưới |
| Bài ga | `accel_pct` là vị trí bàn đạp, `rpm` là vòng tua | Hiển thị % bàn đạp và khoảng mục tiêu. Hiệu chỉnh theo xe trước khi áp dụng ngưỡng trên xe thật |
| Chấm mức phanh theo % | `brake_pct` | Chỉ thêm sau khi có bằng chứng xe cung cấp giá trị đáng tin cậy |

## 2. Định nghĩa bài tập trước khi viết màn hình

Các con số dưới đây là tham số **cho bản mô phỏng**. Bài trên xe thật cần ngưỡng được thống nhất theo chiếc xe và quy trình thực nghiệm của nhóm.

| Thứ tự | Hướng dẫn cho học viên | Quy tắc và kết quả hiển thị |
|---|---|---|
| 1. Giữ phanh | “Khi có hiệu lệnh, đạp và giữ phanh 3 giây” | Chờ tín hiệu nhả phanh hợp lệ trước hiệu lệnh. Sau lần chuyển nhả → đạp, bắt đầu tính giữ. Nhả sớm thì bộ đếm giữ về 0. Đủ 3 giây liên tục thì đạt. Hiện thời gian đã giữ |
| 2. Phản xạ phanh | “Đạp phanh khi xuất hiện hiệu lệnh” | Chỉ phát hiệu lệnh khi phanh đã nhả. Lấy mốc từ khi hiệu lệnh hiện trên màn hình tới lần đầu app quan sát nhả → đạp. Với ngưỡng demo 1,5 giây, đúng hạn được tính đạt, quá hạn tính chưa đạt. Hiện thời gian phản xạ do app đo |
| 3. Giữ ga trong vùng | “Đưa bàn đạp ga vào vùng được tô sáng và giữ 2 giây” | Demo dùng 20% ±5 điểm phần trăm. Ra ngoài vùng thì đếm giữ lại từ đầu. Hiện % hiện tại, dải mục tiêu và thời gian giữ. Có thể tham khảo cách dùng giới hạn vòng tua trong [ví dụ Python](../examples/trainer_console.py) |

Đặt thời hạn toàn bài độc lập với thời gian cần giữ. Lưu các tham số cùng kết quả để có thể giải thích vì sao một lượt đạt hoặc chưa đạt. Ví dụ Kotlin [SampleChallenges.kt](../android/client/src/main/kotlin/com/obdpi/client/sample/SampleChallenges.kt) đã có khung kiểm tra tín hiệu. Khi triển khai bài phản xạ, cần xử lý trường hợp phanh đã đạp trước hiệu lệnh và trường hợp mẫu đầu tiên báo đạp đến sau hạn.

## 3. Xây một lượt tập hoàn chỉnh

1. **Màn chọn bài** hiển thị nguồn dữ liệu (mô phỏng, phát lại, xe thật), trạng thái kết nối và các bài hiện có. Nguồn có thể lấy từ `snapshot.link.type`. Ghi đúng “chưa có dữ liệu” cho tín hiệu chưa nhận được.
2. **Màn chuẩn bị** hiển thị hướng dẫn, trạng thái bàn đạp và lý do chưa thể bắt đầu. Chỉ cho bắt đầu khi từng điều kiện cần cho bài đều đạt.
3. **Màn luyện tập** ưu tiên một hiệu lệnh lớn, một giá trị thực và tiến độ. Đưa nút kết thúc lượt vào tầm nhìn. Khi phiên bị tạm dừng, hiển thị nguyên nhân và ngừng tính giờ.
4. **Màn kết quả** hiển thị đạt/chưa đạt, số đo quyết định kết quả, ngưỡng mục tiêu và nút tập lại. Lượt bị gián đoạn hoặc học viên chủ động kết thúc có trạng thái riêng. Khi đã có hai bài ổn định, bổ sung lịch sử cục bộ.

Trong module Trainer, tách phần hiển thị, phần quản lý phiên và hàm chấm từng bài. Chẳng hạn, Activity hiển thị trạng thái từ ViewModel. ViewModel quản lý một `VehicleClient` và chuyển mẫu hợp lệ cho bộ chấm Kotlin thuần. Bộ chấm nhận thời điểm và trạng thái bàn đạp làm đầu vào. Nhờ vậy, nhóm có thể kiểm tra các mốc thời gian chính xác mà không cần khởi động Android hoặc chờ đồng hồ thật.

| Trạng thái | Chuyển tiếp và hành vi |
|---|---|
| Chờ dữ liệu → Sẵn sàng | SDK có snapshot mới, interlock cho phép, các tín hiệu của bài hợp lệ |
| Sẵn sàng → Đang tập | Học viên bấm bắt đầu và hoàn tất điều kiện ban đầu của bài. Ghi mốc hiệu lệnh bằng đồng hồ đơn điệu của app |
| Đang tập → Tạm dừng | `latest() == null`, interlock bị khóa, tín hiệu cần dùng hết hạn hoặc app ra nền. Có nhịp kiểm tra kể cả khi WebSocket im lặng |
| Tạm dừng → Sẵn sàng | Kiểm tra lại điều kiện, yêu cầu học viên tiếp tục. Đặt lại thời gian giữ liên tục. Với bài phản xạ, bỏ phép đo bị ngắt và phát hiệu lệnh mới |
| Đang tập → Kết thúc | Chấm theo thời điểm mẫu và hạn đã định, ghi một kết quả cho mỗi lượt. Vẽ lại màn hình hoặc nhận thêm snapshot sau đó không tạo thêm kết quả |

Với bài phản xạ, dùng cùng đồng hồ đơn điệu phía Trainer cho mốc hiệu lệnh và thời điểm app quan sát tín hiệu. Kiểm tra thay đổi qua các mẫu mới, tránh dùng lại snapshot cũ như một thao tác mới. Tần số phát trạng thái 30 Hz và tần số đọc bàn đạp từ xe là hai đại lượng cần đo riêng. Ghi rõ kết quả phản xạ còn bao gồm độ trễ thu nhận và truyền tín hiệu.

## 4. Lịch triển khai cho hai người

Ước lượng bốn tuần làm việc, có thể điều chỉnh theo lịch mượn xe. A phụ trách Trainer, B phụ trách gateway và dữ liệu xe. Hai người cùng kiểm tra ở cuối mỗi mốc.

| Mốc | A – Ứng dụng học viên | B – Gateway và xe | Bằng chứng hoàn thành |
|---|---|---|---|
| Tuần 1, kết nối | Tạo `:trainer`, dùng SDK hiển thị nguồn dữ liệu, kết nối, phanh và lý do khóa. Viết bài giữ phanh xuyên suốt bốn màn hình | Chuẩn bị mock và các thao tác kiểm thử, xác nhận image trên Pi, chạy khảo sát xe khi có thể | Demo giữ phanh đạt trên mock, nhả sớm đặt lại bộ đếm, dừng gateway làm Trainer tạm dừng |
| Tuần 2, bài tập | Hoàn thiện phản xạ phanh và giữ ga. Kiểm thử chấm điểm bằng chuỗi mẫu có thời điểm xác định | Xác minh PID bàn đạp ga, ghi log có nhãn cho phanh chân, cần số và phanh tay. Hoàn thiện mapping rồi đối chiếu với thao tác quan sát được | Mỗi bài có ít nhất một ca đạt, một ca chưa đạt và một ca mất dữ liệu. Bảng tín hiệu xe ghi rõ tín hiệu nào đã xác minh |
| Tuần 3, tích hợp Pi | Bổ sung lịch sử, xử lý ra nền, thử lại, chữ và nút trên màn hình thật | Cài hai APK, thử kết nối lại và phát lại log. Đối chiếu dữ liệu PID bằng CSV tín hiệu, dữ liệu CAN bằng log thô và DBC đúng xe | Có phiên chạy trên Pi với nguồn dữ liệu được ghi rõ. So sánh kết quả chấm với thao tác đã đánh dấu |
| Tuần 4, thực nghiệm | Sửa lỗi ảnh hưởng chấm điểm, tổng hợp kết quả và hướng dẫn sử dụng | Đo độ trễ, chạy lâu, kiểm tra khởi động lại và lưu số liệu | Hai người chạy biên bản nghiệm thu, lưu phiên bản APK/config/DBC, log, bảng đo và video minh họa |

Nếu chưa xác minh được tín hiệu trên xe, A vẫn hoàn thiện bài bằng mock và B ghi rõ tín hiệu đang thiếu. Hồ sơ xe hiện để `decoder.signals: {}`, nên trước khi nghiệm thu bài trên xe cần xác minh tối thiểu phanh chân, bàn đạp ga và các tín hiệu mà interlock phụ thuộc. Với bài chấm cần thời gian chính xác, ưu tiên đo độ trễ trước khi chốt ngưỡng đánh giá.

## 5. Buổi lập trình đầu tiên

1. Mở thư mục `android/` bằng Android Studio với JDK 17 và SDK đã cấu hình theo [README Android](../android/README.md). Từ thư mục đó, trên Windows chạy `.\gradlew.bat :core:test :client:test :gateway:assembleDebug` để kiểm tra trạng thái ban đầu.
2. Cài OBD Gateway lên emulator. Chọn `mock.yaml`, bấm Start và quan sát trạng thái trên màn hình chẩn đoán. Dùng cấu hình giả lập `idle` khi cần thao tác lặp lại theo ý người kiểm thử. Phương án trên laptop sau khi cài các phụ thuộc Python là `python main.py mock --scenario idle` từ gốc repo. Nếu gateway chạy trên laptop, emulator Android chuẩn kết nối tới `ws://10.0.2.2:8765`.
3. Tạo module Android application `:trainer`, khai báo trong `settings.gradle.kts`, thêm phụ thuộc `:client`. Cài Trainer trên cùng emulator. Cho hiển thị `brakeOn`, `isValid("brake_on")`, `interlockOk` và lý do khóa. Dùng `VehicleClient.latest()` để phát hiện dữ liệu quá hạn. Tham khảo [VehicleClient.kt](../android/client/src/main/kotlin/com/obdpi/client/VehicleClient.kt).
4. Dùng mock để tạo chuỗi “nhả → đạp 2 giây → nhả → đạp 3 giây”. Có thể điều khiển qua lệnh `sim_set` với `brake_on` theo [hợp đồng WebSocket](CONTRACT.md). Cho học viên thấy lượt giữ đầu bị ngắt và lượt sau đạt. Lặp lại với gateway bị dừng giữa chừng.
5. Kết thúc buổi bằng bản demo ngắn và ghi lại điều kiện đã thử, kết quả mong đợi, kết quả quan sát. Đây là phiên bản đầu mà cả hai thành viên có thể dùng để phát triển song song.

## 6. Kiểm thử và bàn giao

| Tầng thử | Tình huống bắt buộc của kế hoạch | Tiêu chí |
|---|---|---|
| Logic Kotlin trên JVM | Phanh đạp sẵn, đạp đúng hạn và ngay sau hạn, nhả giữa lúc giữ, ga sát hai biên, dữ liệu mất khi đang giữ | Kết quả và thời gian khớp đặc tả. Lần đo bị ngắt không cộng vào lần sau |
| Hai APK với mock | Mất WebSocket, đổi sang D, nhả phanh tay, mất một tín hiệu riêng của bài, thoát màn hình rồi mở lại | Lý do hiển thị đúng, không chấm oan, không lưu lượt hai lần. Có thể tiếp tục sau khi đủ điều kiện |
| Pi với dữ liệu đã ghi | Đối chiếu các lần đạp/nhả và trạng thái khóa với log có nhãn | Hành vi trên màn hình khớp với mốc đã ghi. Dùng replay CAN cho dữ liệu đã giải mã được từ CAN. Nếu ga chỉ có qua PID, cần kiểm tra ga từ phiên đọc trực tiếp hoặc chuỗi mẫu lấy từ CSV |
| Pi với xe thật | Mỗi bài chạy với tín hiệu đã xác minh, thử mất kết nối, đo thao tác → màn hình và chạy lâu | Báo cáo từng số đo cùng điều kiện thử. Mục tiêu đề xuất trong repo gồm độ trễ <150 ms, luồng trạng thái 30 ±1 Hz trong 60 phút và phục hồi kết nối <20 s |

Kết quả tối thiểu nên lưu cục bộ gồm mã lượt, tên bài, bộ ngưỡng, thời điểm bắt đầu, thời gian tập hợp lệ, số đo, kết quả, nguyên nhân gián đoạn và nguồn dữ liệu. Tách lượt mô phỏng khỏi lượt thực nghiệm khi tổng hợp báo cáo. Đóng gói hai APK cùng hướng dẫn mở app, chọn nguồn, thực hiện bài và xem kết quả. Đính kèm cấu hình xe đã dùng và bảng ca thử có cột **đạt / chưa đạt / chưa thử**. Các tiêu chí thực nghiệm chi tiết nằm trong [phân tích yêu cầu](REQUIREMENTS_ANALYSIS.md).
