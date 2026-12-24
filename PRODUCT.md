# Product

<!-- impeccable:product-schema 1 -->

## Platform

android

## Users

Học viên ngồi ở ghế lái của xe số tự động đang đứng yên, tập dùng bàn đạp theo hiệu lệnh trên màn hình riêng. Người hướng dẫn chuẩn bị vị trí tập, kiểm tra điều kiện xe và quan sát lượt thực hiện.

## Product Purpose

Trainer giúp học viên luyện ba thao tác: giữ phanh liên tục, đạp phanh khi có hiệu lệnh và giữ bàn đạp ga trong vùng mục tiêu. Sau mỗi lượt, học viên biết mình đã làm được gì, số đo cách mục tiêu bao nhiêu, và có thể tập lại hoặc xem lại lượt đó trong lịch sử.

## Operating Context

- Hệ thống mục tiêu dùng màn hình ngang nối với Raspberry Pi 4 chạy Android. Trainer nhận trạng thái xe qua SDK Kotlin của OBD Gateway và hợp đồng WebSocket v1. Gateway phụ trách giao tiếp với adapter, giải mã tín hiệu và xác định điều kiện cho phép tập.
- Trước lượt tập, học viên chọn bài, xem mục tiêu và đưa bàn đạp về tư thế chuẩn bị. Với xe số tự động, gateway kiểm tra động cơ đang chạy, xe đứng yên, cần số ở N và phanh tay đã kéo. Mỗi bài còn cần dữ liệu hợp lệ từ các tín hiệu mà bài sử dụng.
- Trong lượt tập, mất kết nối, khóa an toàn hoặc ứng dụng chuyển ra nền đều dẫn đến tạm dừng. Khi điều kiện phục hồi, học viên chủ động chọn tiếp tục. Trainer kiểm tra lại tư thế ban đầu rồi phát lại hiệu lệnh.

## Capabilities and Constraints

Hai bài phanh dùng trạng thái đạp hoặc nhả. Bài giữ ga dùng phần trăm hành trình bàn đạp ga và vòng tua động cơ. Bài đánh lái dùng góc vô lăng. Thời gian phản xạ tính từ lúc hiệu lệnh xuất hiện đến lúc Trainer quan sát được tín hiệu đạp phanh. Độ trễ từ bàn đạp đến màn hình cần được đo trên thiết bị thực.

Mốc triển khai đầu tiên là hoàn thành một lượt giữ phanh với nguồn mô phỏng. Khả năng đọc tín hiệu của từng xe, bộ ngưỡng cho phép tập trên xe thật, giới hạn vòng tua và tiêu chí nghiệm thu Android Automotive OS còn chờ nhóm xác nhận.

## Product Principles

- Mỗi hiệu lệnh cho học viên biết cần làm gì với bàn đạp ngay lúc đó.
- Khi chưa thể bắt đầu hoặc tiếp tục, nêu điều kiện cụ thể còn thiếu. Ghi riêng kết quả bị gián đoạn để học viên và người hướng dẫn phân biệt sự cố dữ liệu với lỗi thao tác.
- Lưu nguồn dữ liệu, số đo có đơn vị và bộ ngưỡng cùng từng lượt. Với kết nối ELM, cần xác nhận môi trường thử trước khi ghi nhận kết quả là từ xe thật.

## Accessibility & Inclusion

Dùng tiếng Việt nhất quán. Hiệu lệnh và trạng thái bàn đạp cần đọc được từ ghế lái, nút kết thúc cần nằm trong tầm chạm. Cảnh báo và kết quả có nhãn chữ đi kèm màu. Kiểm tra khoảng cách đọc và thao tác trên màn hình lắp thực tế.

## Evidence on Hand

- [Hồ sơ Trainer](docs/trainer/README.md) ghi phạm vi đề xuất, phân công và các quyết định còn mở. [Luồng học viên](docs/trainer/04_GIAO_DIEN.md) dẫn tới prototype **Nhịp lái**, gồm cả lượt hoàn thành và lượt mất kết nối.
- [Hợp đồng gateway v1](docs/CONTRACT.md) quy định ý nghĩa dữ liệu. [Hồ sơ mô phỏng](config/mock.yaml) và [kế hoạch kiểm thử](docs/trainer/05_KIEM_THU.md) cho phép đối chiếu hành vi dự kiến trước khi thử trên xe.
