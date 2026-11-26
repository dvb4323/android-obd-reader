"""Các kiểu dữ liệu đi qua pipeline.

Transport chạy ở thread riêng và chỉ phát ra 4 loại event bên dưới qua `sink`.
Toàn bộ xử lý phía sau (log, decode, state, publish) chạy trong event loop chính,
nên không cần lock.
"""

from __future__ import annotations

import time
from dataclasses import dataclass, field
from enum import Enum
from typing import Any, Callable, Union


@dataclass(frozen=True, slots=True)
class CanFrame:
    """Một CAN frame cổ điển (tối đa 8 byte)."""

    ts: float  # epoch seconds tại thời điểm nhận trên host
    arb_id: int
    data: bytes
    extended: bool = False

    def id_hex(self) -> str:
        return f"{self.arb_id:08X}" if self.extended else f"{self.arb_id:03X}"

    def to_candump(self, channel: str = "can0") -> str:
        """Định dạng `candump -l` (can-utils), đọc được bằng SavvyCAN, cantools, python-can."""
        return f"({self.ts:.6f}) {channel} {self.id_hex()}#{self.data.hex().upper()}"

    @staticmethod
    def from_candump(line: str) -> "CanFrame | None":
        """Đọc 1 dòng log có timestamp. Hỗ trợ 2 định dạng của can-utils:

        * `candump -l` (obdpi, SavvyCAN "Linux candump"):  `(1700000000.123456) can0 123#1122`
        * `candump -ta` / `-td` / `-tz`:                    `(1700000000.123456)  can0  123   [2]  11 22`

        Dòng không có timestamp (`candump can0` trơn) hoặc CAN FD trả về None.
        """
        line = line.strip()
        if not line or line.startswith("#"):
            return None
        parts = line.split()
        if len(parts) < 3 or not parts[0].startswith("("):
            return None
        try:
            ts = float(parts[0].strip("()"))
            ident, sep, payload = parts[2].partition("#")
            if sep:
                if payload.startswith("#"):  # CAN FD ("##") -> bỏ qua
                    return None
                if payload.upper().startswith("R"):  # remote frame
                    payload = ""
                data = bytes.fromhex(payload)
            elif len(parts) >= 4 and parts[3].startswith("[") and parts[3].endswith("]"):
                dlc = int(parts[3][1:-1])
                tokens = parts[4 : 4 + dlc]
                if len(tokens) != dlc or any(len(t) != 2 for t in tokens):  # "remote request", dòng cụt
                    return None
                data = bytes.fromhex("".join(tokens))
            else:
                return None
            if not ident or len(ident) > 8 or len(data) > 8:
                return None
            return CanFrame(ts, int(ident, 16), data, extended=len(ident) > 3)
        except ValueError:
            return None


@dataclass(slots=True)
class SignalUpdate:
    """Một giá trị tín hiệu đã được giải mã, theo tên chuẩn (xem docs/CONTRACT.md)."""

    name: str
    value: Any
    ts: float
    source: str = ""  # ví dụ "can:0C0", "pid:0C", "uds:7E0:22F010", "sim"
    # Nguồn biết trước chu kỳ cập nhật của nó (ví dụ PID poll `every: 20`) -> gợi ý tuổi tối đa trước khi
    # coi là cũ. State dùng max(poll_stale_s, max_age); None = dùng ngưỡng mặc định.
    max_age: float | None = None


class LinkState(str, Enum):
    CONNECTING = "connecting"
    UP = "up"  # adapter đã kết nối và dữ liệu đang chạy
    NO_DATA = "no_data"  # adapter đã kết nối nhưng bus im lặng (xe tắt, filter sai...)
    DOWN = "down"


@dataclass(slots=True)
class LinkStatus:
    state: LinkState
    detail: str = ""
    ts: float = field(default_factory=time.time)


@dataclass(slots=True)
class VehicleInfo:
    """Thông tin đọc một lần lúc kết nối: VIN, DTC, adapter, protocol."""

    adapter: dict[str, Any] = field(default_factory=dict)
    protocol: str | None = None
    vin: str | None = None
    vin_decoded: dict[str, Any] | None = None
    dtcs: list[dict[str, Any]] = field(default_factory=list)
    supported_pids: list[str] = field(default_factory=list)
    ts: float = field(default_factory=time.time)

    def to_dict(self) -> dict[str, Any]:
        return {
            "adapter": self.adapter,
            "protocol": self.protocol,
            "vin": self.vin,
            "vin_decoded": self.vin_decoded,
            "dtcs": self.dtcs,
            "supported_pids": self.supported_pids,
            "ts": self.ts,
        }


Event = Union[CanFrame, SignalUpdate, LinkStatus, VehicleInfo]
Sink = Callable[[Event], None]


class Gear(str, Enum):
    P = "P"
    R = "R"
    N = "N"
    D = "D"
    S = "S"
    L = "L"
    M = "M"
    UNKNOWN = "UNKNOWN"

    @classmethod
    def parse(cls, value: Any) -> "Gear":
        try:
            return cls(str(value).upper())
        except ValueError:
            return cls.UNKNOWN
