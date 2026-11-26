"""Xe GIẢ LẬP số tự động: sinh CAN frame thật (encode bằng dbc/sim_vehicle.dbc) -> đi qua ĐÚNG pipeline như xe thật.

Teammate dùng để dev UI không cần xe/Pi/adapter:
    python main.py mock                      (PC)
    app Android "OBD Gateway", hồ sơ mock    (máy ảo / Raspberry Pi) — bản Kotlin SimulatorTransport.kt, cùng kịch bản

Kịch bản "demo" lặp mỗi 60 s (chi tiết ở demo_scenario): mở cửa -> ở P, đạp phanh chuyển sang N -> cài dây an toàn ->
đánh lái qua lại -> đạp phanh -> nhấp ga -> giữ lái -> giữ phanh vào số D (test interlock) -> về N ->
xi-nhan trái/phải/khẩn cấp -> nhả phanh tay -> rung lái.
Điều khiển trực tiếp qua WebSocket:
    {"cmd": "sim_set", "steer_deg": -90, "gear": "D", "turn_signal": "LEFT"}   # ghi đè giá trị
    {"cmd": "sim_reset"}                                                       # bỏ ghi đè, quay lại kịch bản
"""

from __future__ import annotations

import math
import random
import threading
import time
from pathlib import Path
from typing import Any, Callable

import cantools

from ..config import SimulatorConfig
from ..models import CanFrame, LinkState, LinkStatus, Sink
from .base import Transport

GEAR_RAW = {"P": 0, "R": 1, "N": 2, "D": 3}
TURN_VALUES = ("OFF", "LEFT", "RIGHT", "HAZARD")
REQUIRED_MESSAGES = ("STEERING", "PEDALS", "TRANSMISSION", "ENGINE", "BODY")
PERIODS = {"STEERING": 0.01, "PEDALS": 0.02, "TRANSMISSION": 0.1, "ENGINE": 0.02, "BODY": 0.05}
BLINK_PERIOD_S = 0.66  # đèn xi-nhan ~1,5 Hz: sáng nửa chu kỳ, tắt nửa chu kỳ (giống xe thật)

_TRUE = {"1", "true", "on", "yes"}
_FALSE = {"0", "false", "off", "no"}


def _as_bool(key: str, v: Any) -> bool:
    if isinstance(v, bool):
        return v
    if isinstance(v, (int, float)) and v in (0, 1):
        return bool(v)
    if isinstance(v, str) and v.strip().lower() in _TRUE | _FALSE:
        return v.strip().lower() in _TRUE
    raise ValueError(f"sim_set: '{key}' cần true/false, nhận {v!r}")


def _as_float(lo: float, hi: float) -> Callable[[str, Any], float]:
    def parse(key: str, v: Any) -> float:
        if isinstance(v, bool) or not isinstance(v, (int, float)):
            raise ValueError(f"sim_set: '{key}' cần một số, nhận {v!r}")
        f = float(v)
        if not math.isfinite(f) or not lo <= f <= hi:
            raise ValueError(f"sim_set: '{key}' phải trong [{lo:g}, {hi:g}], nhận {v!r}")
        return f

    return parse


def _as_enum(values: tuple[str, ...]) -> Callable[[str, Any], str]:
    def parse(key: str, v: Any) -> str:
        s = str(v).upper()
        if s not in values:
            raise ValueError(f"sim_set: '{key}' phải là một trong {'/'.join(values)}, nhận {v!r}")
        return s

    return parse


OVERRIDABLE: dict[str, Callable[[str, Any], Any]] = {
    "steer_deg": _as_float(-900.0, 900.0),
    "accel_pct": _as_float(0.0, 100.0),
    "brake_on": _as_bool,
    "brake_pct": _as_float(0.0, 100.0),
    "gear": _as_enum(tuple(GEAR_RAW)),
    "parking_brake": _as_bool,
    "speed_kph": _as_float(0.0, 250.0),
    "turn_signal": _as_enum(TURN_VALUES),
    "seatbelt_on": _as_bool,
    "door_open": _as_bool,
}


def demo_scenario(t: float) -> dict[str, Any]:
    """Giá trị vật lý theo thời gian (chu kỳ 60 s) — xe SỐ TỰ ĐỘNG, đúng thao tác thực tế:

    0–1,5 s cửa mở · 0–2,5 s ở P · đạp phanh 1,8–3 s rồi chuyển P->N · cài dây an toàn từ 3 s
    5–15 đánh lái ±450° · 15–21 đạp/nhả phanh · 21–30 nhấp ga · 30–35 giữ lái phải 90°
    35–41 giữ phanh, vào D 36–39 s (interlock: gear_not_allowed:D) rồi về N
    41–44 xi-nhan trái · 44–47 phải · 47–49 khẩn cấp · 49–50,5 nhả phanh tay · từ 50 s rung nhẹ vô-lăng
    """
    t = t % 60.0
    s: dict[str, Any] = {"steer_deg": 0.0, "accel_pct": 0.0, "brake_on": False, "brake_pct": 0.0,
                         "gear": "P" if t < 2.5 else "N", "parking_brake": not 49.0 <= t < 50.5, "speed_kph": 0.0,
                         "turn_signal": "OFF", "seatbelt_on": t >= 3.0, "door_open": t < 1.5}
    if 1.8 <= t < 3.0:  # số tự động: phải đạp phanh mới ra khỏi P
        s["brake_on"], s["brake_pct"] = True, 50.0
    if 5 <= t < 15:  # đánh lái qua lại ±450°
        s["steer_deg"] = 450.0 * math.sin(2 * math.pi * (t - 5) / 10.0)
    elif 15 <= t < 21:  # đạp/nhả phanh mỗi giây
        on = int(t - 15) % 2 == 0
        s["brake_on"], s["brake_pct"] = on, (45.0 if on else 0.0)
    elif 21 <= t < 30:  # nhấp ga
        s["accel_pct"] = max(0.0, 35.0 * math.sin(math.pi * (t - 21) / 1.5))
    elif 30 <= t < 35:  # giữ lái 90° sang phải
        s["steer_deg"] = -90.0
    elif 35 <= t < 41:  # giữ phanh, vào số D 3 giây (interlock phải báo gear_not_allowed:D), rồi về N
        s["brake_on"], s["brake_pct"] = True, 60.0
        s["gear"] = "D" if 36 <= t < 39 else "N"
    elif 41 <= t < 44:
        s["turn_signal"] = "LEFT"
    elif 44 <= t < 47:
        s["turn_signal"] = "RIGHT"
    elif 47 <= t < 49:
        s["turn_signal"] = "HAZARD"
    elif t >= 50:  # rung nhẹ vô-lăng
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
        self._t0 = time.monotonic()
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
                updates[k] = OVERRIDABLE[k](k, v)  # kiểm tra TẤT CẢ trước khi áp dụng: lỗi -> không đổi gì
            with self._lock:
                self._overrides.update(updates)
                return {"overrides": dict(self._overrides)}
        return super().control(msg)

    # ------------------------------------------------------------------ generation

    def _values(self, t: float, dt: float) -> dict[str, Any]:
        s = demo_scenario(t) if self.cfg.scenario == "demo" else demo_scenario(4.0)  # idle: đứng yên ở N, đã cài dây
        with self._lock:
            s.update(self._overrides)
        # vòng tua đáp ứng bàn đạp ga với độ trễ bậc 1 (tau = 0,3 s); vào D/R khi đứng yên -> tải hộp số làm tụt ~60 rpm
        target = 780.0 - (60.0 if s["gear"] in ("D", "R") else 0.0) + s["accel_pct"] * 45.0
        self._rpm += (target - self._rpm) * min(1.0, dt / 0.3)
        s["rpm"] = self._rpm + self._rng.uniform(-8, 8)
        # Tốc độ lái tính theo CÙNG mốc thời gian t của kịch bản (đo đồng hồ lần nữa sẽ lệch vài ms -> nhiễu lớn)
        if self._prev_steer is not None and t > self._prev_steer[1]:
            s["steer_rate"] = (s["steer_deg"] - self._prev_steer[0]) / (t - self._prev_steer[1])
        else:
            s["steer_rate"] = 0.0
        self._prev_steer = (s["steer_deg"], t)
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
        elif name == "BODY":
            turn = s["turn_signal"]
            lit = ((time.monotonic() - self._t0) % BLINK_PERIOD_S) < BLINK_PERIOD_S / 2  # đèn nhấp nháy
            data = {"TURN_LEFT_LAMP": int(lit and turn in ("LEFT", "HAZARD")),
                    "TURN_RIGHT_LAMP": int(lit and turn in ("RIGHT", "HAZARD")),
                    "SEATBELT_DRIVER": int(s["seatbelt_on"]), "DOOR_OPEN_ANY": int(s["door_open"])}
        else:
            data = {"ENGINE_RPM": max(0.0, min(16000.0, s["rpm"])),
                    "VEHICLE_SPEED": max(0.0, min(655.0, s["speed_kph"])), "COOLANT_TEMP": 88}
        msg = self.db.get_message_by_name(name)
        return CanFrame(time.time(), msg.frame_id, bytes(msg.encode(data, strict=False)))

    def _noise_frame(self, arb_id: int) -> CanFrame:
        data = bytes([self._rng.randrange(256) if i % 3 == 0 else (arb_id >> i) & 0xFF for i in range(8)])
        return CanFrame(time.time(), arb_id, data)

    def _run(self, sink: Sink) -> None:
        sink(LinkStatus(LinkState.UP, f"simulator ({self.cfg.scenario})"))
        t0 = last = self._t0 = time.monotonic()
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
