"""ELM327 giả lập CÓ ĐỘ TRỄ + khoá điện bật/tắt được (bản Kotlin: LatencyElm.kt).

FakeElm trả lời tức thì và xe luôn nổ máy, nên không lộ các lỗi chỉ có trên xe thật: ELM đang SEARCHING khi khoá điện
chưa bật, câu trả lời tới SAU khi driver đã hết giờ chờ, tín hiệu cũ đi khi ECU im lặng. Ở đây:
  - mỗi lệnh AT mất `at_s`, mỗi request OBD mất `obd_s` (thật ~20-50 ms qua Bluetooth);
  - khoá điện tắt: protocol tự dò -> "SEARCHING..." trong `search_s` rồi UNABLE TO CONNECT; protocol cố định -> NO DATA;
  - ký tự bất kỳ gửi tới lúc ELM đang bận sẽ cắt lệnh đang chạy ("STOPPED"), phần còn lại được đọc như lệnh mới.
"""

from __future__ import annotations

import time
from collections import deque

from fake_elm import DEFAULT_RESPONSES
from obdpi.elm.link import ByteLink, LinkError


class Car:
    """Trạng thái xe, sống qua các lần kết nối lại. `frames`: CAN ID -> (chu kỳ s, 16 ký tự hex)."""

    def __init__(self, ignition: bool = True, responses: dict[str, list[str]] | None = None,
                 frames: dict[int, tuple[float, str]] | None = None):
        self.ignition = ignition
        self.responses = {**DEFAULT_RESPONSES, **(responses or {})}
        self.frames = frames or {}
        self.opens = 0


class LatencyElm(ByteLink):
    def __init__(self, car: Car, at_s: float = 0.01, obd_s: float = 0.02, search_s: float = 0.4):
        self.car, self.at_s, self.obd_s, self.search_s = car, at_s, obd_s, search_s
        self.sent: list[str] = []
        self._out: deque[tuple[float, bytes]] = deque()
        self._in = b""
        self._busy_until = 0.0  # chỉ request OBD mới bị ký tự lạ cắt ngang
        self._mon_from: float | None = None
        self._echo = True
        self._open = False
        self._proto = "0"
        self._auto = True

    def open(self) -> None:
        self._open = True
        self.car.opens += 1

    def close(self) -> None:
        self._open = False

    def describe(self) -> str:
        return "fake://latency"

    def _emit(self, delay: float, text: str) -> None:
        at = max(time.monotonic() + delay, self._out[-1][0] if self._out else 0.0)
        self._out.append((at, text.encode()))

    def write(self, data: bytes) -> None:
        if not self._open:
            raise LinkError("fake: chưa mở")
        now = time.monotonic()
        if self._mon_from is not None:
            self._pump(now)
            self._mon_from = None
            self._emit(self.at_s, "STOPPED\r\r>")
            return
        if now < self._busy_until:
            self._busy_until = 0.0
            self._out.clear()
            self._emit(self.at_s, "STOPPED\r\r>")
            data = data[1:]
        self._in += data
        while b"\r" in self._in:
            line, _, self._in = self._in.partition(b"\r")
            self._handle(line.decode("ascii").replace(" ", "").upper())

    def _handle(self, cmd: str) -> None:
        self.sent.append(cmd)
        delay, lines = self.at_s, ["OK"]
        if cmd == "ATZ":
            self._echo, self._proto, self._auto, lines = True, "0", True, ["", "ELM327 v2.3"]
        elif cmd == "ATI":
            lines = ["ELM327 v2.3"]
        elif cmd.startswith("ATSP"):
            self._proto, self._auto = cmd[4:], cmd[4:] == "0"
        elif cmd == "ATDPN":
            lines = [("A" if self._auto else "") + self._proto]
        elif cmd == "ATDP":
            lines = ["AUTO" if self._proto == "0" else "ISO 15765-4 (CAN 11/500)"]
        elif cmd == "ATRV":
            lines = ["12.6V"]
        elif cmd.startswith("ST"):
            lines = ["?"]
        elif cmd == "ATMA":
            self._mon_from = time.monotonic() + self.at_s
            return
        elif not cmd.startswith("AT"):
            delay, lines = self._obd(cmd)
            self._busy_until = time.monotonic() + delay
        self._emit(delay, "\r".join(([cmd] if self._echo else []) + lines) + "\r\r>")
        if cmd == "ATE0":
            self._echo = False

    def _obd(self, cmd: str) -> tuple[float, list[str]]:
        if not self.car.ignition:
            if self._auto:  # đang tự dò: mất ECU thì ELM dò lại từ đầu
                return self.search_s, ["SEARCHING...", "UNABLE TO CONNECT"]
            return 0.05, ["NO DATA"]
        if self._proto == "0":
            self._proto = "6"
        key = cmd if len(cmd) % 2 == 0 else cmd[:-1]  # bỏ số "response count"
        return self.obd_s, self.car.responses.get(key, ["NO DATA"])

    def _pump(self, now: float) -> None:
        start = self._mon_from
        if start is None or now <= start:
            return
        self._mon_from = now
        if not self.car.ignition:
            return
        for can_id, (period, data) in self.car.frames.items():
            for _ in range(int(now / period) - int(start / period)):
                self._emit(0.0, f"{can_id:03X}{data}\r")

    def read(self, timeout: float) -> bytes:
        end = time.monotonic() + timeout
        while True:
            if not self._open:
                raise LinkError("fake: đã đóng")
            now = time.monotonic()
            self._pump(now)
            out = b""
            while self._out and self._out[0][0] <= now:
                out += self._out.popleft()[1]
            if out or now >= end:
                return out
            time.sleep(0.001)
