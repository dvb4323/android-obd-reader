# Đặc tả yêu cầu phần mềm

## Phạm vi và tác nhân

Học viên chọn bài, thực hiện theo hiệu lệnh, xem nguyên nhân và số đo sau từng lượt. Người hướng dẫn chuẩn bị môi trường, kiểm tra điều kiện xe và quan sát thử nghiệm. Gateway cung cấp tín hiệu bàn đạp, độ hợp lệ và quyết định cho phép tập. Trainer chỉ đọc trạng thái để hướng dẫn và chấm thao tác. Ba bài thuộc bản đầu là giữ phanh, phản xạ phanh và giữ ga trong vùng. Độ sâu đạp phanh, vô-lăng và xi-nhan nằm ngoài phạm vi chấm của bản này.

## Ca sử dụng

| Mã | Tiền điều kiện và tác nhân | Luồng chính | Nhánh khác và hậu điều kiện |
|---|---|---|---|
| UC1 · Thực hiện bài | Học viên mở Trainer, gateway đã cung cấp nguồn nhận diện được | Chọn bài → xem hướng dẫn → đủ điều kiện → bắt đầu → nhận hiệu lệnh → thao tác → xem kết quả | Thiếu dữ liệu thì chờ ở bước chuẩn bị. Hết hạn với dữ liệu hợp lệ thì hiện chưa đạt. Mỗi lượt kết thúc có một bản ghi |
| UC2 · Xử lý gián đoạn | Đang tập, xảy ra mất kết nối, khóa tập hoặc app ra nền | App tạm dừng → hiện lý do → dữ liệu phục hồi → học viên chọn tiếp tục → app kiểm tra tư thế ban đầu và phát lại hiệu lệnh | Người học có thể kết thúc lượt. Nếu tiến trình bị đóng, lần mở kế tiếp cho thấy lượt bị gián đoạn |
| UC3 · Xem lại | Có lượt đã kết thúc hoặc cần khôi phục | Học viên mở lịch sử → chọn lượt → xem kết quả, nguồn và bộ ngưỡng lúc tập | Chưa có lượt thì hiện trạng thái trống. Tập lại tạo lượt mới |
| UC4 · Chọn người tập | Trainer đang ở màn chọn bài | Chạm tên người tập → chọn người có sẵn hoặc thêm tên hay mã mới → các lượt sau ghi cho người đó | Không chọn thì tập với tư cách Khách. Có thể sửa tên. Xóa người tập thì xóa luôn mọi lượt của người đó sau khi xác nhận |

## Yêu cầu và điều kiện chấp nhận

| ID | Yêu cầu | Điều kiện chấp nhận quan sát được |
|---|---|---|
| FR01 | Chọn bài và nhận diện nguồn dữ liệu | Có bốn bài, hướng dẫn và nhãn nguồn. Nguồn hoặc phiên bản giao tiếp chưa xác định được thì báo chờ/không tương thích |
| FR02 | Kiểm tra điều kiện trước và trong bài | Cần snapshot mới, kết nối hoạt động, interlock cho phép, mọi đầu vào của bài hợp lệ và có giá trị. Thiếu điều kiện nào thì hiển thị lý do và khóa bắt đầu hoặc tạm dừng |
| FR03 | Chấm giữ phanh | Sau hiệu lệnh và cạnh nhả → đạp, đủ 3 giây liên tục trên mock thì đạt. Nhả trước hạn giữ thì đếm lại và tính một lần nhả sớm. Hiện số lần nhả sớm |
| FR04 | Chấm phản xạ phanh | Mỗi lượt có 5 hiệu lệnh, chờ ngẫu nhiên 1–4 giây. Phanh đạp sẵn thì chờ nhả. Cạnh đạp trong 1.500 ms sau hiệu lệnh, kể cả đúng hạn, là kịp. Đạp trước hiệu lệnh hoặc dưới 100 ms là đạp sớm và hiệu lệnh được phát lại. Đạt trên mock khi kịp ít nhất 4/5 lần và đạp sớm không quá 2 lần. Hiện từng số đo, trung bình, nhanh nhất và độ dao động |
| FR05 | Chấm giữ ga | Trên mock, đưa ga vào [15%, 25%] trong 5 giây, sau đó chấm đúng 10 giây. Đạt khi ở trong vùng ít nhất 80% thời gian. Hiện tỷ lệ trong vùng, sai lệch, độ dao động và số lần ra khỏi vùng. Chấm cả giới hạn vòng tua theo hồ sơ bài |
| FR06 | Tạm dừng, tiếp tục và kết thúc sớm | Thời gian tạm dừng bị loại khỏi thời gian hoạt động. Không cộng dồn hai đoạn giữ cách nhau bởi gián đoạn. Tiếp tục cần thao tác xác nhận. Kết thúc sớm có kết quả riêng |
| FR07 | Trình bày kết quả và lịch sử | Mỗi lượt có một mã, một kết quả, số đo có đơn vị, ngưỡng, nguồn và lý do phù hợp. Tập lại có mã mới. Mở lại app vẫn xem được lịch sử |
| FR08 | Quản lý người tập | Mỗi lượt gắn với người được chọn lúc bắt đầu hoặc với Khách. Lịch sử và thành tích chỉ tính lượt của người đang chọn. Tên không được trống, tối đa 30 ký tự, không trùng nhau kể cả khác chữ hoa thường. App nhớ người đang chọn khi mở lại |
| FR09 | Biểu đồ tiến bộ | Khi lọc lịch sử theo một bài và có từ 2 lượt có số đo, hiện biểu đồ các lượt theo thứ tự tập, tối đa 30 lượt gần nhất. Phân biệt đạt và chưa đạt bằng cả hình dạng lẫn màu. Lượt thiếu số đo để trống và được đếm. Chạm vào biểu đồ để xem số đo của từng lượt |
| FR10 | Người hướng dẫn xác nhận | Khi xe không báo số N hoặc phanh tay và gateway cho phép, ô tương ứng ở màn chuẩn bị chạm được. Mỗi mục một lần chạm, chạm lại để hủy. Gateway quyết định và tự hủy. Lượt tập lưu mục nào do người xác nhận và hiện ở kết quả, chi tiết lịch sử |
| FR11 | Chấm đánh lái | Bắt đầu khi vô lăng trong ±30° quanh giữa. Bốn vị trí theo thứ tự: trái 90°, giữa, phải 90°, giữa, mỗi vị trí sai số ±15° (tính cả biên) và giữ liên tục 1 giây. Xong cả bốn trong 30 giây thì đạt. Rời vị trí khi chưa đủ 1 giây thì giữ lại từ đầu và tính một lần lệch. Tạm dừng thì làm lại từ vị trí đầu. Hiện tổng thời gian, thời gian từng bước, số lần lệch |
| NFR01 | Thời gian và tính lặp lại | Đo bằng đồng hồ đơn điệu. Cùng chuỗi mẫu và mốc hiệu lệnh cho cùng kết quả kể cả khi giao diện vẽ lại |
| NFR02 | Khả năng chạy và đo trên Pi | Cài hai APK lên image mục tiêu, ghi nhận khởi động, kết nối lại, nhịp trạng thái và độ trễ bàn đạp → màn hình theo kế hoạch thử hệ thống |

Các thời gian và mức ga trong FR03–FR05 là tiêu chí chấp nhận cho chế độ mô phỏng. Bộ tham số xe thật phụ thuộc kết quả khảo sát. Cả bốn bài nhận dữ liệu thật từ hồ sơ `toyota_vios_obd` với cùng ngưỡng. Riêng % ga trên Vios là **thang tập**, không phải % hành trình bàn đạp ([VEHICLES.md](../VEHICLES.md)); giới hạn 2.500 vòng/phút giữ như mô phỏng. Sai số ±15° của bài đánh lái là mức khởi đầu: độ chính xác của góc và vị trí giữa thật của xe chưa được đo. Xe này không báo số N và phanh tay, nên khóa an toàn chỉ mở sau khi người hướng dẫn xác nhận từng mục ở màn chuẩn bị (FR10). [Hồ sơ xe thực](../../config/vgate_icar_pro_2s.yaml) · [Yêu cầu cấp hệ thống](../REQUIREMENTS_ANALYSIS.md)
