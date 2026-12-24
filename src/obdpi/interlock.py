"""Khóa an toàn: chỉ cho phép chạy thử thách khi xe NỔ MÁY, ĐỨNG YÊN, cần số ở N (xe số tự động — đề tài: "về số N").

Bản Kotlin chạy trên Android: android/core/src/main/kotlin/com/obdpi/core/Interlock.kt — logic phải giống hệt.

Nguyên tắc:
  * Thiếu dữ liệu = KHÔNG an toàn (fail-safe). UI phải dừng thử thách ngay khi interlock.ok = false.
  * Fail nhanh, phục hồi chậm: một điều kiện hỏng -> ok=false NGAY; chỉ ok=true trở lại khi mọi điều kiện đạt
    liên tục `recover_s` giây (lý do hiển thị: "settling"). Chống nhấp nháy dừng/chạy khi tín hiệu chập chờn.
  * Xe số tự động ở N không có chốt cơ khí như P -> xe có thể trôi trên dốc. Config xe thật nên bật
    `require_parking_brake` (sau khi đã đọc được phanh tay trên CAN).
  * Xác nhận tay (`manual_confirm_vehicles`): xe không báo N / phanh tay thì NGƯỜI HƯỚNG DẪN xác nhận từng mục. Chỉ nhận
    và chỉ giữ khi xe tự chứng minh được phần còn lại: có kết nối, nổ máy, đứng yên, không ở D/R (`in_drive`). Mất một
    điều kiện, hoặc quá `manual_confirm_s` -> hủy NGAY, phải xác nhận lại. Không bao giờ ghi đè dữ liệu xe có báo.
"""

from __future__ import annotations

import logging
import math
import time
from typing import Any, Callable

from .config import InterlockConfig

log = logging.getLogger(__name__)

MANUAL_ITEMS = ("gear", "parking_brake")


class SafetyInterlock:
    def __init__(self, cfg: InterlockConfig, clock: Callable[[], float] = time.monotonic,
                 vehicle_id: str = ""):
        self.cfg = cfg
        self.allowed = {g.upper() for g in cfg.allowed_gears}
        self._clock = clock
        self._ok_since: float | None = None
        self._manual_enabled = vehicle_id in cfg.manual_confirm_vehicles
        self._confirmable: list[str] = []
        self._confirmed: dict[str, float] = {}

    def _update_manual(self, snap: dict[str, Any], unknown: list[str], in_drive: bool | None, now: float) -> None:
        """Không phụ thuộc các cờ require_*: xác nhận tay luôn cần đủ bằng chứng tự động."""
        valid = snap.get("valid", {})
        speed = snap.get("speed_kph")
        at_rest = (snap.get("link", {}).get("state") == "up" and snap.get("engine_running") is True
                   and bool(valid.get("speed_kph")) and speed is not None and speed <= self.cfg.max_speed_kph
                   and in_drive is False)
        self._confirmable = unknown if self._manual_enabled and at_rest else []
        for item, at in list(self._confirmed.items()):
            if item not in self._confirmable or now - at >= self.cfg.manual_confirm_s:
                del self._confirmed[item]
                log.info("Hủy xác nhận tay %s: %s", item,
                         "hết hạn" if item in self._confirmable else "điều kiện xe đã thay đổi")

    def confirm(self, item: Any, on: Any = True) -> dict[str, Any]:
        """Người hướng dẫn xác nhận (on=True) hoặc rút lại (on=False) một mục. Xét theo lần evaluate() gần nhất."""
        if item not in MANUAL_ITEMS or not isinstance(on, bool):
            raise ValueError(f"confirm_manual cần item trong {list(MANUAL_ITEMS)} và on = true/false")
        if not on:
            if self._confirmed.pop(item, None) is not None:
                log.info("Rút xác nhận tay %s", item)
        elif item not in self._confirmable:
            raise ValueError(f"Chưa xác nhận tay được {item}: xe phải thuộc danh sách cho phép, không tự báo mục này, "
                             "đang nổ máy, đứng yên và không ở D/R")
        else:
            self._confirmed[item] = self._clock()
            log.info("Người hướng dẫn xác nhận %s", item)
        return self.manual()

    def manual(self) -> dict[str, Any]:
        """`interlock.manual` trong bản tin state."""
        now = self._clock()
        left = [self.cfg.manual_confirm_s - (now - at) for at in self._confirmed.values()]
        return {
            "can_confirm": list(self._confirmable),
            "confirmed": [i for i in MANUAL_ITEMS if i in self._confirmed],
            "expires_in_s": max(0, math.ceil(min(left))) if left else None,
        }

    def evaluate(self, snap: dict[str, Any]) -> tuple[bool, list[str], list[str]]:
        c = self.cfg
        valid = snap.get("valid", {})
        reasons: list[str] = []
        warnings: list[str] = []
        now = self._clock()

        gear = snap.get("gear")
        gear_known = bool(valid.get("gear")) and gear not in (None, "UNKNOWN")
        parking_known = bool(valid.get("parking_brake")) and snap.get("parking_brake") is not None
        in_drive = snap.get("extra", {}).get("in_drive") if snap.get("extra_valid", {}).get("in_drive") else None
        unknown = [item for item, missing in (("gear", c.require_gear and not gear_known),
                                              ("parking_brake", c.require_parking_brake and not parking_known)) if missing]
        self._update_manual(snap, unknown, in_drive, now)

        if c.require_link and snap.get("link", {}).get("state") != "up":
            reasons.append("link_down")

        if c.require_gear:
            if gear_known:
                if gear not in self.allowed:
                    reasons.append(f"gear_not_allowed:{gear}")
            elif in_drive is True:
                reasons.append("gear_not_allowed:D/R")
            elif "gear" not in self._confirmed:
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
            if not parking_known:
                if "parking_brake" not in self._confirmed:
                    reasons.append("parking_brake_unknown")
            elif not snap["parking_brake"]:
                reasons.append("parking_brake_off")

        rpm = snap.get("rpm")
        if valid.get("rpm") and rpm is not None and rpm > c.warn_rpm:
            warnings.append("rpm_high")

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
