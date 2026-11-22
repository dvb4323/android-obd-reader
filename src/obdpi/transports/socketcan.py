"""Transport dây (phương án dự phòng): python-can.

Trên Pi:   interface=socketcan, channel=can0 (MCP2515 HAT hoặc CANable/candleLight gs_usb).
           Bật listen-only ở mức kernel:  ip link set can0 up type can bitrate 500000 listen-only on
Trên Windows: interface=slcan (CANable firmware slcan, channel=COMx, bitrate=500000)
              hoặc gs_usb (candleLight) — dùng để reverse-engineer ngay trên laptop.
"""

from __future__ import annotations

import logging
import time

from ..config import SocketCanConfig
from ..elm.link import sleep_interruptible
from ..models import CanFrame, LinkState, LinkStatus, Sink
from .base import Transport

log = logging.getLogger(__name__)


class SocketCanTransport(Transport):
    kind = "socketcan"

    def __init__(self, cfg: SocketCanConfig, ids: list[int] | None = None):
        super().__init__()
        self.cfg = cfg
        self.ids = sorted(set(ids or []))
        self._bus = None
        self.stats = {"frames": 0, "error_frames": 0, "reconnects": 0}

    def _interrupt(self) -> None:
        bus = self._bus
        if bus is not None:
            try:
                bus.shutdown()
            except Exception:  # noqa: BLE001
                pass

    def _run(self, sink: Sink) -> None:
        import can  # lazy import

        backoff = 1.0
        desc = f"{self.cfg.interface}:{self.cfg.channel}"
        while not self.stopping:
            sink(LinkStatus(LinkState.CONNECTING, desc))
            kwargs: dict = {"interface": self.cfg.interface, "channel": self.cfg.channel}
            if self.cfg.bitrate:
                kwargs["bitrate"] = self.cfg.bitrate
            if self.cfg.hw_filters and self.ids:
                kwargs["can_filters"] = [
                    {"can_id": i, "can_mask": 0x1FFFFFFF if i > 0x7FF else 0x7FF, "extended": i > 0x7FF} for i in self.ids
                ]
            try:
                with can.Bus(**kwargs) as bus:
                    self._bus = bus
                    sink(LinkStatus(LinkState.UP, desc))
                    backoff = 1.0
                    last = time.monotonic()
                    silent = False
                    while not self.stopping:
                        msg = bus.recv(timeout=0.2)
                        if msg is None:
                            if not silent and time.monotonic() - last > self.cfg.silence_timeout_s:
                                silent = True
                                sink(LinkStatus(LinkState.NO_DATA, "bus im lặng"))
                            continue
                        if msg.is_error_frame or msg.is_remote_frame:
                            self.stats["error_frames"] += 1
                            continue
                        last = time.monotonic()
                        if silent:
                            silent = False
                            sink(LinkStatus(LinkState.UP, desc))
                        ts = msg.timestamp if msg.timestamp and msg.timestamp > 1e9 else time.time()
                        self.stats["frames"] += 1
                        sink(CanFrame(ts, msg.arbitration_id, bytes(msg.data), msg.is_extended_id))
            except (can.CanError, OSError, ValueError) as exc:
                if self.stopping:
                    break
                self.stats["reconnects"] += 1
                log.warning("SocketCAN %s lỗi: %s — thử lại sau %.0fs", desc, exc, backoff)
                sink(LinkStatus(LinkState.DOWN, str(exc)))
            finally:
                self._bus = None
            sleep_interruptible(backoff, lambda: self.stopping)
            backoff = min(backoff * 2, 15.0)
        sink(LinkStatus(LinkState.DOWN, "stopped"))
