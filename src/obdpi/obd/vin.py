"""VIN (Mode 09 PID 02): trích xuất + giải mã cơ bản.

Port từ vindecoder/VinDecoder.kt + VinYearResolver.kt của app Android:
  - WMI (3 ký tự đầu) -> hãng      : data/wmi.json (Kia gốc + các hãng phổ biến theo danh sách WMI của Wikibooks;
                                     chuỗi bắt đầu bằng tên hãng, ví dụ RL4 -> "Toyota (Việt Nam)")
  - ký tự 11 -> nhà máy             : data/plant_codes.json
  - VDS (ký tự 4-8) + năm -> model  : data/kia_vds.json (dữ liệu gốc chỉ có Kia — bổ sung cho xe của bạn)
  - năm model (ký tự 10)            : dùng thuật toán chu kỳ 30 năm (bản bị comment trong Kotlin, tổng quát
                                       hơn bảng cứng 2018–2026 của bản đang chạy).
"""

from __future__ import annotations

import datetime as _dt
import json
from importlib import resources
from typing import Any

_YEAR_CODES = "ABCDEFGHJKLMNPRSTVWXY123456789"  # 1980..2009, lặp lại mỗi 30 năm


def _load(name: str) -> Any:
    return json.loads(resources.files("obdpi.data").joinpath(name).read_text(encoding="utf-8"))


def extract_vin(payload: bytes) -> str | None:
    """payload: 49 02 01 <17 byte ASCII> (CAN). Chấp nhận cả byte đệm."""
    if len(payload) < 3 or payload[0] != 0x49 or payload[1] != 0x02:
        return None
    chars = "".join(chr(b) for b in payload[3:] if 0x30 <= b <= 0x5A and chr(b).isalnum())
    return chars[-17:] if len(chars) >= 17 else None


def resolve_model_year(vin: str, current_year: int | None = None) -> int | None:
    if len(vin) != 17:
        return None
    code = vin[9].upper()
    idx = _YEAR_CODES.find(code)
    if idx < 0:
        return None
    year = 1980 + idx
    current = current_year or _dt.date.today().year
    while year + 30 <= current + 1:
        year += 30
    return year


def decode_vin(vin: str) -> dict[str, Any] | None:
    if len(vin) != 17:
        return None
    wmi: dict[str, str] = _load("wmi.json")
    plants: dict[str, str] = _load("plant_codes.json")
    vds_patterns: list[dict[str, str]] = _load("kia_vds.json")

    year = resolve_model_year(vin)
    vds = vin[3:8]
    result: dict[str, Any] = {
        "vin": vin,
        "wmi": vin[:3],
        "make": wmi.get(vin[:4]) or wmi.get(vin[:3]) or "Unknown",
        "model_year": year,
        "plant": plants.get(vin[10], "Unknown"),
        "serial": vin[11:],
        "model": None,
        "engine": None,
        "body_type": None,
        "confidence": 50,
    }
    for p in vds_patterns:
        if p.get("pattern") != vds:
            continue
        try:
            lo, hi = (int(x) for x in p.get("yearRange", "0-9999").split("-"))
        except ValueError:
            continue
        if year is not None and lo <= year <= hi:
            result.update(model=p.get("model"), engine=p.get("engine"), body_type=p.get("bodyType"), confidence=90)
            break
    return result
