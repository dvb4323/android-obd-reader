# Hồ sơ thiết kế ứng dụng luyện tập ga/phanh

**Phiên bản thiết kế 0.1 · 28/11/2026 · Bản đề xuất để nhóm rà soát.** Đối tượng sử dụng là học viên tập thao tác trên xe số tự động đang đứng yên. Người hướng dẫn theo dõi buổi tập. Nhóm phát triển dùng chế độ mô phỏng và phát lại để kiểm tra trước khi thực nghiệm.

Mã nguồn tham chiếu ở commit `320855c`. Gateway, SDK Kotlin, mô phỏng và công cụ Python đã có. Module Trainer và các màn hình dưới đây là phần thiết kế mới. Hồ sơ mô tả đường đi từ yêu cầu đến nghiệm thu theo [quy trình phát triển của nhóm](../QUY_TRINH_PHAT_TRIEN_APP_LUYEN_TAP.md).

| Bước | Tài liệu và đầu ra | Việc hai người cần rà soát |
|---|---|---|
| 1. Phân tích yêu cầu | [Đặc tả yêu cầu và ca sử dụng](01_YEU_CAU.md) | Thống nhất các bài, phạm vi phiên đầu và tiêu chí cho từng yêu cầu |
| 2. Thiết kế kiến trúc | [Kiến trúc và giao tiếp](02_KIEN_TRUC.md) | A và B đối chiếu dữ liệu SDK với khả năng của nguồn thực tế |
| 3. Thiết kế chi tiết | [Phiên tập, bộ chấm và dữ liệu](03_THIET_KE_CHI_TIET.md) | Duyệt quy tắc tại biên thời gian, tạm dừng và khôi phục |
| 4. Thiết kế tương tác | [Màn hình và luồng học viên](04_GIAO_DIEN.md) | Đi qua một lượt đạt và một lượt mất tín hiệu trên bản thiết kế |
| 5. Chuẩn bị xác minh | [Ca kiểm thử và ma trận truy vết](05_KIEM_THU.md) | Ghép từng yêu cầu với thiết kế, phép thử và bằng chứng phải lưu |

## Phân công và quyết định còn mở

A phụ trách Trainer, bộ chấm, giao diện và lịch sử. B phụ trách gateway, hồ sơ xe và phép đo đường truyền. Hai người cùng nghiệm thu một lượt hoàn chỉnh. Mốc lập trình đầu tiên dùng bài giữ phanh với mock. Các quyết định sau ảnh hưởng đến việc chuyển sang xe thực.

| Quyết định | Người xử lý | Bằng chứng để chốt |
|---|---|---|
| Nền tảng và yêu cầu AAOS | A + B cùng GVHD | Ghi tên và phiên bản image đã khởi động trên Pi, thống nhất tiêu chí nghiệm thu Android Automotive OS |
| Xe hỗ trợ tín hiệu nào | B | Ghi đúng cấu hình, log có nhãn và kết quả đối chiếu ga, phanh chân, vị trí cần số, phanh tay, tốc độ và vòng tua |
| Ngưỡng bài và giới hạn vòng tua trên xe | A + B cùng người hướng dẫn | Chọn bài được phép thử, bộ tham số theo xe, sai số và độ trễ đo được. Các ngưỡng mô phỏng chỉ dùng để phát triển |
| Cách phân biệt ELM mô phỏng với adapter thật | B cung cấp thông tin nguồn, A hiển thị | Ghi điều kiện kết nối cùng phiên thử. Trường `link.type=elm` dùng được cho cả hai |

Khi thay đổi quy tắc, cập nhật dòng yêu cầu, mục thiết kế và ca kiểm thử tương ứng trong cùng lần review. Khi đổi nghĩa trường giao tiếp, đối chiếu cả [hợp đồng v1](../CONTRACT.md) và [đặc tả máy đọc](../contract_v1.json). Mỗi biên bản chạy ghi phiên bản APK, cấu hình và kết quả thực tế.
