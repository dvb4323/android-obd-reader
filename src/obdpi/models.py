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
        line = line.strip()
        if not line or line.startswith("#"):
            return None
        parts = line.split()
        if len(parts) < 3:
            return None
        try:
            ts = float(parts[0].strip("()"))
            ident, sep, payload = parts[2].partition("#")
            if not sep or payload.startswith("#"):  # thiếu '#' hoặc CAN FD ("##") -> bỏ qua
                return None
            if payload.upper().startswith("R"):  # remote frame
                payload = ""
            return CanFrame(ts, int(ident, 16), bytes.fromhex(payload), extended=len(ident) > 3)
        except ValueError:
            return None


@dataclass(slots=True)
class SignalUpdate:
    """Một giá trị tín hiệu đã được giải mã, theo tên chuẩn (xem docs/CONTRACT.md)."""

    name: str
    value: Any
    ts: float
    source: str = ""  # ví dụ "can:0C0", "pid:0C", "uds:7E0:22F010", "sim"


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
