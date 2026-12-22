# Thiết kế giao diện trên màn hình Raspberry Pi

## Prototype Figma · Nhịp lái

[Mở bản thiết kế](https://www.figma.com/design/hKb3CH1IF8My2xpwtTrSGW?node-id=3-3) · [Chạy luồng học viên](https://www.figma.com/proto/hKb3CH1IF8My2xpwtTrSGW/Nhip-lai?node-id=3-3&starting-point-node-id=3%3A3) · [Duyệt tình huống khóa và lỗi](https://www.figma.com/proto/hKb3CH1IF8My2xpwtTrSGW/Nhip-lai?node-id=5-445&starting-point-node-id=5%3A445)

Chọn một bài rồi bấm **Bắt đầu**. Hiệu lệnh và số đo chuyển theo kịch bản mẫu. Trong khi tập, **Mô phỏng tình huống** mở các nhánh đạt, chưa đạt và mất kết nối. Hai bài giữ có thêm tình huống nhả phanh sớm hoặc đưa ga ra ngoài vùng. Khi duyệt thiết kế, có thể mở trực tiếp các điểm bắt đầu “Mô phỏng” trong Figma để thử các nhánh theo tốc độ riêng.

Khung thiết kế ngang 1280 × 800 là kích thước tham chiếu. Đối chiếu mật độ và kích thước chạm trên Pi khi chuyển sang Android. Prototype dùng chữ Roboto, nền tối và nhãn chữ đi kèm màu trạng thái. Các nguyên tắc tham khảo từ [hướng dẫn thị giác Android for Cars](https://developers.google.com/cars/design/design-foundations/visual-principles) và [thang chữ Android Automotive OS](https://developers.google.com/cars/design/automotive-os/design-system/typography). Lịch sử dùng bản ghi mẫu. Thời gian chuyển khung trong Figma phục vụ trình diễn; thuật toán và đồng hồ khi lập trình theo [thiết kế chi tiết](03_THIET_KE_CHI_TIET.md).

Bố trí ưu tiên màn hình ngang. Hiệu lệnh, trạng thái bàn đạp và nút kết thúc phải đọc hoặc chạm được ngay khi ngồi tại vị trí tập. Kích thước thật và khoảng cách nhìn sẽ được kiểm tra trên màn hình của nhóm. Dùng tiếng Việt và ký hiệu đơn vị nhất quán. Kết quả và cảnh báo có chữ đi kèm màu sắc.

| Màn | Nội dung và thứ tự đọc | Hành động và trạng thái |
|---|---|---|
| UI1 · Chọn bài | Nguồn đang kết nối, danh sách Giữ phanh / Phản xạ phanh / Giữ ga, tên người đang tập, lối vào Lịch sử và Cài đặt | Chạm bài để xem hướng dẫn. Với tín hiệu chưa nhận được, hiện “Đang chờ tín hiệu”. Bài đã xác định thiếu tín hiệu trên hồ sơ xe thì hiện lý do chưa khả dụng |
| UI2 · Chuẩn bị | Tên bài, mục tiêu, nguồn, điều kiện còn thiếu, trạng thái bàn đạp | Nút Bắt đầu chỉ hoạt động khi đủ điều kiện. Ví dụ đang đạp trước bài phản xạ thì hiện “Nhả phanh để chuẩn bị”. Quay lại không tạo kết quả |
| UI3 · Đang tập | Cả ba bài diễn ra trên một con đường nhìn ngang: phanh bên trái, ga bên phải, xe ở giữa. Hiệu lệnh lớn phía trên, một dòng giải thích bên dưới, nút Kết thúc ở góc | Bàn đạp ghi “Đang đạp” / “Đã nhả” hoặc % ga. **Giữ phanh:** xe dừng trước vạch, người đi bộ sang đường theo thời gian giữ, mỗi giây tô đầy một vạch. Nhả sớm thì người đi bộ quay lại và hiện “Bạn nhả sớm”. Còn 5 giây cuối thì hiện thời gian còn lại. **Phản xạ phanh:** cả màn hình chuyển đỏ khi có hiệu lệnh, trước đó không có dấu hiệu hay âm thanh nào. Năm cột mốc ghi kết quả từng lần, kịp có dấu tích và số giây, chậm có dấu X. **Giữ ga:** xe nằm trọn trong khung trên mặt đường đúng khi ga ở mức 15–25%. Mười ô thời gian cho biết lúc nào giữ đúng (cột cao) và lúc nào lệch (vạch thấp, khác màu). Khi hoàn thành, cảnh cuối giữ lại 0,9 giây trước màn kết quả. Giao diện Sáng là ban ngày, Tối là ban đêm. Nếu máy tắt hiệu ứng chuyển động, cảnh vật đứng yên còn bàn đạp, vị trí xe và người đi bộ vẫn cập nhật |
| UI4 · Tạm dừng | Cảnh đứng yên và mờ đi. Lý do cụ thể kèm một hình cho biết cần làm gì, ví dụ “Kéo phanh tay” | Giữ nguyên thời gian hoạt động đã ghi. Mất tín hiệu thì bàn đạp ghi “Chưa có dữ liệu”. Tiếp tục chỉ mở khi đủ điều kiện. Học viên cũng có thể kết thúc lượt |
| UI5 · Kết quả | Trạng thái, số đo, mục tiêu, lý do và nguồn | Ví dụ “Đạt · Giữ lâu nhất 3,00 giây · Mục tiêu ≥ 3 giây · Mô phỏng”. Bài phản xạ hiện số lần kịp, trung bình, nhanh nhất, độ dao động và từng lần đo. Bài giữ ga hiện tỷ lệ trong vùng, sai lệch và độ dao động. Bài giữ phanh hiện số lần nhả sớm. Nếu mất dữ liệu mà học viên kết thúc, ghi rõ lý do. Có Tập lại và Chọn bài |
| UI6 · Lịch sử | Tên người đang chọn, danh sách lượt gần nhất của người đó, tên bài, thời điểm, kết quả, nguồn, chi tiết bộ ngưỡng. Khi lọc theo bài, biểu đồ tiến bộ nằm bên trái danh sách (màn hình dọc thì nằm trên) | Chạm một lượt để xem chi tiết. Nếu lỗi ghi ở màn kết quả thì báo “Chưa lưu được” và cung cấp Thử lưu lại |
| UI7 · Người tập | Khách ở đầu danh sách, sau đó là từng người theo thứ tự tên, kèm số lượt và ngày tập gần nhất. Dấu tích ở người đang chọn | Chạm một người để chọn và quay về màn chọn bài. Màn này chỉ để đổi người, có dòng nhắc rằng việc thêm, sửa, xóa nằm trong Cài đặt. Màn Chuẩn bị ghi lại tên để kiểm tra trước khi bắt đầu |
| UI8 · Cài đặt | Giao diện Sáng / Tối, ngôn ngữ Tiếng Việt / English, âm thanh Bật / Tắt, danh sách người tập | Chọn là áp dụng ngay và được ghi nhớ, mặc định là Tối, Tiếng Việt và Bật âm thanh. Âm thanh chỉ có ở bài Giữ phanh: một tiếng khi giữ đủ và một tiếng khi nhả sớm. Thêm người mới thì chọn luôn người đó. Chạm một người để sửa tên hoặc xóa. Tên trống hoặc trùng thì báo ngay trong hộp thoại |

## Kịch bản duyệt giao diện tại bàn

1. Chọn **Giữ phanh** với mock ở số N, đã kéo phanh tay và đủ dữ liệu. Sau khi bấm Bắt đầu, người học thấy “Đạp và giữ phanh”.
2. Giữ khoảng 2 giây rồi nhả. Người đi bộ quay lại lề đường, lượt vẫn đang diễn ra. Giữ lại đủ 3 giây, xem kết quả, quay về lịch sử và mở đúng lượt vừa hoàn thành.
3. Tập lại, ngắt gateway giữa chừng. Kết quả mong đợi là màn tạm dừng có lý do. Khi kết nối phục hồi, chờ người học chọn Tiếp tục. Bài giữ bắt đầu một đoạn giữ mới.
4. Chọn **Phản xạ phanh** khi đang đạp sẵn. Kiểm tra nút Bắt đầu bị khóa và hướng dẫn nhả phanh nhìn thấy rõ. Người hướng dẫn đối chiếu mốc hiệu lệnh trên màn hình với video khi đo trên Pi.

Khi thử trên Pi, ghi kích thước và độ phân giải màn hình, hướng đặt, thao tác bị che hoặc khó đọc, ảnh bốn trạng thái chuẩn bị / đang tập / tạm dừng / kết quả. Các nội dung này là đầu vào review UI trước buổi nghiệm thu.
