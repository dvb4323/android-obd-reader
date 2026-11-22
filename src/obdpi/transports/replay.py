"""Phát lại file log candump đúng nhịp thời gian (hoặc nhanh/chậm hơn).

Dùng để: teammate dev UI với dữ liệu xe THẬT mà không cần ra xe; viết test hồi quy cho DBC.
Timestamp được dời về thời điểm hiện tại để logic `valid`/stale hoạt động như chạy thật.
"""

from __future__ import annotations

import dataclasses
import time
from pathlib import Path

from ..models import CanFrame, LinkState, LinkStatus, Sink
from .base import Transport


class ReplayTransport(Transport):
    kind = "replay"

    def __init__(self, path: Path, speed: float = 1.0, loop: bool = True):
        super().__init__()
        if not path.exists():
            raise FileNotFoundError(f"Không tìm thấy file replay: {path}")
        self.path = path
        self.speed = speed
        self.loop = loop
        self.stats = {"frames": 0, "loops": 0, "file": str(path)}

    def _run(self, sink: Sink) -> None:
        sink(LinkStatus(LinkState.UP, f"replay {self.path.name} x{self.speed}"))
        while not self.stopping:
            t0_log: float | None = None
            t0_wall = time.monotonic()
            with self.path.open("r", encoding="ascii", errors="replace") as fh:
                for line in fh:
                    if self.stopping:
                        return
                    frame = CanFrame.from_candump(line)
                    if frame is None:
                        continue
                    if t0_log is None:
                        t0_log = frame.ts
                    if self.speed > 0:
                        delay = t0_wall + (frame.ts - t0_log) / self.speed - time.monotonic()
                        if delay > 0.002 and self._stop.wait(delay):
                            return
                    self.stats["frames"] += 1
                    sink(dataclasses.replace(frame, ts=time.time()))
            self.stats["loops"] += 1
            if not self.loop:
                break
        sink(LinkStatus(LinkState.DOWN, "replay kết thúc"))
