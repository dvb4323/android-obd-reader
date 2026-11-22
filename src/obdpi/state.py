"""Trạng thái xe hiện tại + phát sinh event.

Thay cho cụm MutableStateFlow trong BluetoothViewModel.kt: mỗi tín hiệu có giá trị, thời điểm nhận,
nguồn, và cờ `valid` (còn tươi hay đã cũ). Chỉ chạy trong event loop chính -> không cần lock.
"""

from __future__ import annotations

import time
from typing import Any, Callable

from . import CONTRACT_VERSION
from .config import StateConfig
from .contract import CORE_NAMES, coerce
from .interlock import SafetyInterlock
from .models import LinkState, LinkStatus, SignalUpdate, VehicleInfo

EventListener = Callable[[dict[str, Any]], None]


class VehicleStateStore:
    def __init__(self, cfg: StateConfig, interlock: SafetyInterlock, link_type: str):
        self.cfg = cfg
        self.interlock = interlock
        self.link_type = link_type
        self.link_state = LinkState.DOWN
        self.link_detail = ""
        self.vehicle_info: dict[str, Any] = {}
        # name -> (value, recv_monotonic, source, ts_epoch)
        self._vals: dict[str, tuple[Any, float, str, float]] = {}
        self._listeners: list[EventListener] = []
        self._seq = 0
        self._last_steer: tuple[float, float] | None = None
        self._rate_ema: float | None = None
        self._explicit_rate_m = -1e9
        self._last_interlock: bool | None = None

    # ------------------------------------------------------------------ events

    def add_listener(self, fn: EventListener) -> None:
        self._listeners.append(fn)

    def _emit(self, name: str, data: dict[str, Any] | None = None) -> None:
        evt = {"v": CONTRACT_VERSION, "type": "event", "name": name, "ts": time.time(), **(data or {})}
        for fn in self._listeners:
            fn(evt)

    # ------------------------------------------------------------------ inputs

    def apply(self, u: SignalUpdate) -> None:
        now_m = time.monotonic()
        value = coerce(u.name, u.value)
        prev = self._vals.get(u.name)
        self._vals[u.name] = (value, now_m, u.source, u.ts)

        if u.name == "steer_rate_dps":
            self._explicit_rate_m = now_m
        elif u.name == "steer_deg" and isinstance(value, float):
            self._derive_steer_rate(value, u.ts, now_m)

        if prev is not None and prev[0] != value:
            if u.name == "gear":
                self._emit("gear_changed", {"from": prev[0], "to": value})
            elif u.name == "brake_on":
                self._emit("brake_pressed" if value else "brake_released")

    def _derive_steer_rate(self, v: float, ts: float, now_m: float) -> None:
        if now_m - self._explicit_rate_m < 1.0:
            self._last_steer = (v, ts)
            return
        if self._last_steer is not None:
            pv, pts = self._last_steer
            dt = ts - pts
            if 0 < dt < 0.5:
                inst = (v - pv) / dt
                a = self.cfg.steer_rate_alpha
                self._rate_ema = inst if self._rate_ema is None else a * inst + (1 - a) * self._rate_ema
                self._vals["steer_rate_dps"] = (round(self._rate_ema, 1), now_m, "derived", ts)
        self._last_steer = (v, ts)

    def set_link(self, st: LinkStatus) -> None:
        changed = st.state != self.link_state  # chỉ phát event khi đổi trạng thái, không spam theo detail
        self.link_state, self.link_detail = st.state, st.detail
        if changed:
            self._emit("link_changed", {"state": st.state.value, "detail": st.detail})

    def set_vehicle_info(self, info: VehicleInfo) -> None:
        self.vehicle_info = info.to_dict()
        self._emit("vehicle_info", {"vehicle": self.vehicle_info})

    # ------------------------------------------------------------------ outputs

    def _limit(self, name: str, source: str) -> float:
        if name in self.cfg.stale_overrides:
            return self.cfg.stale_overrides[name]
        if source.startswith(("pid:", "uds:")):
            return self.cfg.poll_stale_s
        return self.cfg.stale_s

    def value(self, name: str) -> tuple[Any, bool]:
        entry = self._vals.get(name)
        if entry is None:
            return None, False
        value, recv_m, source, _ = entry
        return value, (time.monotonic() - recv_m) <= self._limit(name, source)

    def snapshot(self) -> dict[str, Any]:
        """Bản tin `state` theo hợp đồng v1 (xem docs/CONTRACT.md)."""
        self._seq += 1
        out: dict[str, Any] = {"v": CONTRACT_VERSION, "type": "state", "seq": self._seq, "ts": round(time.time(), 3)}
        valid: dict[str, bool] = {}
        for name in CORE_NAMES:
            out[name], valid[name] = self.value(name)

        rpm, rpm_ok = out["rpm"], valid["rpm"]
        out["engine_running"] = (rpm >= self.cfg.engine_running_rpm) if (rpm_ok and rpm is not None) else None
        valid["engine_running"] = out["engine_running"] is not None
        out["valid"] = valid

        extra: dict[str, Any] = {}
        extra_valid: dict[str, bool] = {}
        for name in self._vals:
            if name not in CORE_NAMES:
                extra[name], extra_valid[name] = self.value(name)
        out["extra"] = extra
        out["extra_valid"] = extra_valid
        out["link"] = {"type": self.link_type, "state": self.link_state.value, "detail": self.link_detail}

        ok, reasons, warnings = self.interlock.evaluate(out)
        out["interlock"] = {"ok": ok, "reasons": reasons, "warnings": warnings}
        if ok != self._last_interlock:
            self._last_interlock = ok
            self._emit("interlock_changed", {"ok": ok, "reasons": reasons})
        return out
