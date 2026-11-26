"""KHUNG chương trình tập lái — điểm khởi đầu cho teammate (thay phần in console bằng UI thật).

    Terminal 1:  python main.py mock                 # hoặc trên Pi: python main.py run -c config/vgate_icar_pro_2s.yaml
    Terminal 2:  python examples/trainer_console.py   # --url ws://<ip-pi>:8765

Thiết kế: mỗi thử thách là một state machine nhỏ `update(snapshot, dt) -> RUNNING|PASSED|FAILED`.
Runner chịu trách nhiệm an toàn: mất dữ liệu hoặc interlock.ok = false -> TẠM DỪNG ngay.
"""

from __future__ import annotations

import argparse
import sys
import time
from dataclasses import dataclass, field
from pathlib import Path

sys.path.insert(0, str(Path(__file__).resolve().parents[1] / "src"))  # chạy được khi chưa pip install

from obdpi.client import VehicleClient, VehicleSnapshot  # noqa: E402

RUNNING, PASSED, FAILED = "RUNNING", "PASSED", "FAILED"

REASON_TEXT = {
    "link_down": "Mất kết nối với xe",
    "gear_unknown": "Chưa đọc được vị trí cần số",
    "speed_unknown": "Chưa đọc được tốc độ",
    "vehicle_moving": "XE ĐANG CHẠY — dừng lại!",
    "rpm_unknown": "Chưa đọc được vòng tua",
    "engine_off": "Hãy nổ máy",
    "parking_brake_off": "Hãy kéo phanh tay",
    "parking_brake_unknown": "Chưa đọc được phanh tay",
    "settling": "Đang ổn định tín hiệu...",
}


def reason_text(code: str) -> str:
    if code.startswith("gear_not_allowed:"):
        return f"Đang ở số {code.split(':', 1)[1]} — hãy về số N"
    return REASON_TEXT.get(code, code)


@dataclass
class Challenge:
    name: str
    instruction: str
    timeout_s: float = 30.0
    elapsed: float = 0.0
    progress: float = 0.0

    def reset(self) -> None:
        self.elapsed = 0.0
        self.progress = 0.0

    def update(self, s: VehicleSnapshot, dt: float) -> str:
        self.elapsed += dt
        if self.elapsed > self.timeout_s:
            return FAILED
        return self.step(s, dt)

    def step(self, s: VehicleSnapshot, dt: float) -> str:  # ghi đè
        raise NotImplementedError


@dataclass
class SteerToAngle(Challenge):
    target_deg: float = 90.0
    tolerance_deg: float = 10.0
    hold_s: float = 2.0
    _held: float = field(default=0.0, repr=False)

    def reset(self) -> None:
        super().reset()
        self._held = 0.0

    def step(self, s: VehicleSnapshot, dt: float) -> str:
        if not s.is_valid("steer_deg"):
            return RUNNING
        if abs(s.steer_deg - self.target_deg) <= self.tolerance_deg:
            self._held += dt
        else:
            self._held = 0.0
        self.progress = min(1.0, self._held / self.hold_s)
        return PASSED if self._held >= self.hold_s else RUNNING


@dataclass
class HoldBrake(Challenge):
    hold_s: float = 3.0
    _held: float = field(default=0.0, repr=False)

    def reset(self) -> None:
        super().reset()
        self._held = 0.0

    def step(self, s: VehicleSnapshot, dt: float) -> str:
        self._held = self._held + dt if (s.is_valid("brake_on") and s.brake_on) else 0.0
        self.progress = min(1.0, self._held / self.hold_s)
        return PASSED if self._held >= self.hold_s else RUNNING


@dataclass
class SmoothThrottle(Challenge):
    target_pct: float = 20.0
    tolerance_pct: float = 5.0
    hold_s: float = 2.0
    max_rpm: float = 2500.0
    _held: float = field(default=0.0, repr=False)

    def reset(self) -> None:
        super().reset()
        self._held = 0.0

    def step(self, s: VehicleSnapshot, dt: float) -> str:
        if s.is_valid("rpm") and s.rpm and s.rpm > self.max_rpm:
            return FAILED  # đạp quá mạnh khi xe đứng ở N
        if s.is_valid("accel_pct") and abs(s.accel_pct - self.target_pct) <= self.tolerance_pct:
            self._held += dt
        else:
            self._held = 0.0
        self.progress = min(1.0, self._held / self.hold_s)
        return PASSED if self._held >= self.hold_s else RUNNING


@dataclass
class TurnSignal(Challenge):
    """Bật xi-nhan đúng hướng và giữ (turn_signal đã được lớp dưới lọc nhấp nháy: LEFT/RIGHT liên tục)."""

    direction: str = "LEFT"
    hold_s: float = 1.5
    _held: float = field(default=0.0, repr=False)

    def reset(self) -> None:
        super().reset()
        self._held = 0.0

    def step(self, s: VehicleSnapshot, dt: float) -> str:
        if not s.is_valid("turn_signal"):
            return RUNNING  # xe chưa map tín hiệu xi-nhan -> UI nên bỏ qua bài này
        if s.turn_signal not in ("OFF", self.direction):
            return FAILED  # bật nhầm hướng / bật khẩn cấp
        self._held = self._held + dt if s.turn_signal == self.direction else 0.0
        self.progress = min(1.0, self._held / self.hold_s)
        return PASSED if self._held >= self.hold_s else RUNNING


def fmt(v: float | None, spec: str = "6.1f") -> str:
    """Giá trị có thể là None (chưa map / chưa nhận) -> in '--' thay vì crash."""
    return "--" if v is None else format(v, spec)


def default_course() -> list[Challenge]:
    return [
        SteerToAngle("Đánh lái trái", "Xoay vô-lăng sang TRÁI 90° và giữ 2 giây", target_deg=90.0),
        SteerToAngle("Đánh lái phải", "Xoay vô-lăng sang PHẢI 90° và giữ 2 giây", target_deg=-90.0),
        SteerToAngle("Trả lái", "Đưa vô-lăng về thẳng (0°) và giữ 2 giây", target_deg=0.0, tolerance_deg=5.0),
        HoldBrake("Giữ phanh", "Đạp và giữ phanh 3 giây"),
        SmoothThrottle("Ga đều", "Đạp ga nhẹ ở mức 20% ±5% trong 2 giây (không quá 2500 rpm)"),
        TurnSignal("Xi-nhan trái", "Bật xi-nhan TRÁI và giữ 1,5 giây", direction="LEFT"),
    ]


def bar(p: float, width: int = 20) -> str:
    n = int(p * width)
    return "█" * n + "·" * (width - n)


def main() -> None:
    ap = argparse.ArgumentParser()
    ap.add_argument("--url", default="ws://localhost:8765")
    args = ap.parse_args()
    for stream in (sys.stdout, sys.stderr):
        try:
            stream.reconfigure(encoding="utf-8", errors="replace")  # type: ignore[union-attr]
        except (AttributeError, ValueError):
            pass

    client = VehicleClient(args.url).start()
    course = default_course()
    idx = 0
    course[idx].reset()
    last = time.monotonic()
    print(f"Kết nối {args.url} ... (Ctrl+C để thoát)")
    try:
        while idx < len(course):
            time.sleep(0.05)  # 20 Hz
            now = time.monotonic()
            dt, last = now - last, now
            for evt in client.events():
                if evt["name"] in ("gear_changed", "interlock_changed"):
                    print(f"\n[event] {evt['name']}: { {k: v for k, v in evt.items() if k in ('from', 'to', 'ok', 'reasons')} }")
            s = client.latest()
            ch = course[idx]
            if s is None:
                print("\r⏸  Không có dữ liệu từ xe (đang kết nối lại...)".ljust(100), end="", flush=True)
                continue
            if not s.interlock_ok:  # AN TOÀN: tạm dừng, không tính giờ
                msg = "; ".join(reason_text(r) for r in s.interlock_reasons)
                print(f"\r⛔ TẠM DỪNG: {msg}".ljust(100), end="", flush=True)
                continue
            result = ch.update(s, dt)
            warn = " ⚠ vòng tua cao!" if "rpm_high" in s.interlock_warnings else ""
            print(f"\r[{idx + 1}/{len(course)}] {ch.instruction} |{bar(ch.progress)}| "
                  f"lái={fmt(s.steer_deg)}° ga={fmt(s.accel_pct, '4.1f')}% phanh={'ON ' if s.brake_on else 'off'} "
                  f"số={s.gear} xi-nhan={s.turn_signal}{warn}".ljust(150), end="", flush=True)
            if result != RUNNING:
                print(f"\n=> {ch.name}: {'ĐẠT ✅' if result == PASSED else 'CHƯA ĐẠT ❌'} ({ch.elapsed:.1f}s)")
                idx += 1
                if idx < len(course):
                    course[idx].reset()
        print("\nHoàn thành bài tập!")
    except KeyboardInterrupt:
        pass
    finally:
        client.stop()


if __name__ == "__main__":
    main()
