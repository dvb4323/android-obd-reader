#!/usr/bin/env python3
"""ĐIỂM VÀO CHƯƠNG TRÌNH (main) của obdpi — tương đương main.c bên MCU.

Cách chạy (đứng ở thư mục gốc repo, đã kích hoạt .venv):
    python main.py                                          # in danh sách lệnh
    python main.py mock                                     # xe giả lập + WebSocket (không cần xe)
    python main.py run -c config/vgate_icar_pro_2s.yaml     # chạy với xe thật (service trên Pi)
    python main.py probe --serial COM5                      # Phase 0: kiểm tra adapter + xe

Python là ngôn ngữ thông dịch: KHÔNG có bước biên dịch/nạp. Trên Pi, systemd gọi đúng file này
mỗi khi Pi khởi động (xem systemd/obdpi.service).

Luồng chạy của lệnh `run` — đọc code theo thứ tự này:
    main.py                     main(): kiểm tra môi trường -> gọi CLI
     └─ src/obdpi/cli.py        main(): đọc tham số dòng lệnh -> cmd_run() -> load_config(file yaml)
         └─ src/obdpi/app.py    App(cfg): tạo và nối các khối; App.run(): vòng lặp chính (asyncio)
             ├─ transports/     luồng đọc dữ liệu: Vgate/ELM327 (Bluetooth) | SocketCAN | replay | simulator
             ├─ logger.py       ghi log CAN (candump) + CSV tín hiệu
             ├─ decoder.py      CAN frame -> tín hiệu chuẩn (theo dbc/*.dbc)
             ├─ state.py        trạng thái xe; interlock.py: khóa an toàn (số N/P, đứng yên, nổ máy)
             └─ publisher.py    WebSocket ws://<pi>:8765 -> UI của teammate (docs/CONTRACT.md)

UI/thử thách của teammate là một chương trình RIÊNG, có main riêng, chỉ nói chuyện với
chương trình này qua WebSocket.
"""

import importlib.util
import sys
from pathlib import Path

MIN_PYTHON = (3, 11)
ROOT = Path(__file__).resolve().parent
SRC = ROOT / "src"
# Thư viện bên ngoài khai báo trong pyproject.toml (tên module khi import).
THIRD_PARTY = {"serial", "cantools", "can", "websockets", "yaml"}
INSTALL_HINT = (
    "Kích hoạt venv rồi cài:\n"
    "  Windows: .venv\\Scripts\\activate   |   Pi/Linux: source .venv/bin/activate\n"
    "  pip install -e .\n"
    "(Trên Pi: bash scripts/setup_pi.sh đã làm sẵn việc này.)"
)


def missing_modules() -> list[str]:
    """Kiểm tra TRƯỚC khi chạy: `serial`/`can` chỉ được import bên trong thread transport, nếu thiếu thì lỗi
    sẽ xảy ra ngầm trong thread thay vì ra thông báo dễ hiểu ở đây."""
    return sorted(m for m in THIRD_PARTY if importlib.util.find_spec(m) is None)


def main(argv=None):
    if sys.version_info < MIN_PYTHON:
        sys.exit(f"obdpi cần Python >= {MIN_PYTHON[0]}.{MIN_PYTHON[1]}, máy đang chạy {sys.version.split()[0]}.")

    # Chạy thẳng từ thư mục repo: luôn dùng code trong src/ của repo này.
    if str(SRC) not in sys.path:
        sys.path.insert(0, str(SRC))

    missing = missing_modules()
    if missing:
        sys.exit(f"Thiếu thư viện {', '.join(repr(m) for m in missing)}. {INSTALL_HINT}")

    try:
        from obdpi.cli import main as cli_main

        cli_main(argv, prog="python main.py")
    except ModuleNotFoundError as exc:
        if (exc.name or "").split(".")[0] not in THIRD_PARTY:
            raise
        sys.exit(f"Thiếu thư viện '{exc.name}'. {INSTALL_HINT}")


if __name__ == "__main__":
    main()
