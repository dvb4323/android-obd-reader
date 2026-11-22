"""Xe giả lập: sinh CAN frame thật (encode bằng dbc/sim_vehicle.dbc) -> đi qua ĐÚNG pipeline như xe thật.

Teammate dùng để dev UI trên Windows, không cần xe/Pi/adapter:
    python -m obdpi mock

Kịch bản "demo" lặp mỗi 60s: idle -> đánh lái qua lại -> đạp phanh -> nhấp ga -> giữ lái -> vào số D
(để test interlock) -> về N. Điều khiển trực tiếp qua WebSocket:
    {"cmd": "sim_set", "steer_deg": -90, "gear": "D"}     # ghi đè giá trị
    {"cmd": "sim_reset"}                                  # bỏ ghi đè, quay lại kịch bản
"""

from __future__ import annotations

import math
import random
import threading
import time
from pathlib import Path
from typing import Any

import cantools

from ..config import SimulatorConfig
from ..models import CanFrame, LinkState, LinkStatus, Sink
from .base import Transport

GEAR_RAW = {"P": 0, "R": 1, "N": 2, "D": 3}
OVERRIDABLE = {"steer_deg": float, "accel_pct": float, "brake_on": bool, "brake_pct": float,
               "gear": str, "parking_brake": bool, "speed_kph": float}
REQUIRED_MESSAGES = ("STEERING", "PEDALS", "TRANSMISSION", "ENGINE")
PERIODS = {"STEERING": 0.01, "PEDALS": 0.02, "TRANSMISSION": 0.1, "ENGINE": 0.02}


def demo_scenario(t: float) -> dict[str, Any]:
    """Giá trị vật lý theo thời gian (chu kỳ 60s)."""
    t = t % 60.0
    s: dict[str, Any] = {"steer_deg": 0.0, "accel_pct": 0.0, "brake_on": False, "brake_pct": 0.0,
                         "gear": "N", "parking_brake": True, "speed_kph": 0.0}
    if 5 <= t < 15:  # đánh lái qua lại ±450°
        s["steer_deg"] = 450.0 * math.sin(2 * math.pi * (t - 5) / 10.0)
    elif 15 <= t < 21:  # đạp/nhả phanh mỗi giây
        on = int(t - 15) % 2 == 0
        s["brake_on"], s["brake_pct"] = on, (45.0 if on else 0.0)
    elif 21 <= t < 30:  # nhấp ga
        s["accel_pct"] = max(0.0, 35.0 * math.sin(math.pi * (t - 21) / 1.5))
    elif 30 <= t < 35:  # giữ lái 90° sang phải
        s["steer_deg"] = -90.0
    elif 35 <= t < 41:  # giữ phanh, vào số D 3 giây (interlock phải báo gear_not_allowed:D)
        s["brake_on"], s["brake_pct"] = True, 60.0
        s["gear"] = "D" if 36 <= t < 39 else "N"
    elif t >= 45:  # rung nhẹ vô-lăng
        s["steer_deg"] = 8.0 * math.sin(2 * math.pi * t / 3.0)
    return s


class SimulatorTransport(Transport):
    kind = "simulator"

    def __init__(self, cfg: SimulatorConfig, dbc_path: Path):
        super().__init__()
        self.cfg = cfg
        self.db = cantools.database.load_file(str(dbc_path), strict=False)
        names = {m.name for m in self.db.messages}
        missing = [m for m in REQUIRED_MESSAGES if m not in names]
        if missing:
            raise ValueError(f"Simulator cần dbc/sim_vehicle.dbc (thiếu message {missing} trong {dbc_path.name})")
        self._lock = threading.Lock()
        self._overrides: dict[str, Any] = {}
        self._rng = random.Random(42)
        self._noise = [0x100 + 0x45 * i for i in range(cfg.noise_ids)]
        self._rpm = 780.0
        self._counter = 0
        self._prev_steer: tuple[float, float] | None = None
        self.stats = {"frames": 0, "scenario": cfg.scenario}

    # ------------------------------------------------------------------ control (từ WebSocket)

    def control(self, msg: dict[str, Any]) -> dict[str, Any]:
        cmd = msg.get("cmd")
        if cmd == "sim_reset":
            with self._lock:
                self._overrides.clear()
            return {"overrides": {}}
        if cmd == "sim_set":
            updates = {}
            for k, v in msg.items():
                if k in ("cmd", "id"):
                    continue
                if k not in OVERRIDABLE:
                    raise ValueError(f"sim_set: không hỗ trợ '{k}' (hỗ trợ: {sorted(OVERRIDABLE)})")
                if k == "gear":
                    v = str(v).upper()
                    if v not in GEAR_RAW:
                        raise ValueError("sim_set: gear phải là P/R/N/D")
                updates[k] = OVERRIDABLE[k](v)
            with self._lock:
                self._overrides.update(updates)
                return {"overrides": dict(self._overrides)}
        return super().control(msg)

    # ------------------------------------------------------------------ generation

    def _values(self, t: float, dt: float) -> dict[str, Any]:
        s = demo_scenario(t) if self.cfg.scenario == "demo" else demo_scenario(0)
        with self._lock:
            s.update(self._overrides)
        # vòng tua đáp ứng bàn đạp ga với độ trễ bậc 1 (tau = 0.3s)
        target = 780.0 + s["accel_pct"] * 45.0
        self._rpm += (target - self._rpm) * min(1.0, dt / 0.3)
        s["rpm"] = self._rpm + self._rng.uniform(-8, 8)
        now = time.monotonic()
        if self._prev_steer is not None and now > self._prev_steer[1]:
            s["steer_rate"] = (s["steer_deg"] - self._prev_steer[0]) / (now - self._prev_steer[1])
        else:
            s["steer_rate"] = 0.0
        self._prev_steer = (s["steer_deg"], now)
        return s

    def _encode(self, name: str, s: dict[str, Any]) -> CanFrame:
        if name == "STEERING":
            self._counter = (self._counter + 1) & 0xF
            data = {"STEER_ANGLE": max(-3276.0, min(3276.0, s["steer_deg"])),
                    "STEER_RATE": max(-32000, min(32000, int(s["steer_rate"]))), "STEER_COUNTER": self._counter}
        elif name == "PEDALS":
            data = {"ACCEL_PEDAL": max(0.0, min(100.0, s["accel_pct"])), "BRAKE_PRESSED": int(s["brake_on"]),
                    "BRAKE_PEDAL": max(0.0, min(100.0, s["brake_pct"]))}
        elif name == "TRANSMISSION":
            data = {"GEAR_LEVER": GEAR_RAW[s["gear"]], "PARKING_BRAKE": int(s["parking_brake"])}
        else:
            data = {"ENGINE_RPM": max(0.0, s["rpm"]), "VEHICLE_SPEED": max(0.0, s["speed_kph"]), "COOLANT_TEMP": 88}
        msg = self.db.get_message_by_name(name)
        return CanFrame(time.time(), msg.frame_id, bytes(msg.encode(data, strict=False)))

    def _noise_frame(self, arb_id: int) -> CanFrame:
        data = bytes([self._rng.randrange(256) if i % 3 == 0 else (arb_id >> i) & 0xFF for i in range(8)])
        return CanFrame(time.time(), arb_id, data)

    def _run(self, sink: Sink) -> None:
        sink(LinkStatus(LinkState.UP, f"simulator ({self.cfg.scenario})"))
        t0 = last = time.monotonic()
        due = {name: t0 for name in PERIODS}
        noise_due = t0
        while not self.stopping:
            now = time.monotonic()
            s = self._values(now - t0, now - last)
            last = now
            for name, period in PERIODS.items():
                if now >= due[name]:
                    due[name] = max(due[name] + period, now - period)
                    sink(self._encode(name, s))
                    self.stats["frames"] += 1
            if self._noise and now >= noise_due:
                noise_due = now + 0.1
                for arb in self._noise:
                    sink(self._noise_frame(arb))
                    self.stats["frames"] += 1
            next_due = min(min(due.values()), noise_due)
            wait = next_due - time.monotonic()
            if wait > 0 and self._stop.wait(wait):
                break
        sink(LinkStatus(LinkState.DOWN, "stopped"))
