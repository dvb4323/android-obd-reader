# Kế hoạch xác minh, nghiệm thu và truy vết

**Trạng thái ban đầu của toàn bộ ca bên dưới là chưa chạy.** Bộ test gateway/SDK đã có giúp xác nhận phần phụ thuộc. Các ca dưới đây nhắm tới Trainer sẽ được triển khai. A phụ trách logic/UI, B phụ trách cấu hình và đo trên Pi. Hai người cùng ký nhận số đo dùng trong báo cáo.

## Bộ ca kiểm thử

Điểm xuất phát cho các ca logic là đồng hồ giả, các mẫu tăng seq đều, dữ liệu hợp lệ và interlock cho phép. Các mốc dưới đây tính từ lúc hiệu lệnh hiển thị, trừ khi ghi khác. Với ca mock tích hợp, dùng gateway ở kịch bản idle và thao tác qua sim_set. Lưu chuỗi đầu vào nếu cần chạy lại.

| ID / tầng | Đầu vào và thao tác | Kết quả mong đợi |
|---|---|---|
| TC01 · UI + SDK | Mở app khi gateway tắt, bật mock, lần lượt dùng replay và ELM thử nghiệm. Thử bản tin v không được hỗ trợ | Hiện đúng bài và nguồn, chuyển từ chờ sang sẵn sàng khi đủ dữ liệu. Bản tin không tương thích và nguồn chưa rõ đều chặn bắt đầu |
| TC02 · Tích hợp | Trước khi bắt đầu và giữa bài, lần lượt chuyển số D, bỏ tín hiệu cần số, nhả phanh tay, đặt valid của tín hiệu bài thành false hoặc giá trị null. Dùng fixture SDK cho trường hợp mock không tạo được | Hiện lý do tương ứng, khóa bắt đầu hoặc tạm dừng. Mất riêng accel_pct làm bài ga tạm dừng dù gateway vẫn phát state |
| TC03 · JVM | Sau hiệu lệnh, giữ phanh 2.000 ms rồi nhả, sau đó đạp lại. Đưa mẫu ở 2.999 và 3.000 ms kể từ lần đạp thứ hai | Đoạn đầu bị xóa. Chưa đạt tại 2.999, đạt tại 3.000. Đếm một lần nhả sớm, tạm dừng không tính là nhả. Nếu chưa đủ giữ đến hết hạn toàn bài, trả chưa đạt |
| TC04 · JVM + UI | Phanh đã đạp ở màn chuẩn bị. Nhả rồi đạp sau hiệu lệnh ở 99 / 100 / 1.499 / 1.500 / 1.501 ms. Một lần không đạp, một lần đạp trước hiệu lệnh, một lần giữ phanh sang hiệu lệnh sau. Chạy lượt lỡ 1 lần, lượt lỡ 2 lần và lượt đạp sớm 3 lần | Đạp sẵn không bắt đầu phép đo. Năm mốc lần lượt là đạp sớm / kịp / kịp / kịp / lỡ. Không đạp là lỡ. Đạp muộn không bị tính là đạp sớm cho lần sau. Lượt lỡ 1 lần đạt, hai lượt còn lại chưa đạt. Số đo dùng mốc hiển thị |
| TC05 · JVM | Từ ga đã nhả, giữ ở 15% rồi 25% đủ 10.000 ms. Ra ngoài vùng 2.000 ms và 2.001 ms trong đoạn chấm. Không vào vùng trong 5.000 ms. Tạm dừng giữa đoạn chấm. Thử RPM 2.501 ngay ở mẫu cuối | Hai biên được tính. Ra ngoài 2.000 ms vẫn đạt, 2.001 ms thì chưa đạt, đều tính một lần ra khỏi vùng. Không vào vùng thì chưa đạt và không có số đo. Tiếp tục thì chấm lại đủ 10 giây. Vượt RPM thì chưa đạt dù vừa đủ thời gian |
| TC06 · Tích hợp | Dừng luồng dữ liệu >500 ms trong khi vẫn mở app. Nối lại sau 5 giây. Lặp lại bằng cách đưa app ra nền khi đang giữ hoặc chờ phản xạ | Tạm dừng dù không có event mới. Các khoảng tạm dừng được loại khỏi đồng hồ hoạt động. Phục hồi cần thao tác tiếp tục, hiệu lệnh mới và dữ liệu mới |
| TC07 · JVM | Phát lại snapshot trùng seq, tạo khoảng trống seq, vẽ lại hiệu lệnh, cho một mẫu sau hạn đến trước nhịp cập nhật UI | Mẫu trùng không tạo cạnh mới. Khoảng trống làm phép đo đang chạy gián đoạn. Vẽ lại giữ nguyên t0. Mẫu muộn không đạt |
| TC08 · Tích hợp lưu trữ | Kết thúc rồi vẽ lại màn hình, tập lại, kết thúc sớm. Mô phỏng lỗi ghi rồi thử lưu lại. Đóng tiến trình giữa một lượt khác và mở lại lịch sử | Một hàng cho mỗi mã, lượt mới có mã khác. Kết quả có nguồn, ngưỡng và số đo hoặc lý do thiếu. Lượt còn mở được phục hồi thành gián đoạn |
| TC09 · Pi + xe | Ghi phiên bản image và APK, thử khởi động, ngắt/nối Vgate, chạy soak 60 phút, quay đồng thời bàn đạp và màn hình | Ghi số đo thực, đối chiếu mục tiêu trong bảng bên dưới. Có log tương ứng với video và bằng chứng xác nhận từng tín hiệu được dùng |
| TC10 · Nghiệm thu học viên | Trên Pi chọn từng bài, đọc hướng dẫn từ vị trí tập, thực hiện một lượt đạt và một lượt chưa đạt, mở lại từ lịch sử. Nguồn ELM ghi cả môi trường thử | Đọc được hiệu lệnh và đơn vị. Thao tác quan sát khớp kết quả, đúng nguồn. Chưa có tín hiệu đã kiểm chứng thì ghi “chưa thử trên xe” cho bài bị ảnh hưởng |
| TC11 · Tích hợp | Đổi từ mock sang replay giữa một lượt, rồi bắt đầu lượt mới sau khi gateway sẵn sàng | Lượt cũ mang nhãn gián đoạn và giữ nguồn ban đầu. Lượt mới ghi replay. Nếu có ngắt kết nối trước đó, kiểm tra lại nguồn trước khi tiếp tục |
| TC12 · JVM + UI | Thêm P01, tập một lượt, mở lịch sử của P01 và của Khách. Thử tên trống, “p01” và “khách”. Sửa tên. Xóa một người chưa có lượt và một người có lượt. Nâng cấp từ cơ sở dữ liệu cũ và cài mới | Lượt chỉ nằm trong lịch sử của P01. Ba tên không hợp lệ đều bị chặn kèm lý do. Đổi tên giữ nguyên các lượt. Xóa cần xác nhận kèm số lượt, sau đó quay về Khách nếu người bị xóa đang được chọn. Lượt cũ thuộc về Khách |
| TC14 · JVM | Phát lại hai bản ghi từ Vios thật (24-12-2026, lúc đỗ): qua Vgate giả, driver, interlock, WebSocket, SDK tới luật của Trainer (`RealCarRecordingTest`, `RealCarPathTest`) | Không ai xác nhận thì khóa an toàn không mở lần nào. Xác nhận đủ hai mục thì khóa mở và lần đạp đã ghi được chấm đạt; vào D/R thì xác nhận bị hủy ngay. Khi bài thử giả định khóa đã mở: hai bài phanh chấm đúng các lần đạp đã ghi, kể cả đạp nhanh 0,2–0,4 giây. Hồ sơ xe khác và bài ga bị từ chối |
| TC15 · JVM | Bài đánh lái (`SteeringTest`, `TestBenchTest`, `RealCarPathTest`): góc 74,9 / 75 / 105 / 105,1°, giữ 999 và 1.000 ms, quay phải trước, rời vị trí sớm, quá 30 giây, tạm dừng rồi tiếp tục, vô lăng lệch lúc bắt đầu. Phát lại lần quay hai phía ghi trên Vios thật qua Vgate giả tới luật của Trainer | Biên được tính. Quay sai phía hoặc lướt qua không được tính. Lần quay đã ghi được chấm đạt, trên xe chỉ có đúng hai request `211F` và `2106` được gửi tới module phanh |
| TC13 · JVM + UI | Danh sách có lượt đạt, chưa đạt, không vào vùng, vượt RPM, kết thúc sớm, theo luật cũ và của bài khác. Thử 0, 1, 2 và 42 lượt. Chạm và kéo trên biểu đồ | Đúng thứ tự cũ → mới. Lượt không so sánh được để trống hoặc bị loại. Dưới 2 số đo thì không có biểu đồ. 42 lượt thì hiện lượt 13–42. Số đo hiện ra khớp với lượt trong danh sách |

## Truy vết từ yêu cầu đến bằng chứng

| Yêu cầu | Thiết kế thực hiện | Ca kiểm thử |
|---|---|---|
| FR01 | KT1, KT3, UI1 | TC01, TC10 |
| FR02 | KT3, CT1, UI2, UI4 | TC02, TC06 |
| FR03 | CT2, CT3, UI3 | TC03, TC10 |
| FR04 | CT2, CT3, UI2, UI3 | TC04, TC07 |
| FR05 | KT3, CT3, UI3 | TC02, TC05 |
| FR06 | CT1, CT2, UI4 | TC06, TC08, TC11 |
| FR07 | CT4, UI5, UI6 | TC08, TC10, TC11 |
| FR08 | CT4, UI1, UI2, UI6, UI7 | TC12 |
| FR09 | CT3, UI6 | TC13 |
| FR11 | CT2, CT3, UI2, UI3 | TC15 |
| NFR01 | CT2, CT3 | TC03, TC04, TC07 |
| NFR02 | KT1, KT3, UI3 | TC09, TC10 |

## Thử hệ thống và đóng gói

| Chỉ số đề xuất từ hồ sơ hệ thống | Cách thu bằng chứng | Mục tiêu đối chiếu |
|---|---|---|
| Nhịp trạng thái và khoảng ngắt | Soak từ client, lưu JSON và ghi điều kiện kết nối | 30 ±1 Hz trong 60 phút, khoảng ngắt lớn nhất <100 ms |
| Trễ bàn đạp → UI | Video cùng khung hình, ghi tốc độ quay. Đếm số khung từ thao tác quan sát được tới phản hồi màn hình, chia cho fps. Lặp nhiều lượt và ghi khoảng dao động | <150 ms theo đề xuất dự án |
| Phục hồi Vgate | Ghi thời điểm kết nối lại adapter đến khi có mẫu hợp lệ từ xe | <20 s |
| Khởi động thiết bị | Đo từ cấp nguồn đến khi Trainer và gateway sẵn sàng, ghi hồ sơ sử dụng | <90 s |

Để tái hiện TC09, lưu image, phiên bản APK Trainer và Gateway, phiên bản DBC, cấu hình, mã lượt, nguồn, kết quả probe, file soak và video hoặc log đánh dấu. Ưu tiên log CAN có nhãn với tín hiệu qua CAN và CSV hoặc đo trực tiếp với PID. Khi dùng replay, ghi rõ các tín hiệu nào thực sự được khôi phục. [Mục tiêu nghiệm thu hệ thống](../REQUIREMENTS_ANALYSIS.md) · [Cài đặt trên Pi](../ANDROID_SETUP.md)

Mẫu một dòng biên bản: **Ngày | Người thử | TC | Phiên bản & nguồn | Đầu vào | Mong đợi | Quan sát/số đo | Đạt / Chưa đạt / Chưa thử | Bằng chứng | Lỗi cần xử lý**. Nếu ca chưa đạt, lưu dữ liệu tái hiện, sửa phần thiết kế hoặc triển khai có liên quan rồi chạy lại ca đó. Bộ bàn giao gồm hai APK, cấu hình đã thử, hướng dẫn mở app và bảng kết quả tách theo mock, replay và xe thật.
