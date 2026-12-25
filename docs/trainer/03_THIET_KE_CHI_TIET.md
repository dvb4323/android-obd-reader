# Thiết kế chi tiết phiên tập và dữ liệu

## CT1 · Vòng đời một lượt

```mermaid
stateDiagram-v2
    [*] --> Preparing
    Preparing --> AwaitCue: Bắt đầu khi đủ điều kiện
    AwaitCue --> Running: Khung hình hiệu lệnh xuất hiện
    Running --> Between: Bài phản xạ, xong một hiệu lệnh
    AwaitCue --> Between: Bài phản xạ, đạp sớm
    Between --> AwaitCue: Đã nhả phanh và hết 1,2 giây xem kết quả
    Between --> Finished: Đủ 5 lần hoặc đạp sớm quá 2 lần
    Running --> Paused: Dữ liệu mất hoặc app ra nền
    AwaitCue --> Paused: Điều kiện thay đổi
    Paused --> AwaitCue: Tiếp tục khi đủ điều kiện
    Running --> Finished: Đạt hoặc hết hạn hoặc vượt ngưỡng bài
    AwaitCue --> Finished: Hủy lượt
    Running --> Finished: Hủy lượt
    Paused --> Finished: Kết thúc sớm
    Finished --> Preparing: Tập lại bằng lượt mới
```

Ở Preparing, học viên có thể quay lại danh sách. Bắt đầu tạo một mã lượt và lưu bản ghi đang mở trước khi cho hiện hiệu lệnh. Nếu ghi lỗi, giữ màn chuẩn bị và cho thử lại. Mỗi hiệu lệnh có một mã riêng. Phản hồi UI đến muộn, thuộc lượt cũ hoặc trùng mã đã xử lý đều bị bỏ qua. Tại thời điểm hiện hiệu lệnh, kiểm tra lại phanh đã nhả cho hai bài phanh. Nếu đã đạp, yêu cầu nhả và phát hiệu lệnh mới khi hợp lệ.

Khi mất dữ liệu hoặc ra nền, hủy mốc giữ và cạnh bàn đạp đang theo dõi. Khi trở lại app, hiển thị trạng thái tạm dừng. Sau khi học viên bấm tiếp tục, kiểm tra lại toàn bộ điều kiện rồi tạo hiệu lệnh mới. Thời gian hoạt động của lượt là tổng các khoảng Running. Bài phản xạ dùng mốc hiệu lệnh mới cho từng phép đo. Đổi loại nguồn giữa lượt thì kết thúc lượt cũ với trạng thái gián đoạn và yêu cầu bắt đầu lượt mới.

## CT2 · Xử lý mẫu và đồng hồ

Dùng một đồng hồ đơn điệu của thiết bị cho mốc hiển thị và mốc quan sát. Đề xuất truyền cùng nguồn đồng hồ vào tham số `clock` của VehicleClient và bộ quản lý phiên để dùng được `receivedAtMs`. Giữ thời gian lịch riêng cho lịch sử. Hàng đợi đầu vào có thứ tự thời gian. Với các sự kiện cùng mốc, ưu tiên mất điều kiện, sau đó xử lý mẫu hợp lệ, cuối cùng mới xét hết hạn. Chỉ chấp nhận mẫu đạp thuộc hiệu lệnh hiện tại và đến sau khi đã xác nhận hiển thị. Vẽ lại UI giữ nguyên mốc ban đầu.

Bỏ qua `seq` đã xử lý trong cùng kết nối. Sau khi ngắt và nối lại, xóa mẫu nền và chờ mẫu mới của kết nối mới. Nếu không quan sát được một đoạn mẫu (nhảy số thứ tự), quy ước bản đầu là coi phép đo đang thực hiện bị gián đoạn, bởi trong khoảng đó người học có thể đã nhả phanh. Theo dõi tỷ lệ gián đoạn khi chạy trên Pi để đánh giá quy ước này. Không cộng thời gian giữ bằng cách đếm số snapshot.

Mỗi nhịp kiểm tra, kể cả khi luồng snapshot im lặng, kiểm tra trạng thái kết nối và `latest()`. Snapshot mất, cũ, khóa tập hoặc trường cần dùng không hợp lệ đều dẫn đến tạm dừng trước khi xét kết quả. Đồng hồ có thể cập nhật thanh tiến độ trên UI giữa hai mẫu. Chỉ xác nhận giữ đủ lâu khi có **mẫu mới hợp lệ** chứng minh điều kiện vẫn còn đạt tới mốc đó.

## CT3 · Bảng chấm và ca biên

| Bài | Khi bắt đầu | Trong lúc tập | Khi kết thúc |
|---|---|---|---|
| Giữ phanh | Phanh nhả. Sau hiệu lệnh, cạnh nhả → đạp tại t1 mở đoạn giữ | Mỗi mẫu vẫn đạp cho thời gian giữ bằng t − t1. Phanh nhả đặt lại t1 | Mẫu hợp lệ xác nhận ≥3.000 ms liên tục trước hoặc đúng hạn toàn bài thì đạt |
| Phản xạ phanh | Phanh nhả. Chờ ngẫu nhiên 1–4 giây rồi ghi t0 lúc UI hiển thị hiệu lệnh | Cạnh nhả → đạp đầu tiên cho số đo t1 − t0. Kịp khi 100 ≤ t1 − t0 ≤ 1.500 ms, quá hạn thì lỡ. Đạp trước t0 hoặc dưới 100 ms là đạp sớm, phát lại hiệu lệnh. Nếu hệ thống gián đoạn thì hủy riêng phép đo đang mở | Đủ 5 lần: đạt khi kịp ≥4 lần. Đạp sớm lần thứ 3 thì kết thúc, chưa đạt |
| Giữ ga | Có vị trí bàn đạp và RPM hợp lệ. Mock bắt đầu với ga dưới biên dưới | Mẫu đầu tiên trong vùng mở đoạn chấm 10.000 ms. Hai biên đều thuộc vùng. Ra ngoài thì vẫn chấm tiếp và tính một lần ra khỏi vùng. Gián đoạn thì bỏ đoạn đang chấm và làm lại từ đầu | Trong mock, ở trong [15, 25]% ít nhất 80% thời gian thì đạt. Không vào vùng trong 5.000 ms thì chưa đạt. RPM >2.500 thì chưa đạt với lý do vượt giới hạn, kiểm tra trước khi công nhận kết quả |

### Căn cứ cho luật bài phản xạ

| Luật | Giá trị | Căn cứ |
|---|---|---|
| Đạp sớm | Trước hiệu lệnh hoặc <100 ms | Cùng định nghĩa false start của bài đo phản xạ PVT [1], [2] |
| Khoảng chờ | Ngẫu nhiên 1–4 giây | Cùng khoảng với PVT-B, bản rút gọn của PVT [1]. Người học không đoán được nhịp |
| Hạn 1.500 ms | Giữ từ bản trước | Rộng hơn mức khoảng 0,7 giây khi tài xế đã chờ sẵn tín hiệu [3]. Có thể siết lại sau khi có số liệu người học |
| 5 lần, kịp ≥4, đạp sớm ≤2 | Nhóm tự chọn | **Chưa có căn cứ từ tài liệu.** Cần chạy thử với người học rồi chốt cùng GVHD |

Trung bình, nhanh nhất và độ dao động (độ lệch chuẩn mẫu) chỉ tính các lần kịp, nên phải đọc cùng số lần kịp. Với 5 lần đo, độ dao động chỉ là ước lượng thô. PVT đo sự tỉnh táo bằng nút bấm, Trainer chỉ mượn cách định nghĩa phép đo và không suy ra mức độ tỉnh táo. Số đo còn gồm độ trễ gateway và nhịp mẫu khoảng 33 ms, cần báo cáo kèm kết quả đo bằng video.

[1] Basner, Mollicone, Dinges (2011), *Validity and Sensitivity of a Brief Psychomotor Vigilance Test (PVT-B)*, Acta Astronautica 69, [PMC3197786](https://pmc.ncbi.nlm.nih.gov/articles/PMC3197786).
[2] Basner, Dinges (2011), *Maximizing Sensitivity of the Psychomotor Vigilance Test (PVT) to Sleep Loss*, SLEEP 34(5), [PMC3079937](https://pmc.ncbi.nlm.nih.gov/articles/PMC3079937).
[3] Green, [*Driver Reaction Time*](https://visualexpert.com/Resources/reactiontime.html), trang tổng hợp của tác giả. Khi viết báo cáo nên trích bài gốc: Green (2000), *How Long Does It Take to Stop?*

### Cách chấm bài giữ ga

Đoạn chấm có độ dài cố định để hai lượt so sánh được với nhau. Bản trước dừng ngay khi giữ đủ 2 giây nên không đo được độ đều. Mỗi vị trí bàn đạp được tính cho khoảng thời gian tới mẫu kế tiếp, vì vậy mẫu đến không đều không làm lệch kết quả. Gọi x là vị trí ga, T = 20% là giữa vùng:

| Số đo | Cách tính | Trả lời câu hỏi |
|---|---|---|
| Trong vùng | Thời gian 15 ≤ x ≤ 25 chia cho thời gian chấm, làm tròn xuống | Giữ đúng vùng được bao lâu |
| Ga trung bình | Trung bình x theo thời gian | Thường đạp sâu hay nhẹ quá |
| Độ dao động | Độ lệch chuẩn của x | Chân có đều không |
| Sai lệch | RMSE = √(trung bình (x − T)²) = √((ga trung bình − T)² + độ dao động²) | Tổng hợp cả lệch vị trí và không đều |
| Ra khỏi vùng, vào vùng sau | Số lần rời vùng, thời gian từ hiệu lệnh tới lần đầu vào vùng | Có phải sửa nhiều không, tìm vùng nhanh không |

Chọn RMSE thay cho trung bình sai số tuyệt đối, và độ lệch chuẩn cho độ đều, theo mục *Errors* của Zelaznik trong *Encyclopedia of Sport and Exercise Psychology* (2014), [SAGE](https://sk.sagepub.com/ency/edvol/embed/encyclopedia-of-sport-and-exercise-psychology/chpt/errors). **Nhóm mới đọc được phần trích, bài đầy đủ cần tài khoản thư viện. Đọc bản đầy đủ trước khi trích trong báo cáo.** Đẳng thức RMSE ở bảng trên là biến đổi toán học, không cần nguồn. Vùng 15–25%, 10 giây, mức 80% và hạn 5 giây là **nhóm tự chọn, chưa có căn cứ từ tài liệu**, cần thử với người học rồi chốt cùng GVHD.

Đề xuất thời hạn mock cho bài giữ phanh là 15.000 ms thời gian hoạt động kể từ hiệu lệnh, cộng qua các lần tiếp tục. Đây là tham số thiết kế mới. Bài phản xạ có hạn riêng theo từng hiệu lệnh. Mẫu đúng hạn được xét trước khi đóng lượt. Mẫu muộn không thể biến lượt hết hạn thành đạt. Nếu vừa mất điều kiện ở thời hạn, trả về gián đoạn/tạm dừng tương ứng. Các con số demo cần được thay bằng bộ ngưỡng đã xác minh khi nghiệm thu xe.

### Số đo trên biểu đồ tiến bộ

| Bài | Trục dọc | Lý do |
|---|---|---|
| Giữ phanh | Số lần nhả sớm | Thời gian giữ luôn dừng ở 3 giây khi đạt nên không cho thấy tiến bộ |
| Phản xạ phanh | Trung bình của lượt, giây | Chỉ tính các lần kịp nên phải đọc cùng dấu đạt/chưa đạt. Không vẽ vạch mục tiêu vì điều kiện đạt là số lần kịp, không phải trung bình |
| Giữ ga | Tỷ lệ thời gian trong vùng, % | Vạch mục tiêu 80% trùng điều kiện đạt. Lượt dừng sớm vì vòng tua không được vẽ vì đoạn chấm ngắn hơn |

Biểu đồ dùng cùng tập lượt với dòng thành tích: đã có kết quả đạt hoặc chưa đạt, theo luật hiện tại. Trục ngang là thứ tự lượt, không phải ngày. Trục dọc luôn bắt đầu từ 0. Không nối qua lượt thiếu số đo. Biểu đồ mô tả kết quả đã đo, chưa phải bằng chứng thống kê về mức tiến bộ.

## CT4 · Lưu phiên và khôi phục

Đề xuất dùng SQLite trong bộ nhớ riêng của Trainer. Một hàng ứng với một lượt. Phần tham số và số đo có cấu trúc riêng cho từng bài có thể lưu dạng JSON có phiên bản. Mã lượt là khóa chính. Màn lịch sử đọc theo thời điểm gần nhất. Cột `score_json` lưu số đo riêng của từng bài: từng lần phản xạ và số lần đạp sớm, số lần nhả phanh sớm, hoặc các số đo giữ ga. Bài phản xạ và bài giữ ga dùng `rule_version` 2. Bản ghi theo luật cũ vẫn xem được với mục tiêu lúc tập nhưng không tính vào thành tích.

| Trường | Kiểu / đơn vị | Ý nghĩa |
|---|---|---|
| attemptId, exerciseId, ruleVersion | TEXT | UUID, loại bài và phiên bản thuật toán |
| learnerId | TEXT, có thể trống | Người tập của lượt. Trống là Khách, gồm cả các lượt lưu trước khi có tính năng này |
| source, environment, profileRef | TEXT | Loại nguồn SDK, môi trường thử và mã hồ sơ hiệu chỉnh. Cho phép môi trường chưa xác minh |
| params | JSON | Lưu bản sao ngưỡng và đơn vị khi bắt đầu, kể cả thời hạn và giới hạn RPM nếu có |
| startedAt, endedAt | INTEGER, epoch ms | Thời gian lịch. endedAt trống khi lượt còn mở |
| activeMs, measurement | INTEGER ms, JSON | Tổng thời gian hoạt động và số đo có đơn vị. Giá trị chưa đo được để trống |
| status, reason, pauseCount | TEXT, TEXT, INTEGER | Đang mở, đạt, chưa đạt, chủ động kết thúc hoặc gián đoạn. Lưu lý do và số lần tạm dừng |

Bảng `learners` chỉ có mã UUID và tên. Người đang chọn được nhớ riêng ngoài cơ sở dữ liệu. Mã người tập được chốt khi bấm Bắt đầu và đi theo lượt tới lúc lưu. Xóa người tập và các lượt của họ nằm trong một giao dịch, nên không còn dữ liệu sót lại.

Khi thử với người học, nên nhập mã như P01 thay cho tên thật và giữ bảng đối chiếu ở nơi khác. Như vậy số liệu trên thiết bị và trong báo cáo không trực tiếp chỉ ra ai là ai.

Khi tạm dừng, cập nhật thời gian tích lũy và nguyên nhân. Khi kết thúc, cập nhật hàng theo mã lượt trong một giao dịch với điều kiện trạng thái đang mở. Nếu ghi lỗi, giữ kết quả trong bộ nhớ, hiện “Chưa lưu được” và thử lại cùng mã. Khi ứng dụng khởi động lại sau khi tiến trình chết, chuyển hàng còn mở sang “Gián đoạn” với nguyên nhân “Phiên trước bị đóng”, giữ số liệu ở lần lưu cuối. Thao tác tái tạo Activity trong cùng phiên phải dùng lại mã lượt. Tập lại luôn tạo UUID mới.
