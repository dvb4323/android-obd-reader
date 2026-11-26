"""ELM327 giả lập ở mức byte — đủ hành vi để test driver mà không cần adapter thật.

Định dạng giống ELM327 v2.3 với ATE0 ATL0 ATS0 ATH1: mỗi dòng "<ID><PCI><data>", kết thúc bằng "\r\r>".
"""

from __future__ import annotations

import time

from obdpi.elm.link import ByteLink, LinkError


def _single(ecu: str, *data: int) -> str:
    return ecu + bytes([len(data), *data]).hex().upper()


def _bitmap(base: int, pids: tuple[int, ...]) -> str:
    bits = sum(1 << (31 - (p - base - 1)) for p in pids)
    return _single("7E8", 0x41, base, *bits.to_bytes(4, "big"))


def _vin_frames(vin: bytes) -> list[str]:
    payload = bytes([0x49, 0x02, 0x01]) + vin  # 20 byte -> First Frame + 2 Consecutive
    first = bytes([0x10, len(payload)]) + payload[:6]
    c1 = bytes([0x21]) + payload[6:13]
    c2 = bytes([0x22]) + payload[13:20]
    return ["7E8" + x.hex().upper() for x in (first, c1, c2)]


TEST_VIN = "KNADE1234P1234567"

DEFAULT_RESPONSES: dict[str, list[str]] = {
    "0100": [_bitmap(0x00, (0x04, 0x05, 0x0C, 0x0D, 0x0F, 0x11, 0x20))],
    "0120": [_bitmap(0x20, (0x40,))],
    "0140": [_bitmap(0x40, (0x42, 0x5A))],
    "010C": [_single("7E8", 0x41, 0x0C, 0x1A, 0xF8)],  # 0x1AF8/4 = 1726 rpm
    "010D": [_single("7E8", 0x41, 0x0D, 0x00)],  # 0 km/h
    "0105": [_single("7E8", 0x41, 0x05, 0x82)],  # 90 °C
    "0111": [_single("7E8", 0x41, 0x11, 0x33)],  # 20 %
    "015A": [_single("7E8", 0x41, 0x5A, 0x40)],  # 25.1 %
    "0142": [_single("7E8", 0x41, 0x42, 0x30, 0x70)],  # 12.4 V
    "0902": _vin_frames(TEST_VIN.encode()),
    "03": [_single("7E8", 0x43, 0x02, 0x01, 0x33, 0x01, 0x00)],  # P0133, P0100
    "22F010": [_single("7E8", 0x62, 0xF0, 0x10, 0xFF, 0x4C)],  # signed 0xFF4C = -180
    "22F011": [_single("7E8", 0x7F, 0x22, 0x31)],  # negative response: requestOutOfRange
}

# frame monitor (CAF0): <ID 3 hex><data 16 hex> -> 19 ký tự (lẻ = ID 11-bit)
DEFAULT_MONITOR = [
    "0C0" + "7CFC0A0000000003",  # STEERING: -90.0 deg, rate 10, counter 3
    "1A0" + "4B01000000000000",  # PEDALS: accel 30 %, brake pressed
    "2B0" + "0201000000000000",  # TRANSMISSION: N, parking brake
    "3C0" + "F80C000000000000",  # ENGINE: 0x0CF8*0.25 = 830 rpm
]


class FakeElm(ByteLink):
    def __init__(
        self,
        responses: dict[str, list[str]] | None = None,
        monitor_frames: list[str] | None = None,
        buffer_full_every: int | None = None,
        st: bool = False,
        fail_open: bool = False,
        dpn: str = "A6",
    ):
        self.responses = {**DEFAULT_RESPONSES, **(responses or {})}
        self.monitor_frames = list(DEFAULT_MONITOR) if monitor_frames is None else monitor_frames
        self.buffer_full_every = buffer_full_every
        self.st = st
        self.fail_open = fail_open
        self.dpn = dpn
        self.rx = bytearray()
        self.inbuf = bytearray()
        self.sent: list[str] = []
        self.echo = True
        self.monitoring = False
        self._mon_count = 0
        self.opened = False

    # ------------------------------------------------------------------ ByteLink

    def open(self) -> None:
        if self.fail_open:
            raise LinkError("fake: không mở được")
        self.opened = True

    def close(self) -> None:
        self.opened = False

    def describe(self) -> str:
        return "fake://elm"

    def write(self, data: bytes) -> None:
        if not self.opened:
            raise LinkError("fake: chưa mở")
        if self.monitoring:  # ký tự bất kỳ dừng monitor
            self.monitoring = False
            self.rx += b"STOPPED\r\r>"
            return
        self.inbuf += data
        while b"\r" in self.inbuf:
            line, _, rest = bytes(self.inbuf).partition(b"\r")
            self.inbuf = bytearray(rest)
            self._handle(line.decode("ascii").strip().upper())

    def read(self, timeout: float) -> bytes:
        if not self.opened:
            raise LinkError("fake: đã đóng")
        if self.monitoring and not self.rx and self.monitor_frames:
            time.sleep(0.002)  # ~2000 frame/s: sát với bus 500k thật, không bắn vô hạn
            lines: list[str] = []
            for _ in range(4):
                self._mon_count += 1
                if self.buffer_full_every and self._mon_count % self.buffer_full_every == 0:
                    self.monitoring = False
                    self.rx += ("\r".join([*lines, "BUFFER FULL"]) + "\r\r>").encode()
                    lines = []
                    break
                lines.append(self.monitor_frames[self._mon_count % len(self.monitor_frames)])
            if lines:
                self.rx += ("\r".join(lines) + "\r").encode()
        if self.rx:
            data = bytes(self.rx)
            self.rx.clear()
            return data
        time.sleep(min(timeout, 0.002))
        return b""

    # ------------------------------------------------------------------ ELM behaviour

    def _handle(self, cmd: str) -> None:
        self.sent.append(cmd)
        norm = cmd.replace(" ", "")
        out: list[str] = [cmd] if self.echo else []
        if norm == "ATZ":
            self.echo = True
            out += ["", "ELM327 v2.3"]
        elif norm == "ATE0":
            self.echo = False
            out = [cmd, "OK"]
        elif norm in ("ATMA", "STMA"):
            if norm == "STMA" and not self.st:
                out.append("?")
            else:
                self.monitoring = True
                if out:
                    self.rx += ("\r".join(out) + "\r").encode()
                return
        elif norm == "ATI":
            out.append("ELM327 v2.3")
        elif norm == "AT@1":
            out.append("OBDII to RS232 Interpreter")
        elif norm == "ATRV":
            out.append("12.6V")
        elif norm == "ATDPN":
            out.append(self.dpn)
        elif norm == "ATDP":
            out.append("AUTO, ISO 15765-4 (CAN 11/500)")
        elif norm == "STI":
            out.append("STN2255 v5.10.3" if self.st else "?")
        elif norm.startswith("ST"):
            out.append("OK" if self.st else "?")
        elif norm.startswith("AT"):
            out.append("OK")
        else:
            key = norm if norm in self.responses or len(norm) % 2 == 0 else norm[:-1]  # bỏ số "response count"
            out += self.responses.get(key, ["NO DATA"])
        self.rx += ("\r".join(out) + "\r\r>").encode()
