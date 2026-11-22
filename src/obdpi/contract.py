"""Hợp đồng dữ liệu v1 giữa vehicle-gateway (lớp dưới) và driving-trainer UI (teammate).

Đây là NGUỒN SỰ THẬT DUY NHẤT về tên, kiểu, đơn vị, quy ước dấu của tín hiệu.
Đổi gì ở đây phải cập nhật docs/CONTRACT.md và tăng CONTRACT_VERSION nếu phá vỡ tương thích.
"""

from __future__ import annotations

from dataclasses import dataclass
from typing import Any


@dataclass(frozen=True)
class SignalSpec:
    name: str
    type: str  # "float" | "bool" | "str"
    unit: str
    desc: str


CORE_SIGNALS: tuple[SignalSpec, ...] = (
    SignalSpec("steer_deg", "float", "deg", "Góc vô-lăng. DƯƠNG = đánh lái sang TRÁI (ngược chiều kim đồng hồ, ISO 8855). 0 = thẳng."),
    SignalSpec("steer_rate_dps", "float", "deg/s", "Tốc độ đánh lái (từ CAN nếu có, nếu không thì tự tính từ steer_deg)."),
    SignalSpec("accel_pct", "float", "%", "Bàn đạp ga 0..100 (0 = nhả hoàn toàn)."),
    SignalSpec("brake_on", "bool", "", "Công tắc phanh (đạp phanh = true)."),
    SignalSpec("brake_pct", "float", "%", "Mức đạp phanh 0..100 hoặc áp suất quy đổi; null nếu xe không cung cấp."),
    SignalSpec("gear", "str", "", "Vị trí cần số: P | R | N | D | S | L | M | UNKNOWN."),
    SignalSpec("rpm", "float", "rpm", "Vòng tua động cơ."),
    SignalSpec("speed_kph", "float", "km/h", "Tốc độ xe."),
    SignalSpec("parking_brake", "bool", "", "Phanh tay (nếu đọc được)."),
)

EXTRA_SIGNALS: tuple[SignalSpec, ...] = (
    SignalSpec("coolant_c", "float", "°C", "Nhiệt độ nước làm mát."),
    SignalSpec("intake_c", "float", "°C", "Nhiệt độ khí nạp."),
    SignalSpec("throttle_pct", "float", "%", "Vị trí bướm ga."),
    SignalSpec("battery_v", "float", "V", "Điện áp module điều khiển."),
    SignalSpec("engine_load_pct", "float", "%", "Tải động cơ."),
    SignalSpec("accel_pedal_d_pct", "float", "%", "PID 0x49 raw."),
    SignalSpec("accel_pedal_e_pct", "float", "%", "PID 0x4A raw."),
    SignalSpec("accel_rel_pct", "float", "%", "PID 0x5A."),
)

SPECS: dict[str, SignalSpec] = {s.name: s for s in CORE_SIGNALS + EXTRA_SIGNALS}
CORE_NAMES: tuple[str, ...] = tuple(s.name for s in CORE_SIGNALS)
GEAR_VALUES = ("P", "R", "N", "D", "S", "L", "M", "UNKNOWN")

EVENT_NAMES = (
    "gear_changed",  # {"from": "N", "to": "D"}
    "brake_pressed",
    "brake_released",
    "interlock_changed",  # {"ok": bool, "reasons": [...]}
    "link_changed",  # {"state": "up|no_data|connecting|down", "detail": "..."}
    "vehicle_info",  # {"vehicle": {...}}
)

INTERLOCK_REASONS = (
    "link_down",  # adapter mất kết nối / bus im lặng
    "gear_unknown",  # chưa đọc được cần số (chưa reverse-engineer xong, hoặc dữ liệu cũ)
    "gear_not_allowed:<G>",  # cần số không nằm trong allowed_gears (mặc định N, P)
    "speed_unknown",
    "vehicle_moving",
    "rpm_unknown",
    "engine_off",
)


def coerce(name: str, value: Any) -> Any:
    """Ép kiểu theo hợp đồng. Tín hiệu lạ (ví dụ UDS tuỳ biến) giữ nguyên giá trị."""
    if value is None:
        return None
    spec = SPECS.get(name)
    if spec is None:
        return round(value, 3) if isinstance(value, float) else value
    if spec.type == "bool":
        if isinstance(value, str):
            return value.strip().lower() in ("1", "true", "on", "yes")
        return bool(round(float(value)))
    if spec.type == "str":
        s = str(value).upper()
        if name == "gear" and s not in GEAR_VALUES:
            return "UNKNOWN"
        return s
    return round(float(value), 3)
