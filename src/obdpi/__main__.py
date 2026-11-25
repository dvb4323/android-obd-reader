"""Cho phép chạy `python -m obdpi <lệnh>`. Điểm vào chính của dự án là main.py ở thư mục gốc."""

from .cli import main

main(prog="python -m obdpi")
