"""Hợp đồng dữ liệu v1 giữa vehicle-gateway (lớp dưới) và driving-trainer UI (teammate).

Đây là NGUỒN SỰ THẬT về tên, kiểu, đơn vị, quy ước dấu của tín hiệu. Bản Kotlin chạy trên Android
(android/core/.../Contract.kt) PHẢI giống hệt: cả hai được test đối chiếu với docs/contract_v1.json
(tests/test_contract_sync.py và ContractSyncTest.kt).
Đổi gì ở đây phải cập nhật docs/CONTRACT.md và tăng CONTRACT_VERSION nếu phá vỡ tương thích.
"""

from __future__ import annotations

import math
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
    SignalSpec("gear", "str", "", "Vị trí cần số (xe số tự động): P | R | N | D | S | L | M | UNKNOWN."),
    SignalSpec("rpm", "float", "rpm", "Vòng tua động cơ."),
    SignalSpec("speed_kph", "float", "km/h", "Tốc độ xe."),
    SignalSpec("parking_brake", "bool", "", "Phanh tay (true = đang kéo)."),
    # --- bổ sung 2026-11-26 (tương thích ngược: chỉ thêm key) — thao tác của bài thi sát hạch khi xe đứng yên ---
    SignalSpec("turn_signal", "str", "", "Xi-nhan: OFF | LEFT | RIGHT | HAZARD | UNKNOWN (đã lọc nhấp nháy)."),
    SignalSpec("seatbelt_on", "bool", "", "Dây an toàn ghế lái đã cài (true = đã cài)."),
    SignalSpec("door_open", "bool", "", "Có cửa đang mở."),
)

EXTRA_SIGNALS: tuple[SignalSpec, ...] = (
    SignalSpec("turn_left", "bool", "", "Đèn/công tắc xi-nhan trái (đầu vào để suy ra turn_signal)."),
    SignalSpec("turn_right", "bool", "", "Đèn/công tắc xi-nhan phải (đầu vào để suy ra turn_signal)."),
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
TURN_VALUES = ("OFF", "LEFT", "RIGHT", "HAZARD", "UNKNOWN")
ENUM_VALUES: dict[str, tuple[str, ...]] = {"gear": GEAR_VALUES, "turn_signal": TURN_VALUES}

EVENT_NAMES = (
    "gear_changed",  # {"from": "N", "to": "D"}
    "brake_pressed",
    "brake_released",
    "interlock_changed",  # {"ok": bool, "reasons": [...]}
    "link_changed",  # {"state": "up|no_data|connecting|down", "detail": "..."}
    "vehicle_info",  # {"vehicle": {...}}
    "turn_signal_changed",  # {"from": "OFF", "to": "LEFT"}
    "parking_brake_changed",  # {"to": true}
    "seatbelt_changed",  # {"to": true}
    "door_changed",  # {"to": false}
)

INTERLOCK_REASONS = (
    "link_down",  # adapter mất kết nối / bus im lặng
    "gear_unknown",  # chưa đọc được cần số (chưa reverse-engineer xong hoặc dữ liệu cũ)
    "gear_not_allowed:<G>",  # cần số không nằm trong interlock.allowed_gears (mặc định chỉ N — theo đề tài);
    # "D/R" = xe chỉ báo đang vào số, không rõ số nào
    "speed_unknown",
    "vehicle_moving",
    "rpm_unknown",
    "engine_off",
    "parking_brake_unknown",  # chỉ khi interlock.require_parking_brake = true
    "parking_brake_off",
    "settling",  # mọi điều kiện vừa đạt, đang chờ ổn định interlock.recover_s giây (chống nhấp nháy)
)

INTERLOCK_WARNINGS = ("rpm_high",)  # vòng tua > interlock.warn_rpm

COMMANDS = ("ping", "get_status", "get_vehicle_info", "mark", "confirm_manual", "sim_set", "sim_reset")


def coerce(name: str, value: Any) -> Any:
    """Ép kiểu theo hợp đồng. Tín hiệu lạ (ví dụ UDS tuỳ biến) giữ nguyên giá trị."""
    if value is None:
        return None
    spec = SPECS.get(name)
    if spec is None:
        if isinstance(value, float):
            return round(value, 3) if math.isfinite(value) else None
        return value
    if spec.type == "bool":
        if isinstance(value, str):
            return value.strip().lower() in ("1", "true", "on", "yes")
        f = float(value)
        return bool(round(f)) if math.isfinite(f) else None
    if spec.type == "str":
        s = str(value).upper()
        allowed = ENUM_VALUES.get(name)
        if allowed is not None and s not in allowed:
            return "UNKNOWN"
        return s
    f = float(value)
    return round(f, 3) if math.isfinite(f) else None  # NaN/Infinity không biểu diễn được trong JSON


STATE_KEYS = ("v", "type", "seq", "ts", *CORE_NAMES, "engine_running", "valid", "extra", "extra_valid", "link",
              "interlock")
HELLO_KEYS = ("v", "type", "server", "version", "platform", "rate_hz", "signals", "events", "link", "vehicle", "ts")


def contract_dict() -> dict[str, Any]:
    """Hợp đồng dạng máy đọc được -> docs/contract_v1.json (bản Kotlin test đối chiếu với file này)."""
    from . import CONTRACT_VERSION

    def specs(items: tuple[SignalSpec, ...]) -> list[dict[str, str]]:
        return [{"name": s.name, "type": s.type, "unit": s.unit} for s in items]

    return {
        "version": CONTRACT_VERSION,
        "core_signals": specs(CORE_SIGNALS),
        "extra_signals": specs(EXTRA_SIGNALS),
        "gear_values": list(GEAR_VALUES),
        "turn_values": list(TURN_VALUES),
        "events": list(EVENT_NAMES),
        "interlock_reasons": list(INTERLOCK_REASONS),
        "interlock_warnings": list(INTERLOCK_WARNINGS),
        "commands": list(COMMANDS),
        "state_keys": list(STATE_KEYS),
        "hello_keys": list(HELLO_KEYS),
    }


if __name__ == "__main__":  # python -m obdpi.contract > docs/contract_v1.json
    import json
    import sys

    sys.stdout.reconfigure(encoding="utf-8", newline="\n")  # type: ignore[attr-defined]
    print(json.dumps(contract_dict(), ensure_ascii=False, indent=2))
