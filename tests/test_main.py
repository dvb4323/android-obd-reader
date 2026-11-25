"""main.py (điểm vào chương trình) chạy được đúng như khi gõ trên terminal / khi systemd gọi."""

from __future__ import annotations

import subprocess
import sys
from pathlib import Path

from obdpi import CONTRACT_VERSION, __version__

ROOT = Path(__file__).resolve().parents[1]
MAIN = ROOT / "main.py"


def _run(*args: str) -> subprocess.CompletedProcess[str]:
    return subprocess.run([sys.executable, str(MAIN), *args], cwd=ROOT, capture_output=True,
                          encoding="utf-8", errors="replace", timeout=60)


def test_main_without_command_prints_help():
    r = _run()
    assert r.returncode == 0, r.stderr
    assert "usage: python main.py" in r.stdout
    for cmd in ("run", "mock", "probe", "record", "replay", "analyze"):
        assert cmd in r.stdout


def test_main_version():
    r = _run("--version")
    assert r.returncode == 0, r.stderr
    assert f"obdpi {__version__} (contract v{CONTRACT_VERSION})" in r.stdout


def test_main_reports_config_error_cleanly():
    r = _run("run", "-c", "config/khong_ton_tai.yaml")
    assert r.returncode != 0
    assert "Lỗi config" in r.stderr
    assert "Traceback" not in r.stderr
