"""Ghép các khối: Transport -> Pipeline (decode + state + log) -> WsPublisher."""

from __future__ import annotations

import asyncio
import logging
import signal
import time
from collections import Counter
from typing import Any

from . import __version__
from .config import AppConfig, ConfigError
from .decoder import CanDecoder
from .interlock import SafetyInterlock
from .logger import CandumpLogger, SignalCsvLogger
from .models import CanFrame, Event, LinkStatus, SignalUpdate, VehicleInfo
from .publisher import UnknownCommand, WsPublisher
from .state import VehicleStateStore
from .transports import Transport, build_transport

log = logging.getLogger(__name__)


class Pipeline:
    """Chạy trong event loop chính. Transport gọi qua loop.call_soon_threadsafe(pipeline.handle, ev).

    Thứ tự: DECODE trước, GHI LOG sau — lỗi đĩa (thẻ SD đầy...) chỉ tắt log, không bao giờ làm mất dữ liệu cho UI.
    """

    def __init__(self, state: VehicleStateStore, decoder: CanDecoder | None, logger: CandumpLogger | None):
        self.state = state
        self.decoder = decoder
        self.logger = logger
        self.log_error: str | None = None
        self.frames = 0
        self.id_counts: Counter[int] = Counter()
        self.fps = 0.0
        self._fps_frames = 0
        self._fps_t = time.monotonic()

    def handle(self, ev: Event) -> None:
        if isinstance(ev, CanFrame):
            self.frames += 1
            self.id_counts[ev.arb_id] += 1
            if self.decoder is not None:
                for u in self.decoder.decode(ev):
                    self.state.apply(u)
            if self.logger is not None:
                try:
                    self.logger.write(ev)
                except OSError as exc:
                    self.disable_logger(exc)
        elif isinstance(ev, SignalUpdate):
            self.state.apply(ev)
        elif isinstance(ev, LinkStatus):
            self.state.set_link(ev)
        elif isinstance(ev, VehicleInfo):
            self.state.set_vehicle_info(ev)

    def disable_logger(self, exc: BaseException) -> None:
        self.log_error = f"{type(exc).__name__}: {exc}"
        log.error("Ghi CAN log lỗi (%s) -> TẠM NGỪNG ghi log, dữ liệu cho UI vẫn chạy bình thường", exc)
        logger, self.logger = self.logger, None
        if logger is not None:
            try:
                logger.close()
            except OSError:
                pass

    def update_fps(self) -> None:
        now = time.monotonic()
        dt = now - self._fps_t
        if dt > 0:
            self.fps = (self.frames - self._fps_frames) / dt
        self._fps_frames, self._fps_t = self.frames, now


def profile_info(cfg: AppConfig) -> dict[str, Any]:
    """Hồ sơ xe đang chạy -> {"id", "name"} cho UI (nằm trong `vehicle.profile` của hello / vehicle_info)."""
    if cfg.vehicle_id:
        return {"id": cfg.vehicle_id, "name": cfg.vehicle.name or cfg.vehicle_id}
    if cfg.transport.type == "simulator":
        return {"id": "simulator", "name": cfg.vehicle.name or "Xe giả lập"}
    return {"id": "generic", "name": cfg.vehicle.name or "OBD chung (chỉ PID chuẩn)"}


class App:
    def __init__(self, cfg: AppConfig, transport: Transport | None = None):
        self.cfg = cfg
        dbc = cfg.resolve_path(cfg.decoder.dbc)
        # Chưa có mapping (trước Phase 2) thì không cần đọc DBC: chỉ chạy PID (giống bản Android).
        if cfg.decoder.signals:
            if dbc is None:
                raise ConfigError("decoder.signals có mapping nhưng thiếu decoder.dbc")
            self.decoder: CanDecoder | None = CanDecoder(dbc, cfg.decoder.signals)
        else:
            self.decoder = None
            if dbc is not None and cfg.transport.type != "simulator":
                log.info("decoder.signals trống -> chưa giải mã CAN (chỉ PID). Điền sau Phase 2 (reverse-engineer).")
        wanted = self.decoder.wanted_ids if self.decoder else []
        self.transport = transport or build_transport(cfg, wanted)
        self.interlock = SafetyInterlock(cfg.interlock, vehicle_id=cfg.vehicle_id)
        self.state = VehicleStateStore(cfg.state, self.interlock, link_type=self.transport.kind)
        self.state.set_vehicle_profile(profile_info(cfg))

        log_dir = cfg.resolve_path(cfg.logging.dir)
        assert log_dir is not None
        lc = cfg.logging
        logger: CandumpLogger | None = None
        self.csv: SignalCsvLogger | None = None
        self._startup_log_error: str | None = None
        try:  # thư mục log không ghi được (overlay FS read-only, USB chưa cắm...) -> chạy tiếp, không log
            if lc.candump and self.transport.kind != "replay":
                logger = CandumpLogger(log_dir, lc.label, lc.rotate_mb, keep_mb=lc.keep_mb, min_free_mb=lc.min_free_mb)
            if lc.signals_csv:
                self.csv = SignalCsvLogger(log_dir, logger.session if logger else time.strftime("%Y%m%d_%H%M%S"),
                                           lc.csv_hz, extra=[*self.transport.signal_names, *cfg.decoder.signals])
        except OSError as exc:
            self._startup_log_error = f"{type(exc).__name__}: {exc}"
            log.error("Không tạo được log trong %s (%s) -> chạy KHÔNG ghi log", log_dir, exc)
        self.pipeline = Pipeline(self.state, self.decoder, logger)
        self.pipeline.log_error = self._startup_log_error
        self.publisher = WsPublisher(cfg.publisher, self.state, self.handle_command,
                                     on_snapshot=self._write_csv if self.csv else None)
        self.state.add_listener(self.publisher.publish_event)
        self.started = time.time()
        self.exit_code = 0
        self._stop_event: asyncio.Event | None = None

    @property
    def logger(self) -> CandumpLogger | None:
        return self.pipeline.logger

    def _write_csv(self, snap: dict[str, Any]) -> None:
        if self.csv is None:
            return
        try:
            self.csv.write(snap)
        except OSError as exc:
            log.error("Ghi CSV tín hiệu lỗi (%s) -> tạm ngừng ghi CSV", exc)
            self.pipeline.log_error = f"csv: {exc}"
            csv, self.csv = self.csv, None
            try:
                csv.close()
            except OSError:
                pass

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
                raise ValueError("Không có CAN log đang ghi (logging.candump=false, đang replay, hoặc lỗi đĩa)")
            path = self.logger.mark(label)
            log.info("MARK %s", label)
            return {"marked": label, "file": str(path)}
        if cmd == "confirm_manual":
            return {"manual": self.interlock.confirm(msg.get("item"), msg.get("on", True))}
        if cmd in ("sim_set", "sim_reset"):
            return self.transport.control(msg)
        raise UnknownCommand(cmd)

    def status(self) -> dict[str, Any]:
        top = self.pipeline.id_counts.most_common(15)
        logger = self.logger
        return {
            "version": __version__,
            "platform": "python",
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
            "log_file": str(logger.current_path) if logger and logger.current_path else None,
            "log_error": self.pipeline.log_error,
            "signal_age_s": {n: self.state.age_s(n)
                             for n in ("steer_deg", "brake_on", "gear", "rpm", "speed_kph", "parking_brake")},
            "interlock": self.interlock.status(),
            "clients": len(self.publisher.clients),
            "link": {"state": self.state.link_state.value, "detail": self.state.link_detail},
            "vehicle_profile": self.state.vehicle_profile,
        }

    # ------------------------------------------------------------------ lifecycle

    def request_stop(self) -> None:
        if self._stop_event is not None:
            self._stop_event.set()

    def _on_transport_fatal(self, exc: BaseException) -> None:
        self.exit_code = 1
        log.error("Transport chết vì lỗi không lường trước (%s) -> dừng obdpi với mã 1 "
                  "(systemd sẽ tự khởi động lại)", exc)
        self.request_stop()

    async def run(self, stop_event: asyncio.Event | None = None) -> None:
        loop = asyncio.get_running_loop()
        self._stop_event = stop_event or asyncio.Event()
        for sig in (signal.SIGINT, signal.SIGTERM):
            try:
                loop.add_signal_handler(sig, self._stop_event.set)
            except (NotImplementedError, RuntimeError, ValueError):  # Windows / không phải main thread
                pass
        await self.publisher.start()
        self.transport.on_fatal = lambda exc: loop.call_soon_threadsafe(self._on_transport_fatal, exc)
        self.transport.start(lambda ev: loop.call_soon_threadsafe(self.pipeline.handle, ev))
        stats_task = asyncio.create_task(self._stats_loop())
        try:
            await self._stop_event.wait()
        finally:
            stats_task.cancel()
            await loop.run_in_executor(None, self.transport.stop)
            await self.publisher.stop()
            for closer in (self.logger, self.csv):
                if closer is not None:
                    try:
                        closer.close()
                    except OSError as exc:  # flush lần cuối khi đĩa đầy — không che lỗi gốc
                        log.error("Đóng file log lỗi: %s", exc)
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
