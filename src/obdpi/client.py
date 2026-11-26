"""SDK cho teammate: kết nối WebSocket của obdpi và nhận trạng thái xe.

Cách dùng nhanh nhất (vòng lặp game/Pygame/Qt — không cần asyncio):

    from obdpi.client import VehicleClient

    client = VehicleClient("ws://localhost:8765")   # trên Pi: ws://127.0.0.1:8765
    client.start()
    while running:
        s = client.latest()            # VehicleSnapshot | None
        if s and s.interlock_ok:
            draw_wheel(s.steer_deg)    # dương = trái
        for evt in client.events():    # gear_changed, brake_pressed, turn_signal_changed, interlock_changed...
            ...
    client.stop()

UI viết bằng Android (Kotlin) thì dùng SDK tương đương android/client (VehicleClient.kt) — cùng hợp đồng v1.

Không phụ thuộc phần còn lại của obdpi (chỉ cần `pip install websockets`) -> teammate có thể
copy riêng file này sang project UI.
"""

from __future__ import annotations

import json
import logging
import queue
import threading
import time
from dataclasses import dataclass, field
from typing import Any

from websockets.exceptions import ConnectionClosed, InvalidHandshake, InvalidURI
from websockets.sync.client import ClientConnection, connect

log = logging.getLogger(__name__)


@dataclass(frozen=True)
class VehicleSnapshot:
    """Bản tin `state` dạng có kiểu. Giá trị None = chưa từng nhận; kiểm tra `valid` trước khi dùng."""

    seq: int
    ts: float
    steer_deg: float | None
    steer_rate_dps: float | None
    accel_pct: float | None
    brake_on: bool | None
    brake_pct: float | None
    gear: str | None
    rpm: float | None
    speed_kph: float | None
    parking_brake: bool | None
    engine_running: bool | None
    valid: dict[str, bool]
    interlock_ok: bool
    interlock_reasons: list[str]
    interlock_warnings: list[str]
    link_state: str
    extra: dict[str, Any] = field(default_factory=dict)
    raw: dict[str, Any] = field(default_factory=dict, repr=False)
    # bổ sung 2026-11-26 — None nếu server cũ hoặc xe chưa map tín hiệu này
    turn_signal: str | None = None  # OFF | LEFT | RIGHT | HAZARD | UNKNOWN
    seatbelt_on: bool | None = None
    door_open: bool | None = None

    @classmethod
    def from_message(cls, m: dict[str, Any]) -> "VehicleSnapshot":
        il = m.get("interlock", {})
        return cls(
            seq=m.get("seq", 0), ts=m.get("ts", 0.0),
            steer_deg=m.get("steer_deg"), steer_rate_dps=m.get("steer_rate_dps"),
            accel_pct=m.get("accel_pct"), brake_on=m.get("brake_on"), brake_pct=m.get("brake_pct"),
            gear=m.get("gear"), rpm=m.get("rpm"), speed_kph=m.get("speed_kph"),
            parking_brake=m.get("parking_brake"), engine_running=m.get("engine_running"),
            valid=m.get("valid", {}), interlock_ok=bool(il.get("ok", False)),
            interlock_reasons=list(il.get("reasons", [])), interlock_warnings=list(il.get("warnings", [])),
            link_state=m.get("link", {}).get("state", "down"), extra=m.get("extra", {}), raw=m,
            turn_signal=m.get("turn_signal"), seatbelt_on=m.get("seatbelt_on"),
            door_open=m.get("door_open"),
        )

    def is_valid(self, name: str) -> bool:
        return bool(self.valid.get(name))

    @property
    def age_s(self) -> float:
        return time.time() - self.ts


class VehicleClient:
    """Client chạy nền (thread), tự kết nối lại. An toàn khi gọi từ thread UI."""

    def __init__(self, url: str = "ws://localhost:8765", reconnect_s: float = 1.0, stale_after_s: float = 0.5):
        self.url = url
        self.reconnect_s = reconnect_s
        self.stale_after_s = stale_after_s
        self.hello: dict[str, Any] | None = None
        self._latest: VehicleSnapshot | None = None
        self._latest_at = 0.0
        self._events: queue.Queue[dict[str, Any]] = queue.Queue(maxsize=1000)
        self._replies: queue.Queue[dict[str, Any]] = queue.Queue(maxsize=100)
        self._ws: ClientConnection | None = None
        self._stop = threading.Event()
        self._thread: threading.Thread | None = None
        self._lock = threading.Lock()

    # ------------------------------------------------------------------ public API

    def start(self) -> "VehicleClient":
        self._stop.clear()
        self._thread = threading.Thread(target=self._run, name="obdpi-client", daemon=True)
        self._thread.start()
        return self

    def stop(self) -> None:
        self._stop.set()
        ws = self._ws
        if ws is not None:
            ws.close()
        if self._thread:
            self._thread.join(3)

    @property
    def connected(self) -> bool:
        return self._ws is not None

    def latest(self) -> VehicleSnapshot | None:
        """Snapshot mới nhất; None nếu chưa có hoặc đã quá `stale_after_s` (mất kết nối) -> UI phải dừng thử thách."""
        with self._lock:
            if self._latest is None or time.monotonic() - self._latest_at > self.stale_after_s:
                return None
            return self._latest

    def events(self) -> list[dict[str, Any]]:
        out = []
        while True:
            try:
                out.append(self._events.get_nowait())
            except queue.Empty:
                return out

    def send(self, cmd: str, **kwargs: Any) -> None:
        """Gửi lệnh không chờ trả lời (ví dụ send("mark", label="challenge_1_start"))."""
        ws = self._ws
        if ws is None:
            raise ConnectionError("Chưa kết nối tới obdpi")
        ws.send(json.dumps({"cmd": cmd, **kwargs}))

    def request(self, cmd: str, timeout: float = 2.0, **kwargs: Any) -> dict[str, Any]:
        """Gửi lệnh và chờ reply (ví dụ request("get_status"))."""
        req_id = f"{cmd}-{time.monotonic_ns()}"
        self.send(cmd, id=req_id, **kwargs)
        end = time.monotonic() + timeout
        while time.monotonic() < end:
            try:
                reply = self._replies.get(timeout=max(0.01, end - time.monotonic()))
            except queue.Empty:
                break
            if reply.get("id") == req_id:
                return reply
        raise TimeoutError(f"Không nhận được reply cho {cmd}")

    # ------------------------------------------------------------------ internals

    def _dispatch(self, msg: dict[str, Any]) -> None:
        kind = msg.get("type")
        if kind == "state":
            snap = VehicleSnapshot.from_message(msg)
            with self._lock:
                self._latest, self._latest_at = snap, time.monotonic()
        elif kind == "event":
            self._put(self._events, msg)
        elif kind == "reply":
            self._put(self._replies, msg)
        elif kind == "hello":
            self.hello = msg

    @staticmethod
    def _put(q: queue.Queue, item: dict[str, Any]) -> None:
        try:
            q.put_nowait(item)
        except queue.Full:  # UI không đọc -> bỏ bản cũ nhất
            try:
                q.get_nowait()
            except queue.Empty:
                pass
            q.put_nowait(item)

    def _run(self) -> None:
        while not self._stop.is_set():
            try:
                with connect(self.url, open_timeout=3, close_timeout=1) as ws:
                    self._ws = ws
                    log.info("Đã kết nối %s", self.url)
                    for raw in ws:
                        try:
                            self._dispatch(json.loads(raw))
                        except (ValueError, TypeError):
                            log.debug("Bỏ qua bản tin lỗi: %r", raw[:200])
            except (OSError, ConnectionClosed, InvalidHandshake, InvalidURI, TimeoutError) as exc:
                log.debug("Kết nối %s lỗi: %s", self.url, exc)
            finally:
                self._ws = None
            self._stop.wait(self.reconnect_s)
