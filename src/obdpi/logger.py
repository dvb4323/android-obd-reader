"""Ghi log ra đĩa.

* CandumpLogger : CAN thô dạng `(ts) can0 ID#DATA` — mở được bằng SavvyCAN (Windows), can-utils,
                  cantools, python-can; dùng lại cho `obdpi replay` và `obdpi analyze`.
* markers CSV   : mốc thời gian có nhãn ("steer_left", "brake"...) để đối chiếu khi reverse-engineer.
* SignalCsvLogger: tín hiệu đã decode (tuỳ chọn) để vẽ biểu đồ bằng Excel.
"""

from __future__ import annotations

import csv
import datetime as dt
import logging
import re
import time
from pathlib import Path
from typing import Any, TextIO

from .contract import CORE_NAMES
from .models import CanFrame

log = logging.getLogger(__name__)


def _safe_label(label: str) -> str:
    return re.sub(r"[^A-Za-z0-9_-]+", "_", label).strip("_")[:40]


class CandumpLogger:
    def __init__(self, directory: Path, label: str = "", rotate_mb: float = 50.0, channel: str = "can0"):
        self.dir = directory
        self.dir.mkdir(parents=True, exist_ok=True)
        self.label = _safe_label(label)
        self.rotate_bytes = int(rotate_mb * 1024 * 1024)
        self.channel = channel
        self.session = dt.datetime.now().strftime("%Y%m%d_%H%M%S") + (f"_{self.label}" if self.label else "")
        self._fh: TextIO | None = None
        self._bytes = 0
        self._part = 0
        self._last_flush = time.monotonic()
        self.frames = 0
        self.markers_path = self.dir / f"{self.session}_markers.csv"
        self.current_path: Path | None = None

    def _open(self) -> None:
        suffix = f"_part{self._part}" if self._part else ""
        self.current_path = self.dir / f"{self.session}{suffix}.log"
        self._fh = self.current_path.open("a", encoding="ascii", newline="\n")
        self._bytes = 0
        log.info("Ghi CAN log: %s", self.current_path)

    def write(self, frame: CanFrame) -> None:
        if self._fh is None:
            self._open()
        assert self._fh is not None
        line = frame.to_candump(self.channel) + "\n"
        self._fh.write(line)
        self._bytes += len(line)
        self.frames += 1
        if self._bytes >= self.rotate_bytes:
            self._fh.close()
            self._fh = None
            self._part += 1
        elif time.monotonic() - self._last_flush > 1.0:
            self._fh.flush()
            self._last_flush = time.monotonic()

    def mark(self, label: str, ts: float | None = None) -> Path:
        new = not self.markers_path.exists()
        with self.markers_path.open("a", encoding="utf-8", newline="") as fh:
            w = csv.writer(fh)
            if new:
                w.writerow(["ts", "label"])
            w.writerow([f"{ts or time.time():.6f}", label])
        return self.markers_path

    def close(self) -> None:
        if self._fh is not None:
            self._fh.close()
            self._fh = None


class SignalCsvLogger:
    FIELDS = ["ts", "seq", *CORE_NAMES, "engine_running", "interlock_ok", "interlock_reasons", "link"]

    def __init__(self, directory: Path, session: str, hz: float = 10.0):
        directory.mkdir(parents=True, exist_ok=True)
        self.path = directory / f"{session}_signals.csv"
        self._fh = self.path.open("a", encoding="utf-8", newline="")
        self._w = csv.writer(self._fh)
        self._w.writerow(self.FIELDS)
        self._min_dt = 1.0 / hz
        self._last = 0.0

    def write(self, snap: dict[str, Any]) -> None:
        now = time.monotonic()
        if now - self._last < self._min_dt:
            return
        self._last = now
        row = [snap["ts"], snap["seq"], *[snap.get(n) for n in CORE_NAMES], snap.get("engine_running"),
               snap["interlock"]["ok"], "|".join(snap["interlock"]["reasons"]), snap["link"]["state"]]
        self._w.writerow(row)

    def close(self) -> None:
        self._fh.close()
