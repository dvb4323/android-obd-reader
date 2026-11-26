"""Khóa an toàn: chỉ cho phép chạy thử thách khi xe NỔ MÁY, ĐỨNG YÊN, cần số ở N (xe số tự động — đề tài: "về số N").

Bản Kotlin chạy trên Android: android/core/src/main/kotlin/com/obdpi/core/Interlock.kt — logic phải giống hệt.

Nguyên tắc:
  * Thiếu dữ liệu = KHÔNG an toàn (fail-safe). UI phải dừng thử thách ngay khi interlock.ok = false.
  * Fail nhanh, phục hồi chậm: một điều kiện hỏng -> ok=false NGAY; chỉ ok=true trở lại khi mọi điều kiện đạt
    liên tục `recover_s` giây (lý do hiển thị: "settling"). Chống nhấp nháy dừng/chạy khi tín hiệu chập chờn.
  * Xe số tự động ở N không có chốt cơ khí như P -> xe có thể trôi trên dốc. Config xe thật nên bật
    `require_parking_brake` (sau khi đã đọc được phanh tay trên CAN).
"""

from __future__ import annotations

import time
from typing import Any, Callable

from .config import InterlockConfig


class SafetyInterlock:
    def __init__(self, cfg: InterlockConfig, clock: Callable[[], float] = time.monotonic):
        self.cfg = cfg
        self.allowed = {g.upper() for g in cfg.allowed_gears}
        self._clock = clock
        self._ok_since: float | None = None

    def evaluate(self, snap: dict[str, Any]) -> tuple[bool, list[str], list[str]]:
        c = self.cfg
        valid = snap.get("valid", {})
        reasons: list[str] = []
        warnings: list[str] = []

        if c.require_link and snap.get("link", {}).get("state") != "up":
            reasons.append("link_down")

        if c.require_gear:
            gear = snap.get("gear")
            if valid.get("gear") and gear not in (None, "UNKNOWN"):
                if gear not in self.allowed:
                    reasons.append(f"gear_not_allowed:{gear}")
            else:
                reasons.append("gear_unknown")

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

        if c.require_parking_brake:
            if not valid.get("parking_brake") or snap.get("parking_brake") is None:
                reasons.append("parking_brake_unknown")
            elif not snap["parking_brake"]:
                reasons.append("parking_brake_off")

        rpm = snap.get("rpm")
        if valid.get("rpm") and rpm is not None and rpm > c.warn_rpm:
            warnings.append("rpm_high")

        now = self._clock()
        if reasons:
            self._ok_since = None
            return False, reasons, warnings
        if self._ok_since is None:
            self._ok_since = now
        if now - self._ok_since < c.recover_s:
            return False, ["settling"], warnings
        return True, [], warnings

    def status(self) -> dict[str, Any]:
        return {
            "allowed_gears": sorted(self.allowed),
            "require_parking_brake": self.cfg.require_parking_brake,
            "max_speed_kph": self.cfg.max_speed_kph,
            "recover_s": self.cfg.recover_s,
        }
