"""Bảng PID Mode 01.

Port từ các command của `pires/obd-java-api` mà app Android đang dùng
(xem smart-obd-android/.../ObdJavaApiDataSource.kt):

    SpeedCommand                     -> 0x0D
    RPMCommand                       -> 0x0C
    EngineCoolantTemperatureCommand  -> 0x05
    AirIntakeTemperatureCommand      -> 0x0F
    ThrottlePositionCommand          -> 0x11
    ModuleVoltageCommand             -> 0x42

Bổ sung cho bài toán tập lái: 0x49 (bàn đạp ga D), 0x5A (bàn đạp ga tương đối), 0x04 (tải động cơ).
Khác bản Android: trả về số (float) thay vì chuỗi có đơn vị, để tầng trên tự format.
"""

from __future__ import annotations

from dataclasses import dataclass
from typing import Callable


@dataclass(frozen=True)
class PidDef:
    pid: int
    signal: str  # tên tín hiệu chuẩn
    unit: str
    nbytes: int
    decode: Callable[[bytes], float]
    desc: str


def _pct(d: bytes) -> float:
    return round(d[0] * 100.0 / 255.0, 2)


PIDS: dict[int, PidDef] = {
    p.pid: p
    for p in [
        PidDef(0x04, "engine_load_pct", "%", 1, _pct, "Calculated engine load"),
        PidDef(0x05, "coolant_c", "°C", 1, lambda d: d[0] - 40, "Engine coolant temperature"),
        PidDef(0x0C, "rpm", "rpm", 2, lambda d: ((d[0] << 8) | d[1]) / 4.0, "Engine RPM"),
        PidDef(0x0D, "speed_kph", "km/h", 1, lambda d: float(d[0]), "Vehicle speed"),
        PidDef(0x0F, "intake_c", "°C", 1, lambda d: d[0] - 40, "Intake air temperature"),
        PidDef(0x11, "throttle_pct", "%", 1, _pct, "Absolute throttle position"),
        PidDef(0x42, "battery_v", "V", 2, lambda d: ((d[0] << 8) | d[1]) / 1000.0, "Control module voltage"),
        PidDef(0x49, "accel_pedal_d_pct", "%", 1, _pct, "Accelerator pedal position D (raw, ~15% khi nhả)"),
        PidDef(0x4A, "accel_pedal_e_pct", "%", 1, _pct, "Accelerator pedal position E (raw)"),
        PidDef(0x5A, "accel_rel_pct", "%", 1, _pct, "Relative accelerator pedal position"),
    ]
}

# PID đáng quan tâm cho bài toán tập lái — probe sẽ báo xe có hỗ trợ hay không.
INTERESTING_PIDS = {
    0x0C: "rpm",
    0x0D: "speed",
    0x11: "throttle",
    0x49: "accel pedal D",
    0x4A: "accel pedal E",
    0x5A: "relative accel pedal",
    0xA4: "transmission actual gear (hiếm xe hỗ trợ)",
}


def decode_pid_response(pid: int, payload: bytes) -> float:
    """payload là toàn bộ dữ liệu ECU trả về, bắt đầu bằng 0x41 <pid> ..."""
    if len(payload) < 2 or payload[0] != 0x41 or payload[1] != pid:
        raise ValueError(f"Phản hồi không khớp PID {pid:02X}: {payload.hex()}")
    d = PIDS[pid]
    data = payload[2:]
    if len(data) < d.nbytes:
        raise ValueError(f"PID {pid:02X} cần {d.nbytes} byte, nhận {len(data)}")
    return d.decode(data)


def decode_supported_pids(base: int, payload: bytes) -> set[int]:
    """Giải mã bitmap PID hỗ trợ (0100, 0120, 0140, ...).

    payload: 41 <base> A B C D. Bit 7 của A = PID base+1, ..., bit 0 của D = PID base+0x20.
    """
    if len(payload) < 6 or payload[0] != 0x41 or payload[1] != base:
        raise ValueError(f"Bitmap PID {base:02X} không hợp lệ: {payload.hex()}")
    bits = int.from_bytes(payload[2:6], "big")
    return {base + i + 1 for i in range(32) if bits & (1 << (31 - i))}


def rescale(value: float, calib: list[float] | None) -> float:
    """Quy giá trị raw về 0..100 theo [raw_at_0, raw_at_100] (dùng cho PID 0x49: nhả ~15%, đạp hết ~80%)."""
    if not calib:
        return value
    lo, hi = calib
    if hi == lo:
        return value
    return round(max(0.0, min(100.0, (value - lo) * 100.0 / (hi - lo))), 2)
