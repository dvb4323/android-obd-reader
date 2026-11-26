"""Phát lại file log candump đúng nhịp thời gian (hoặc nhanh/chậm hơn).

Dùng để: teammate dev UI với dữ liệu xe THẬT mà không cần ra xe; viết test hồi quy cho DBC.
Timestamp được dời về thời điểm hiện tại để logic `valid`/stale hoạt động như chạy thật.
Đọc được `candump -l` (định dạng obdpi ghi ra) và `candump -ta/-td/-tz` (xem CanFrame.from_candump).
"""

from __future__ import annotations

import dataclasses
import logging
import time
from pathlib import Path

from ..config import ConfigError
from ..models import CanFrame, LinkState, LinkStatus, Sink
from .base import Transport

log = logging.getLogger(__name__)

MIN_PASS_S = 0.5  # mỗi lượt lặp tối thiểu 0,5 s: file 1 frame / cùng timestamp không làm ngập event loop


class ReplayTransport(Transport):
    kind = "replay"

    def __init__(self, path: Path, speed: float = 1.0, loop: bool = True):
        super().__init__()
        if not path.is_file():
            raise ConfigError(f"Không tìm thấy file replay: {path}")
        if speed < 0:
            raise ConfigError("replay speed phải >= 0 (0 = nhanh nhất có thể)")
        self.path = path
        self.speed = speed
        self.loop = loop
        self.stats = {"frames": 0, "loops": 0, "skipped_lines": 0, "file": str(path)}

    def _run(self, sink: Sink) -> None:
        sink(LinkStatus(LinkState.UP, f"replay {self.path.name} x{self.speed}"))
        while not self.stopping:
            t0_log: float | None = None
            t0_wall = time.monotonic()
            frames = 0
            with self.path.open("r", encoding="ascii", errors="replace") as fh:
                for line in fh:
                    if self.stopping:
                        return
                    frame = CanFrame.from_candump(line)
                    if frame is None:
                        if line.strip() and not line.lstrip().startswith("#"):
                            self.stats["skipped_lines"] += 1
                        continue
                    if t0_log is None:
                        t0_log = frame.ts
                    if self.speed > 0:
                        delay = t0_wall + (frame.ts - t0_log) / self.speed - time.monotonic()
                        if delay > 0.002 and self._stop.wait(delay):
                            return
                    frames += 1
                    self.stats["frames"] += 1
                    sink(dataclasses.replace(frame, ts=time.time()))
            if frames == 0:
                msg = (f"{self.path.name}: không có frame hợp lệ ({self.stats['skipped_lines']} dòng không đọc được). "
                       "Cần định dạng `candump -l` hoặc `candump -ta`.")
                log.error(msg)
                sink(LinkStatus(LinkState.DOWN, msg))
                return
            self.stats["loops"] += 1
            if not self.loop:
                break
            rest = MIN_PASS_S - (time.monotonic() - t0_wall)
            if rest > 0 and self._stop.wait(rest):
                return
        sink(LinkStatus(LinkState.DOWN, "replay kết thúc"))
