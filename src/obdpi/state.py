"""Trạng thái xe hiện tại + phát sinh event.

Mỗi tín hiệu có giá trị, thời điểm nhận, nguồn và cờ `valid` (còn tươi hay đã cũ). Chỉ chạy trong event loop
chính -> không cần lock. Bản Kotlin (Android): android/core/src/main/kotlin/com/obdpi/core/StateStore.kt.
"""

from __future__ import annotations

import time
from typing import Any, Callable, NamedTuple

from . import CONTRACT_VERSION
from .config import StateConfig
from .contract import CORE_NAMES, coerce
from .interlock import SafetyInterlock
from .models import LinkState, LinkStatus, SignalUpdate, VehicleInfo

EventListener = Callable[[dict[str, Any]], None]

# Event khi tín hiệu rời rạc đổi giá trị (không phát cho giá trị đầu tiên nhận được).
_FROM_TO_EVENTS = {"gear": "gear_changed", "turn_signal": "turn_signal_changed"}  # {"from": .., "to": ..}
_TOGGLE_EVENTS = {"brake_on": ("brake_pressed", "brake_released")}
_TO_EVENTS = {"parking_brake": "parking_brake_changed", "seatbelt_on": "seatbelt_changed", "door_open": "door_changed"}


class _Entry(NamedTuple):
    value: Any
    recv_m: float  # time.monotonic() lúc nhận
    source: str
    ts: float  # epoch của frame/poll
    max_age: float | None


class VehicleStateStore:
    def __init__(self, cfg: StateConfig, interlock: SafetyInterlock, link_type: str):
        self.cfg = cfg
        self.interlock = interlock
        self.link_type = link_type
        self.link_state = LinkState.DOWN
        self.link_detail = ""
        self.vehicle_info: dict[str, Any] = {}
        self.vehicle_profile: dict[str, Any] = {}  # hồ sơ xe đang dùng {"id", "name"} — kèm trong vehicle_info
        self._vals: dict[str, _Entry] = {}
        self._listeners: list[EventListener] = []
        self._seq = 0
        self._last_steer: tuple[float, float] | None = None
        self._rate_ema: float | None = None
        self._explicit_rate_m = -1e9
        self._turn_direct = False  # True khi DBC map thẳng `turn_signal` -> không tự suy ra từ turn_left/right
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
        self._vals[u.name] = _Entry(value, now_m, u.source, u.ts, u.max_age)

        if u.name == "steer_rate_dps":
            self._explicit_rate_m = now_m
        elif u.name == "steer_deg" and isinstance(value, float):
            self._derive_steer_rate(value, u.ts, now_m)
        elif u.name == "turn_signal" and u.source != "derived":
            self._turn_direct = True
        elif u.name in ("turn_left", "turn_right") and not self._turn_direct:
            self._derive_turn_signal(u.ts)

        if prev is not None and prev.value != value:
            self._emit_change(u.name, prev.value, value)

    def _emit_change(self, name: str, old: Any, new: Any) -> None:
        if name in _FROM_TO_EVENTS:
            self._emit(_FROM_TO_EVENTS[name], {"from": old, "to": new})
        elif name in _TOGGLE_EVENTS and new is not None:
            on, off = _TOGGLE_EVENTS[name]
            self._emit(on if new else off)
        elif name in _TO_EVENTS:
            self._emit(_TO_EVENTS[name], {"to": new})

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
                self._vals["steer_rate_dps"] = _Entry(round(self._rate_ema, 1), now_m, "derived", ts, None)
        self._last_steer = (v, ts)

    def _derive_turn_signal(self, ts: float) -> None:
        """turn_left + turn_right (thường là 2 bit đèn trong cùng message) -> turn_signal OFF/LEFT/RIGHT/HAZARD."""
        left, _ = self.value("turn_left")
        right, _ = self.value("turn_right")
        left, right = bool(left), bool(right)
        turn = "HAZARD" if left and right else "LEFT" if left else "RIGHT" if right else "OFF"
        self.apply(SignalUpdate("turn_signal", turn, ts, "derived"))

    def set_link(self, st: LinkStatus) -> None:
        changed = st.state != self.link_state  # chỉ phát event khi đổi trạng thái, không spam theo detail
        self.link_state, self.link_detail = st.state, st.detail
        if changed:
            self._emit("link_changed", {"state": st.state.value, "detail": st.detail})

    def set_vehicle_profile(self, profile: dict[str, Any]) -> None:
        self.vehicle_profile = dict(profile)
        self.vehicle_info = {**self.vehicle_info, "profile": self.vehicle_profile}

    def set_vehicle_info(self, info: VehicleInfo) -> None:
        self.vehicle_info = info.to_dict()
        if self.vehicle_profile:
            self.vehicle_info["profile"] = self.vehicle_profile
        self._emit("vehicle_info", {"vehicle": self.vehicle_info})

    # ------------------------------------------------------------------ outputs

    def _limit(self, name: str, e: _Entry) -> float:
        if name in self.cfg.stale_overrides:
            return self.cfg.stale_overrides[name]
        if e.source.startswith(("pid:", "uds:")):
            return max(self.cfg.poll_stale_s, e.max_age or 0.0)
        return e.max_age if e.max_age else self.cfg.stale_s

    def value(self, name: str) -> tuple[Any, bool]:
        e = self._vals.get(name)
        if e is None:
            return None, False
        return e.value, (time.monotonic() - e.recv_m) <= self._limit(name, e)

    def age_s(self, name: str) -> float | None:
        e = self._vals.get(name)
        return None if e is None else round(time.monotonic() - e.recv_m, 3)

    def core_view(self) -> dict[str, Any]:
        """Giá trị + valid của tín hiệu chuẩn, KHÔNG tăng seq và không đánh giá interlock."""
        out: dict[str, Any] = {}
        valid: dict[str, bool] = {}
        for name in CORE_NAMES:
            out[name], valid[name] = self.value(name)
        rpm, rpm_ok = out["rpm"], valid["rpm"]
        out["engine_running"] = (rpm >= self.cfg.engine_running_rpm) if (rpm_ok and rpm is not None) else None
        valid["engine_running"] = out["engine_running"] is not None
        out["valid"] = valid
        out["link"] = {"type": self.link_type, "state": self.link_state.value, "detail": self.link_detail}
        return out

    def snapshot(self) -> dict[str, Any]:
        """Bản tin `state` theo hợp đồng v1 (xem docs/CONTRACT.md)."""
        self._seq += 1
        out: dict[str, Any] = {"v": CONTRACT_VERSION, "type": "state", "seq": self._seq, "ts": round(time.time(), 3)}
        view = self.core_view()
        link = view.pop("link")
        out.update(view)

        extra: dict[str, Any] = {}
        extra_valid: dict[str, bool] = {}
        for name in self._vals:
            if name not in CORE_NAMES:
                extra[name], extra_valid[name] = self.value(name)
        out["extra"] = extra
        out["extra_valid"] = extra_valid
        out["link"] = link

        ok, reasons, warnings = self.interlock.evaluate(out)
        out["interlock"] = {"ok": ok, "reasons": reasons, "warnings": warnings,
                            "manual": self.interlock.manual()}
        if ok != self._last_interlock:
            self._last_interlock = ok
            self._emit("interlock_changed", {"ok": ok, "reasons": reasons})
        return out
