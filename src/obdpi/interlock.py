"""Khóa an toàn: chỉ cho phép chạy thử thách khi xe nổ máy, đứng yên, cần số ở N (hoặc P).

Nguyên tắc: thiếu dữ liệu = KHÔNG an toàn (fail-safe). UI phải dừng thử thách ngay khi interlock.ok = false.
"""

from __future__ import annotations

from typing import Any

from .config import InterlockConfig


class SafetyInterlock:
    def __init__(self, cfg: InterlockConfig):
        self.cfg = cfg
        self.allowed = {g.upper() for g in cfg.allowed_gears}

    def evaluate(self, snap: dict[str, Any]) -> tuple[bool, list[str], list[str]]:
        c = self.cfg
        valid = snap.get("valid", {})
        reasons: list[str] = []
        warnings: list[str] = []

        if c.require_link and snap.get("link", {}).get("state") != "up":
            reasons.append("link_down")

        if c.require_gear:
            gear = snap.get("gear")
            if not valid.get("gear") or gear in (None, "UNKNOWN"):
                reasons.append("gear_unknown")
            elif gear not in self.allowed:
                reasons.append(f"gear_not_allowed:{gear}")

        if c.require_speed:
            if not valid.get("speed_kph") or snap.get("speed_kph") is None:
                reasons.append("speed_unknown")
            elif snap["speed_kph"] > c.max_speed_kph:
                reasons.append("vehicle_moving")

        if c.require_engine_running:
            running = snap.get("engine_running")
            if running is None:
                reasons.append("rpm_unknown")
            elif not running:
                reasons.append("engine_off")

        rpm = snap.get("rpm")
        if valid.get("rpm") and rpm is not None and rpm > c.warn_rpm:
            warnings.append("rpm_high")

        return not reasons, reasons, warnings
