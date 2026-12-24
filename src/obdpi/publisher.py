"""WebSocket server — cửa giao tiếp DUY NHẤT với UI của teammate (hợp đồng: docs/CONTRACT.md).

Server -> client:  hello (1 lần) | state (rate_hz) | event (khi xảy ra) | reply (trả lời lệnh)
Client -> server:  {"cmd": "ping" | "get_status" | "get_vehicle_info" | "mark" | "confirm_manual" | "sim_set" | "sim_reset", "id": ...}
Bản Kotlin chạy trên Android (android/core/.../Gateway.kt) phát ĐÚNG các bản tin này.
"""

from __future__ import annotations

import asyncio
import json
import logging
import time
from typing import Any, Callable

from websockets.asyncio.server import ServerConnection, broadcast, serve
from websockets.exceptions import ConnectionClosed

from . import CONTRACT_VERSION, __version__
from .config import PublisherConfig
from .contract import CORE_NAMES, EVENT_NAMES
from .state import VehicleStateStore

log = logging.getLogger(__name__)

CommandHandler = Callable[[dict[str, Any]], dict[str, Any]]


class UnknownCommand(Exception):
    pass


def _dumps(obj: dict[str, Any]) -> str:
    return json.dumps(obj, separators=(",", ":"), ensure_ascii=False)


class WsPublisher:
    def __init__(
        self,
        cfg: PublisherConfig,
        state: VehicleStateStore,
        on_command: CommandHandler | None = None,
        on_snapshot: Callable[[dict[str, Any]], None] | None = None,
    ):
        self.cfg = cfg
        self.state = state
        self.on_command = on_command
        self.on_snapshot = on_snapshot
        self.clients: set[ServerConnection] = set()
        self._server = None
        self._task: asyncio.Task | None = None
        self.sent_states = 0
        self.loop_errors = 0

    @property
    def port(self) -> int:
        assert self._server is not None
        return self._server.sockets[0].getsockname()[1]

    async def start(self) -> None:
        self._server = await serve(self._handler, self.cfg.host, self.cfg.port, ping_interval=10, ping_timeout=10,
                                   max_size=2**16)
        self._task = asyncio.create_task(self._loop(), name="publisher-loop")
        log.info("WebSocket: ws://%s:%d  (%.0f Hz)", self.cfg.host, self.port, self.cfg.rate_hz)

    async def stop(self) -> None:
        if self._task:
            self._task.cancel()
            try:
                await self._task
            except asyncio.CancelledError:
                pass
        if self._server:
            self._server.close()
            await self._server.wait_closed()

    def hello(self) -> dict[str, Any]:
        return {
            "v": CONTRACT_VERSION,
            "type": "hello",
            "server": "obdpi",
            "version": __version__,
            "platform": "python",
            "rate_hz": self.cfg.rate_hz,
            "signals": list(CORE_NAMES),
            "events": list(EVENT_NAMES),
            "link": {"type": self.state.link_type, "state": self.state.link_state.value},
            "vehicle": self.state.vehicle_info,
            "ts": time.time(),
        }

    async def _handler(self, ws: ServerConnection) -> None:
        self.clients.add(ws)
        log.info("Client kết nối: %s (tổng %d)", ws.remote_address, len(self.clients))
        try:
            await ws.send(_dumps(self.hello()))
            async for raw in ws:
                await ws.send(_dumps(self.handle_command(raw)))
        except ConnectionClosed:
            pass
        finally:
            self.clients.discard(ws)
            log.info("Client ngắt: %s (còn %d)", ws.remote_address, len(self.clients))

    def handle_command(self, raw: str | bytes) -> dict[str, Any]:
        base: dict[str, Any] = {"v": CONTRACT_VERSION, "type": "reply"}
        try:
            msg = json.loads(raw)
            if not isinstance(msg, dict) or "cmd" not in msg:
                raise ValueError
        except ValueError:
            return {**base, "ok": False, "error": "invalid_json: cần {\"cmd\": ...}"}
        base.update(cmd=msg["cmd"], id=msg.get("id"))
        if msg["cmd"] == "ping":
            return {**base, "ok": True, "ts": time.time()}
        if self.on_command is None:
            return {**base, "ok": False, "error": "unknown_command"}
        try:
            return {**base, "ok": True, **self.on_command(msg)}
        except UnknownCommand:
            return {**base, "ok": False, "error": "unknown_command"}
        except (ValueError, TypeError) as exc:
            return {**base, "ok": False, "error": str(exc)}
        except Exception as exc:  # noqa: BLE001 — lỗi ghi đĩa khi mark... không được làm rớt kết nối của UI
            log.exception("Lệnh %s lỗi", msg.get("cmd"))
            return {**base, "ok": False, "error": f"internal_error: {type(exc).__name__}: {exc}"}

    def publish_event(self, evt: dict[str, Any]) -> None:
        if self.clients:
            broadcast(self.clients, _dumps(evt))

    async def _loop(self) -> None:
        loop = asyncio.get_running_loop()
        period = 1.0 / self.cfg.rate_hz
        next_t = loop.time()
        last_err = -1e9
        while True:
            try:
                snap = self.state.snapshot()
                if self.on_snapshot:
                    self.on_snapshot(snap)
                if self.clients:
                    broadcast(self.clients, _dumps(snap))
                    self.sent_states += 1
            except Exception:  # noqa: BLE001 — vòng phát 30 Hz không bao giờ được chết im lặng
                self.loop_errors += 1
                if loop.time() - last_err > 10:  # log tối đa 1 lần / 10 s
                    last_err = loop.time()
                    log.exception("Lỗi trong vòng phát state (lần %d)", self.loop_errors)
            next_t += period
            delay = next_t - loop.time()
            if delay < -period:  # bị trễ nhiều (CPU bận) -> bỏ nhịp, không dồn
                next_t = loop.time()
                delay = 0
            await asyncio.sleep(max(0.0, delay))
