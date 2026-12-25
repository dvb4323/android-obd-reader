"""ELM327 giả lập ở mức byte — đủ hành vi để test driver mà không cần adapter thật.

Định dạng giống ELM327 v2.3 với ATE0 ATL0 ATS0 ATH1: mỗi dòng "<ID><PCI><data>", kết thúc bằng "\r\r>".
"""

from __future__ import annotations

import time
from typing import Any, Callable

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
            out += self._respond(norm)
        self.rx += ("\r".join(out) + "\r\r>").encode()

    def _respond(self, norm: str) -> list[str]:
        key = norm if norm in self.responses or len(norm) % 2 == 0 else norm[:-1]  # bỏ số "response count"
        return self.responses.get(key, ["NO DATA"])


# --------------------------------------------------------------------------- BMW (CAN Extended Addressing)

BmwValue = bytes | Callable[[dict[str, Any]], bytes]


class BmwFakeElm(FakeElm):
    """Xe BMW F/G giả: gateway chặn, chỉ trả lời UDS 0x22 theo địa chỉ mở rộng.

    Chỉ trả lời khi ELM được cấu hình ĐÚNG như xe thật đòi hỏi: ATSH6F1, ATCEA<ecu>, ATCRA = 6<ecu> (hoặc không lọc),
    và chỉ gửi Consecutive Frame khi flow control tuỳ biến đúng (ATFCSH6F1, ATFCSD<ecu>30..., ATFCSM1).
    `ecus[addr][did]` = dữ liệu sau "62 <DID>" (bytes) hoặc hàm(state) -> bytes; `state` đổi được giữa các lần chụp.
    """

    def __init__(self, ecus: dict[int, dict[int, BmwValue]], state: dict[str, Any] | None = None,
                 pending: set[tuple[int, int]] | None = None, **kw: Any):
        super().__init__(**kw)
        self.ecus = ecus
        self.state: dict[str, Any] = dict(state or {})
        self.pending = pending or set()  # (ecu, did) trả "7F 22 78" trước phản hồi thật
        self.header = "7DF"
        self.cea: int | None = None
        self.cra: str | None = None
        self.fcsh: str | None = None
        self.fcsd: str | None = None
        self.fcsm = 0
        self.requests: list[tuple[str, int | None, str]] = []  # (header, cea, lệnh)

    def _handle(self, cmd: str) -> None:
        norm = cmd.replace(" ", "").upper()
        if norm == "ATZ":
            self.header, self.cea, self.cra, self.fcsh, self.fcsd, self.fcsm = "7DF", None, None, None, None, 0
        elif norm.startswith("ATSH"):
            self.header = norm[4:]
        elif norm == "ATCEA":
            self.cea = None
        elif norm.startswith("ATCEA"):
            self.cea = int(norm[5:], 16)
        elif norm == "ATCRA" or norm == "ATAR":
            self.cra = None
        elif norm.startswith("ATCRA"):
            self.cra = norm[5:]
        elif norm.startswith("ATFCSH"):
            self.fcsh = norm[6:]
        elif norm.startswith("ATFCSD"):
            self.fcsd = norm[6:]
        elif norm.startswith("ATFCSM"):
            self.fcsm = int(norm[6:])
        super()._handle(cmd)

    def _respond(self, norm: str) -> list[str]:
        count = None
        req = norm
        if len(req) % 2:
            count, req = int(req[-1], 16), req[:-1]
        self.requests.append((self.header, self.cea, req))
        if self.cea is None:
            lines = super()._respond(req)
            if self.cra:  # ATCRA còn đặt từ request BMW -> ELM lọc mất phản hồi 7E8
                lines = [x for x in lines if x.startswith(self.cra)] or ["NO DATA"]
            return lines[:count] if count else lines
        ecu = self.cea
        if self.header != "6F1" or ecu not in self.ecus or not req.startswith("22") or len(req) != 6:
            return ["NO DATA"]
        rx = f"{0x600 + ecu:03X}"
        if self.cra not in (None, rx):
            return ["NO DATA"]
        did = int(req[2:], 16)
        value = self.ecus[ecu].get(did)
        if value is None:
            lines = [self._sf(rx, bytes([0x7F, 0x22, 0x31]))]
        else:
            data = value(self.state) if callable(value) else value
            lines = self._frames(ecu, rx, bytes([0x62, did >> 8, did & 0xFF]) + data)
            if (ecu, did) in self.pending:
                lines = [self._sf(rx, bytes([0x7F, 0x22, 0x78])), *lines]
        return lines[:count] if count else lines

    @staticmethod
    def _sf(rx: str, payload: bytes) -> str:
        return rx + bytes([0xF1, len(payload), *payload]).hex().upper()

    def _frames(self, ecu: int, rx: str, payload: bytes) -> list[str]:
        if len(payload) <= 6:  # 8 byte = F1 + PCI + 6 byte dữ liệu
            return [self._sf(rx, payload)]
        lines = [rx + bytes([0xF1, 0x10 | (len(payload) >> 8), len(payload) & 0xFF, *payload[:5]]).hex().upper()]
        fc_ok = self.fcsm == 1 and self.fcsh == "6F1" and (self.fcsd or "").startswith(f"{ecu:02X}30")
        if not fc_ok:
            return lines  # flow control sai -> ECU không gửi tiếp
        rest, seq = payload[5:], 1
        while rest:
            lines.append(rx + bytes([0xF1, 0x20 | (seq & 0xF), *rest[:6]]).hex().upper())
            rest, seq = rest[6:], seq + 1
        return lines


# --------------------------------------------------------------------------- Toyota (0x21 + thân xe 750/758)

ToyotaValue = bytes | Callable[[dict[str, Any]], bytes]


class ToyotaFakeElm(BmwFakeElm):
    """Xe Toyota giả kiểu Vios XP150: dữ liệu riêng qua service 0x21 (KWP) / 0x22.

    * `std[tx]["21xx"]`: ECU 11-bit chuẩn (ví dụ "7E1" hộp số), trả lời ở tx+8, frame KHÔNG có byte địa chỉ.
    * `body[addr]["21xx"]`: ECU thân xe sau gateway: gửi ATSH750 + ATCEA<addr>, trả lời ở 758 với byte đầu = <addr>.
      Consecutive Frame chỉ gửi khi flow control tuỳ biến đúng (ATFCSH750, ATFCSD<addr>30..., ATFCSM1).
    Giá trị = dữ liệu sau "61 <LID>" / "62 <DID>" (bytes) hoặc hàm(state) -> bytes. Request lạ -> "7F <sid> 31".
    `pending` = {(đích, request)} trả "7F <sid> 78" trước phản hồi thật; đích = "7E1" hoặc "750+40".
    """

    def __init__(self, std: dict[str, dict[str, ToyotaValue]] | None = None,
                 body: dict[int, dict[str, ToyotaValue]] | None = None,
                 state: dict[str, Any] | None = None, pending: set[tuple[str, str]] | None = None, **kw: Any):
        super().__init__(ecus={}, state=state, **kw)
        self.std = {k.upper(): {r.upper(): v for r, v in t.items()} for k, t in (std or {}).items()}
        self.body = {a: {r.upper(): v for r, v in t.items()} for a, t in (body or {}).items()}
        self.toyota_pending = pending or set()

    def _respond(self, norm: str) -> list[str]:
        count = None
        req = norm
        if len(req) % 2:
            count, req = int(req[-1], 16), req[:-1]
        self.requests.append((self.header, self.cea, req))
        sid = int(req[:2], 16)
        if self.cea is None:
            table = self.std.get(self.header)
            if table is None or (req not in table and sid not in (0x21, 0x22)):
                lines = FakeElm._respond(self, req)  # OBD chuẩn (mode 01/09...) như FakeElm
                if self.cra:
                    lines = [x for x in lines if x.startswith(self.cra)] or ["NO DATA"]
                return lines[:count] if count else lines
            rx, addr, target = f"{int(self.header, 16) + 8:03X}", None, self.header
        else:
            if self.header != "750" or self.cea not in self.body:
                return ["NO DATA"]
            table, rx, addr, target = self.body[self.cea], "758", self.cea, f"750+{self.cea:02X}"
        if self.cra not in (None, rx):
            return ["NO DATA"]
        value = table.get(req)
        if value is None:
            lines = [self._tsf(addr, rx, bytes([0x7F, sid, 0x31]))]
        else:
            data = value(self.state) if callable(value) else value
            lines = self._tframes(addr, rx, bytes([sid + 0x40]) + bytes.fromhex(req[2:]) + data)
            if (target, req) in self.toyota_pending:
                lines = [self._tsf(addr, rx, bytes([0x7F, sid, 0x78])), *lines]
        return lines[:count] if count else lines

    @staticmethod
    def _tsf(addr: int | None, rx: str, payload: bytes) -> str:
        pre = bytes([addr]) if addr is not None else b""
        return rx + (pre + bytes([len(payload)]) + payload).hex().upper()

    def _tframes(self, addr: int | None, rx: str, payload: bytes) -> list[str]:
        pre = bytes([addr]) if addr is not None else b""
        room = 7 - len(pre)  # byte dữ liệu tối đa của Single Frame
        if len(payload) <= room:
            return [self._tsf(addr, rx, payload)]
        first = room - 1  # First Frame có 2 byte PCI
        lines = [rx + (pre + bytes([0x10 | (len(payload) >> 8), len(payload) & 0xFF]) + payload[:first]).hex().upper()]
        if addr is not None:
            fc_ok = self.fcsm == 1 and self.fcsh == "750" and (self.fcsd or "").startswith(f"{addr:02X}30")
        else:
            fc_ok = self.fcsm == 0 or self.fcsh == self.header  # ELM tự gửi flow control cho địa chỉ chuẩn
        if not fc_ok:
            return lines  # flow control sai -> ECU không gửi tiếp
        rest, seq = payload[first:], 1
        while rest:
            lines.append(rx + (pre + bytes([0x20 | (seq & 0xF)]) + rest[:room]).hex().upper())
            rest, seq = rest[room:], seq + 1
        return lines
