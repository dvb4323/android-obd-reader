"""Ghép các khối: Transport -> Pipeline (log + decode + state) -> WsPublisher."""

from __future__ import annotations

import asyncio
import logging
import signal
import time
from collections import Counter
from typing import Any

from .config import AppConfig
from .decoder import CanDecoder
from .interlock import SafetyInterlock
from .logger import CandumpLogger, SignalCsvLogger
from .models import CanFrame, Event, LinkStatus, SignalUpdate, VehicleInfo
from .publisher import UnknownCommand, WsPublisher
from .state import VehicleStateStore
from .transports import Transport, build_transport

log = logging.getLogger(__name__)


class Pipeline:
    """Chạy trong event loop chính. Transport gọi qua loop.call_soon_threadsafe(pipeline.handle, ev)."""

    def __init__(self, state: VehicleStateStore, decoder: CanDecoder | None, logger: CandumpLogger | None):
        self.state = state
        self.decoder = decoder
        self.logger = logger
        self.frames = 0
        self.id_counts: Counter[int] = Counter()
        self.fps = 0.0
        self._fps_frames = 0
        self._fps_t = time.monotonic()

    def handle(self, ev: Event) -> None:
        if isinstance(ev, CanFrame):
            self.frames += 1
            self.id_counts[ev.arb_id] += 1
            if self.logger is not None:
                self.logger.write(ev)
            if self.decoder is not None:
                for u in self.decoder.decode(ev):
                    self.state.apply(u)
        elif isinstance(ev, SignalUpdate):
            self.state.apply(ev)
        elif isinstance(ev, LinkStatus):
            self.state.set_link(ev)
        elif isinstance(ev, VehicleInfo):
            self.state.set_vehicle_info(ev)

    def update_fps(self) -> None:
        now = time.monotonic()
        dt = now - self._fps_t
        if dt > 0:
            self.fps = (self.frames - self._fps_frames) / dt
        self._fps_frames, self._fps_t = self.frames, now


class App:
    def __init__(self, cfg: AppConfig, transport: Transport | None = None):
        self.cfg = cfg
        dbc = cfg.resolve_path(cfg.decoder.dbc)
        self.decoder = CanDecoder(dbc, cfg.decoder.signals) if dbc else None
        wanted = self.decoder.wanted_ids if self.decoder else []
        self.transport = transport or build_transport(cfg, wanted)
        self.state = VehicleStateStore(cfg.state, SafetyInterlock(cfg.interlock), link_type=self.transport.kind)

        log_dir = cfg.resolve_path(cfg.logging.dir)
        assert log_dir is not None
        record = cfg.logging.candump and self.transport.kind != "replay"
        self.logger = CandumpLogger(log_dir, cfg.logging.label, cfg.logging.rotate_mb) if record else None
        self.csv = (
            SignalCsvLogger(log_dir, self.logger.session if self.logger else time.strftime("%Y%m%d_%H%M%S"),
                            cfg.logging.csv_hz)
            if cfg.logging.signals_csv
            else None
        )
        self.pipeline = Pipeline(self.state, self.decoder, self.logger)
        self.publisher = WsPublisher(cfg.publisher, self.state, self.handle_command,
                                     on_snapshot=self.csv.write if self.csv else None)
        self.state.add_listener(self.publisher.publish_event)
        self.started = time.time()
        self._stop_event: asyncio.Event | None = None

    # ------------------------------------------------------------------ commands

    def handle_command(self, msg: dict[str, Any]) -> dict[str, Any]:
        cmd = msg["cmd"]
        if cmd == "get_status":
            return {"status": self.status()}
        if cmd == "get_vehicle_info":
            return {"vehicle": self.state.vehicle_info}
        if cmd == "mark":
            label = str(msg.get("label") or "mark")[:64]
            if self.logger is None:
                raise ValueError("Không có CAN log đang ghi (logging.candump=false hoặc đang replay)")
            path = self.logger.mark(label)
            log.info("MARK %s", label)
            return {"marked": label, "file": str(path)}
        if cmd in ("sim_set", "sim_reset"):
            return self.transport.control(msg)
        raise UnknownCommand(cmd)

    def status(self) -> dict[str, Any]:
        top = self.pipeline.id_counts.most_common(15)
        return {
            "uptime_s": round(time.time() - self.started, 1),
            "transport": {"kind": self.transport.kind, **self.transport.stats},
            "frames": self.pipeline.frames,
            "fps": round(self.pipeline.fps, 1),
            "unique_ids": len(self.pipeline.id_counts),
            "top_ids": [{"id": f"{i:03X}", "count": c} for i, c in top],
            "decoder": {
                "dbc": str(self.decoder.dbc_path) if self.decoder else None,
                "wanted_ids": [f"{i:03X}" for i in (self.decoder.wanted_ids if self.decoder else [])],
                "decode_errors": self.decoder.decode_errors if self.decoder else 0,
            },
            "log_file": str(self.logger.current_path) if self.logger and self.logger.current_path else None,
            "clients": len(self.publisher.clients),
            "link": {"state": self.state.link_state.value, "detail": self.state.link_detail},
        }

    # ------------------------------------------------------------------ lifecycle

    def request_stop(self) -> None:
        if self._stop_event is not None:
            self._stop_event.set()

    async def run(self, stop_event: asyncio.Event | None = None) -> None:
        loop = asyncio.get_running_loop()
        self._stop_event = stop_event or asyncio.Event()
        for sig in (signal.SIGINT, signal.SIGTERM):
            try:
                loop.add_signal_handler(sig, self._stop_event.set)
            except (NotImplementedError, RuntimeError, ValueError):  # Windows / không phải main thread
                pass
        await self.publisher.start()
        self.transport.start(lambda ev: loop.call_soon_threadsafe(self.pipeline.handle, ev))
        stats_task = asyncio.create_task(self._stats_loop())
        try:
            await self._stop_event.wait()
        finally:
            stats_task.cancel()
            await loop.run_in_executor(None, self.transport.stop)
            await self.publisher.stop()
            if self.logger:
                self.logger.close()
            if self.csv:
                self.csv.close()
            log.info("Đã dừng. Tổng frame: %d", self.pipeline.frames)

    async def _stats_loop(self) -> None:
        n = 0
        while True:
            await asyncio.sleep(1.0)
            self.pipeline.update_fps()
            n += 1
            if n % 10 == 0:
                log.info("link=%s fps=%.0f ids=%d clients=%d", self.state.link_state.value, self.pipeline.fps,
                         len(self.pipeline.id_counts), len(self.publisher.clients))
