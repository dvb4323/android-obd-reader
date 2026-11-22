"""DTC (Mode 03): giải mã byte -> mã Pxxxx và tra cứu mô tả.

Port từ:
  - TroubleCodesCommand (obd-java-api) -> decode_dtcs()
  - BluetoothViewModel.updateDtcFromString + DtcInfo (app Android) -> DtcDatabase
  - asset dtc_p0xx_fr.json (47 mã P0xxx, tiếng Pháp từ tác giả gốc; mở rộng/dịch tại src/obdpi/data/)
"""

from __future__ import annotations

import json
from dataclasses import asdict, dataclass
from importlib import resources

_LETTERS = "PCBU"


@dataclass(frozen=True)
class DtcInfo:
    code: str
    title: str
    severity: str
    description: str

    def to_dict(self) -> dict[str, str]:
        return asdict(self)


def decode_dtc_pair(b0: int, b1: int) -> str:
    letter = _LETTERS[b0 >> 6]
    return f"{letter}{(b0 >> 4) & 0x3}{b0 & 0xF:X}{b1:02X}"


def decode_dtcs(payload: bytes, can: bool = True) -> list[str]:
    """payload: 43 [count nếu CAN] D1a D1b D2a D2b ... ; bỏ qua cặp 0000 (đệm)."""
    if not payload or payload[0] != 0x43:
        raise ValueError(f"Không phải phản hồi Mode 03: {payload.hex()}")
    body = payload[2:] if can and len(payload) >= 2 else payload[1:]
    codes: list[str] = []
    for i in range(0, len(body) - 1, 2):
        b0, b1 = body[i], body[i + 1]
        if b0 == 0 and b1 == 0:
            continue
        code = decode_dtc_pair(b0, b1)
        if code not in codes:
            codes.append(code)
    return codes


class DtcDatabase:
    def __init__(self, entries: dict[str, dict[str, str]] | None = None):
        if entries is None:
            text = resources.files("obdpi.data").joinpath("dtc_p0xx_fr.json").read_text(encoding="utf-8")
            entries = json.loads(text)
        self._entries = entries

    def __len__(self) -> int:
        return len(self._entries)

    def describe(self, code: str) -> DtcInfo:
        e = self._entries.get(code)
        if e is None:
            return DtcInfo(code, "Unknown code", "UNKNOWN", "No description available.")
        return DtcInfo(code, e.get("title", ""), e.get("severity", "UNKNOWN"), e.get("description", ""))
