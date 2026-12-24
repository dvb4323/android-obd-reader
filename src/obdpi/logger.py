"""Ghi log ra đĩa.

* CandumpLogger : CAN thô dạng `(ts) can0 ID#DATA` — mở được bằng SavvyCAN (Windows), can-utils,
                  cantools, python-can; dùng lại cho lệnh `replay` và `analyze`.
* markers CSV   : mốc thời gian có nhãn ("steer_left", "brake"...) để đối chiếu khi reverse-engineer.
* SignalCsvLogger: tín hiệu đã decode (tuỳ chọn) để vẽ biểu đồ bằng Excel.
"""

from __future__ import annotations

import csv
import datetime as dt
import errno
import logging
import re
import shutil
import time
from pathlib import Path
from typing import Any, Iterable, TextIO

from .contract import CORE_NAMES
from .models import CanFrame

log = logging.getLogger(__name__)

MB = 1024 * 1024
# Chỉ xoá file DO OBDPI tạo ra: 20261126_101500[_label][_partN].log, ..._markers.csv, ..._signals.csv, probe_*.json
_OWNED = re.compile(r"^(probe_)?\d{8}_\d{6}.*\.(log|csv|json)$")


def _safe_label(label: str) -> str:
    return re.sub(r"[^A-Za-z0-9_-]+", "_", label).strip("_")[:40]


def enforce_retention(directory: Path, keep_mb: float = 0.0, min_free_mb: float = 0.0,
                      protect: Iterable[Path] = ()) -> list[Path]:
    """Xoá log CŨ nhất cho tới khi tổng dung lượng <= keep_mb và ổ đĩa còn >= min_free_mb.

    Pi ghi log liên tục lên thẻ SD: không có bước này, đầy thẻ -> lỗi ghi -> (trước đây) làm chết luồng dữ liệu.
    Raise OSError(ENOSPC) nếu đã xoá hết log cũ mà ổ vẫn thiếu chỗ -> caller tạm ngừng ghi log.
    """
    if not keep_mb and not min_free_mb:
        return []
    keep = {p.resolve() for p in protect}
    files = []
    for f in directory.iterdir():
        if f.is_file() and _OWNED.match(f.name):
            st = f.stat()
            files.append((st.st_mtime, f, st.st_size))
    total = sum(size for _, _, size in files)
    deleted: list[Path] = []

    def low_space() -> bool:
        return bool(min_free_mb) and shutil.disk_usage(directory).free < min_free_mb * MB

    for _, f, size in sorted(files):
        if not ((keep_mb and total > keep_mb * MB) or low_space()):
            break
        if f.resolve() in keep:
            continue
        try:
            f.unlink()
        except OSError:
            continue
        total -= size
        deleted.append(f)
    if deleted:
        log.info("Dọn log cũ: xoá %d file (còn %.0f MB trong %s)", len(deleted), total / MB, directory)
    if low_space():
        free = shutil.disk_usage(directory).free / MB
        raise OSError(errno.ENOSPC, f"Ổ đĩa chỉ còn {free:.0f} MB (< logging.min_free_mb={min_free_mb:g})")
    return deleted


class CandumpLogger:
    def __init__(self, directory: Path, label: str = "", rotate_mb: float = 50.0, channel: str = "can0",
                 keep_mb: float = 0.0, min_free_mb: float = 0.0):
        self.dir = directory
        self.dir.mkdir(parents=True, exist_ok=True)
        self.label = _safe_label(label)
        self.rotate_bytes = int(rotate_mb * 1024 * 1024)
        self.channel = channel
        self.keep_mb = keep_mb
        self.min_free_mb = min_free_mb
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
        enforce_retention(self.dir, self.keep_mb, self.min_free_mb,
                          protect=[self.current_path, self.markers_path, self.dir / f"{self.session}_signals.csv"])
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
    """Mỗi dòng = 1 ảnh chụp trạng thái. Cột cố định, rồi tới tín hiệu bổ sung (`extra`: coolant_c, battery_v...), rồi `stale`.

    `stale` = các tín hiệu trong dòng đó đang mang giá trị CŨ (ECU đã ngừng gửi), cách nhau bằng "|".
    Khi vẽ biểu đồ/tính toán phải bỏ các ô này. Ô trống = chưa từng có dữ liệu.
    """

    FIELDS = ["ts", "seq", *CORE_NAMES, "engine_running", "interlock_ok", "interlock_reasons", "link"]
    FLUSH_S = 1.0

    def __init__(self, directory: Path, session: str, hz: float = 10.0, extra: Iterable[str] = ()):
        directory.mkdir(parents=True, exist_ok=True)
        self.path = directory / f"{session}_signals.csv"
        self._fh = self.path.open("a", encoding="utf-8", newline="")
        self._w = csv.writer(self._fh)
        self.extra = [n for n in dict.fromkeys(extra) if n not in CORE_NAMES]
        self._w.writerow([*self.FIELDS, *self.extra, "stale"])
        self._fh.flush()
        self._last_flush = time.monotonic()
        self._min_dt = 1.0 / hz
        self._last = 0.0

    def write(self, snap: dict[str, Any]) -> None:
        now = time.monotonic()
        if now - self._last < self._min_dt:
            return
        self._last = now
        extra, valid = snap["extra"], {**snap["valid"], **snap["extra_valid"]}
        values = {**{n: snap.get(n) for n in CORE_NAMES}, **{n: extra.get(n) for n in self.extra}}
        stale = [n for n, v in values.items() if v is not None and not valid.get(n)]
        row = [f"{snap['ts']:.3f}", snap["seq"], *[values[n] for n in CORE_NAMES], snap.get("engine_running"),
               snap["interlock"]["ok"], "|".join(snap["interlock"]["reasons"]), snap["link"]["state"],
               *[values[n] for n in self.extra], "|".join(stale)]
        self._w.writerow(row)
        if now - self._last_flush >= self.FLUSH_S:  # app bị tắt đột ngột chỉ mất tối đa ~1 s cuối
            self._fh.flush()
            self._last_flush = now

    def close(self) -> None:
        self._fh.close()
