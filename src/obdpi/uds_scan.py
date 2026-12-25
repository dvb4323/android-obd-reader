"""Dò dữ liệu chẩn đoán trên xe: BMW F/G (UDS 0x22) và Toyota (0x21 / 0x22) — Path B tự động.

Hai "scheme" (cách đánh địa chỉ + đặt tên), chọn bằng `--scheme` / nút chọn hãng trên Android:
  bmw    : như mô tả dưới đây (6F1 + địa chỉ ECU, trả lời 0x600 + địa chỉ, chỉ 0x22).
  toyota : Toyota đời CAN (ví dụ Vios XP150): ECU chẩn đoán 11-bit cố định (7E0 động cơ, 7E1 hộp số, 7B0 ABS, 7C0
           đồng hồ...; trả lời ở +8) và ECU thân xe sau gateway 750 với byte đầu = địa chỉ ECU (trả lời 758, byte đầu
           = chính địa chỉ đó). Dữ liệu chủ yếu qua 0x21 (ReadDataByLocalIdentifier, chỉ đọc): quét LID 01..FF.
           KHÔNG quét bừa CAN ID 7xx: gửi frame trùng ID message thật trên bus có thể làm ECU khác hiểu nhầm.

Cổng OBD của BMW F/G chỉ có D-CAN chẩn đoán phía sau gateway (ZGM/BDC): nghe thụ động KHÔNG thấy vô-lăng, phanh,
cần số. Qua Vgate chỉ còn cách HỎI từng hộp điều khiển bằng UDS 0x22 (ReadDataByIdentifier, CHỈ ĐỌC) theo kiểu địa
chỉ của BMW: tester gửi ở CAN ID 6F1 với byte đầu = địa chỉ ECU; ECU trả lời ở 0x600 + địa chỉ, byte đầu = F1.

Danh sách DID của BMW không công khai, nên dò trên chính chiếc xe:
  1. find_ecus         hỏi 22F186 tới từng địa chỉ: ECU nào trả lời (kể cả trả lời "từ chối") là có mặt.
  2. scan_dids         quét dải DID trên các ECU đã chọn: DID nào trả lời dương tính thì giữ lại.
  3. snapshot          giữ xe ở MỘT trạng thái (số P, đạp phanh...) rồi chụp giá trị mọi DID tìm được, gắn nhãn.
  4. analyze_snapshots so các ảnh chụp: byte/bit/word nào đổi đúng theo trạng thái -> gợi ý dòng poll YAML.

Nhãn ảnh chụp có dạng <nhóm>_<trạng thái>: gear_P gear_R gear_N gear_D, brake_on brake_off, park_on park_off,
steer_left steer_center steer_right, belt_on belt_off, door_open door_closed. Mỗi trạng thái nên chụp 2 lần (xen kẽ
các trạng thái khác) để loại byte nhiễu/bộ đếm.

File phiên (JSON) dùng CHUNG với bản Kotlin (android/core/.../uds/UdsScan.kt): dò trên Pi, `adb pull` về laptop
rồi `python main.py udsscan --analyze <file>` (hoặc ngược lại).

AN TOÀN: chỉ gửi service 0x21 / 0x22 qua Elm327.query() (whitelist chỉ-đọc). Không mở phiên chẩn đoán (0x10),
không security access (0x27), không ghi (0x2E), không điều khiển (0x2F/0x31). Chỉ chạy khi xe ĐỨNG YÊN, kéo phanh tay.
"""

from __future__ import annotations

import datetime as dt
import json
import logging
import math
import statistics
import time
from collections import Counter
from dataclasses import dataclass, field
from pathlib import Path
from typing import Any, Callable, Iterable

from .elm.protocol import Elm327, ElmError, ElmNoData, IncompleteResponse, NegativeResponse

log = logging.getLogger(__name__)

FORMAT = "obdpi-uds-scan"
FORMAT_VERSION = 2  # 2: thêm "scheme" (bmw | toyota). File v1 (không có scheme) = bmw, đọc y như cũ.
BMW_TESTER_HEADER = "6F1"
PRESENCE_DID = 0xF186  # ActiveDiagnosticSessionDataIdentifier (DID chuẩn UDS): ECU có mặt nào cũng trả lời
DEFAULT_ECU_ADDRS: tuple[int, ...] = tuple(a for a in range(0x00, 0xF0) if a != 0xDF)  # DF: địa chỉ broadcast BMW

# Tên gợi ý theo địa chỉ chẩn đoán BMW F-series. CHƯA kiểm chứng trên xe của bạn — chỉ để chọn ECU nên quét trước.
ECU_HINTS: dict[int, str] = {
    0x01: "ACSM (túi khí, dây an toàn?)",
    0x02: "SZL (cụm công tắc vô-lăng, góc lái?)",
    0x10: "ZGM/BDC (gateway)",
    0x12: "DME/DDE (động cơ)",
    0x18: "EGS (hộp số: vị trí số?)",
    0x1C: "ICM (khung gầm, góc lái?)",
    0x29: "DSC (phanh, phanh tay?)",
    0x30: "EPS (trợ lực lái: góc lái?)",
    0x40: "FEM/BDC (thân xe: cửa, xi-nhan?)",
    0x60: "KOMBI (đồng hồ: số, phanh tay, dây an toàn?)",
}
PRIORITY_ECUS: tuple[int, ...] = (0x18, 0x29, 0x30, 0x60, 0x40, 0x02, 0x1C, 0x01)

DID_PRESETS: dict[str, list[tuple[int, int]]] = {
    "nhanh": [(0xD000, 0xDFFF)],
    "chuan": [(0x4000, 0x5FFF), (0xD000, 0xDFFF)],
    "day_du": [(0x0000, 0xFFFF)],
}
LABEL_PRESETS: tuple[str, ...] = (
    "gear_P", "gear_R", "gear_N", "gear_D",
    "brake_on", "brake_off", "park_on", "park_off",
    "steer_left", "steer_center", "steer_right",
    "belt_on", "belt_off", "door_open", "door_closed",
)

# nhóm nhãn -> tín hiệu chuẩn của hợp đồng v1 (docs/CONTRACT.md)
SIGNAL_FOR_DIM = {"gear": "gear", "brake": "brake_on", "park": "parking_brake", "steer": "steer_deg",
                  "belt": "seatbelt_on", "door": "door_open"}
BOOL_STATES = {"brake": ("on", "off"), "park": ("on", "off"), "belt": ("on", "off"), "door": ("open", "closed")}
STEER_ORDER = ("left", "center", "right")
# ECU hay chứa tín hiệu đó (gợi ý, chỉ dùng để xếp hạng khi điểm bằng nhau)
EXPECTED_ECUS = {"gear": {0x18, 0x60}, "brake": {0x29, 0x12}, "park": {0x29, 0x60}, "steer": {0x30, 0x02, 0x1C},
                 "belt": {0x01, 0x60, 0x40}, "door": {0x40, 0x60}}

ProgressFn = Callable[[str, int, int, str], None]  # (giai đoạn, đã xong, tổng, ghi chú)


class ScanStopped(Exception):
    """Người dùng bấm dừng."""


def did_key(ecu: int, did: int) -> str:
    return f"{ecu:02X}:{did:04X}"


def split_key(key: str) -> tuple[int, int]:
    ecu, _, did = key.partition(":")
    return int(ecu, 16), int(did, 16)


def bmw_rx(ecu: int) -> str:
    """BMW: ECU trả lời ở CAN ID 0x600 + địa chỉ."""
    return f"{0x600 + ecu:03X}"


def parse_ranges(text: str) -> list[tuple[int, int]]:
    """"D000-DFFF,4000-40FF" -> [(0xD000, 0xDFFF), (0x4000, 0x40FF)]."""
    out: list[tuple[int, int]] = []
    for part in text.replace(" ", "").split(","):
        if not part:
            continue
        a, _, b = part.partition("-")
        lo, hi = int(a, 16), int(b or a, 16)
        if not 0 <= lo <= hi <= 0xFFFF:
            raise ValueError(f"Dải DID không hợp lệ: {part}")
        out.append((lo, hi))
    if not out:
        raise ValueError("Chưa có dải DID nào")
    return out


def format_ranges(ranges: Iterable[tuple[int, int]]) -> str:
    return ",".join(f"{lo:04X}-{hi:04X}" for lo, hi in ranges)


# --------------------------------------------------------------------------- scheme: cách đánh địa chỉ theo hãng


@dataclass(frozen=True)
class Address:
    header: str  # ATSH
    rx: str  # ATCRA
    ext_addr: int | None = None  # ATCEA (byte đầu mỗi frame gửi đi)
    ext_rx: int | None = None  # byte đầu mỗi frame trả về (None = F1, kiểu BMW)


class Scheme:
    """Một hãng: ECU nào hỏi, hỏi thế nào, đặt tên khoá phiên ra sao. `ecu` / `rid` là số nguyên do scheme tự mã hoá."""

    name = ""
    title = ""
    protocol_note = "CAN 11-bit 500k"
    presence_id = 0
    find_note = ""
    none_found = ""
    report_title = ""
    default_ecus: tuple[int, ...] = ()
    priority_ecus: tuple[int, ...] = ()
    ecu_hints: dict[int, str] = {}
    expected_ecus: dict[str, set[int]] = {}
    presets: dict[str, list[tuple[int, int]]] = {}

    def ecu_label(self, ecu: int) -> str:
        raise NotImplementedError

    def parse_ecu(self, text: str) -> int:
        raise NotImplementedError

    def id_label(self, rid: int) -> str:
        raise NotImplementedError

    def request(self, rid: int) -> str:
        raise NotImplementedError

    def address(self, ecu: int, header: str = BMW_TESTER_HEADER) -> Address:
        raise NotImplementedError

    def parse_ranges(self, text: str) -> list[tuple[int, int]]:
        raise NotImplementedError

    def format_ranges(self, ranges: Iterable[tuple[int, int]]) -> str:
        raise NotImplementedError

    def prefix(self, rid: int) -> bytes:
        """Tiền tố phản hồi dương: service + 0x40, rồi phần còn lại của request (62 D1 07 / 61 81)."""
        raw = bytes.fromhex(self.request(rid))
        return bytes([raw[0] + 0x40]) + raw[1:]

    def key(self, ecu: int, rid: int) -> str:
        return f"{self.ecu_label(ecu)}:{self.id_label(rid)}"

    def split_key(self, key: str) -> tuple[int, int]:
        ecu, _, rid = key.partition(":")
        return self.parse_ecu(ecu), int(rid, 16)

    def hint(self, ecu: int) -> str:
        return self.ecu_hints.get(ecu, "")

    def describe_id(self, rid: int) -> str:
        return self.id_label(rid)

    def poll_base(self, ecu: int, rid: int, signal: str, pos: int, header: str = BMW_TESTER_HEADER) -> str:
        a = self.address(ecu, header)
        ext = ""
        if a.ext_addr is not None:
            ext = f', ext_addr: "{a.ext_addr:02X}"' + (f', ext_rx: "{a.ext_rx:02X}"' if a.ext_rx is not None else "")
        return (f'{{ name: {signal}, header: "{a.header}"{ext}, rx: "{a.rx}", '
                f'request: "{self.request(rid)}", byte: {pos}')

    def fingerprint_yaml(self, ecu: int, rid: int, length: int, header: str = BMW_TESTER_HEADER) -> str:
        """Một dòng `vehicle.fingerprint`: câu hỏi này trả lời dương tính đúng `length` byte = đúng dòng xe đã dò."""
        a = self.address(ecu, header)
        ext = ""
        if a.ext_addr is not None:
            ext = f', ext_addr: "{a.ext_addr:02X}"' + (f', ext_rx: "{a.ext_rx:02X}"' if a.ext_rx is not None else "")
        return f'{{ header: "{a.header}"{ext}, rx: "{a.rx}", request: "{self.request(rid)}", length: {length} }}'


class BmwScheme(Scheme):
    name = "bmw"
    title = "BMW F/G (UDS 0x22, địa chỉ mở rộng 6F1)"
    protocol_note = "D-CAN BMW: CAN 11-bit 500k"
    presence_id = PRESENCE_DID
    find_note = "hỏi 22F186 tới từng địa chỉ, ~1 phút"
    none_found = "Không ECU nào trả lời theo kiểu địa chỉ BMW (6F1). Bật khoá điện (ON), kiểm tra protocol."
    report_title = "=== Kết quả dò DID (UDS 0x22, chỉ đọc) ==="
    default_ecus = DEFAULT_ECU_ADDRS
    priority_ecus = PRIORITY_ECUS
    ecu_hints = ECU_HINTS
    expected_ecus = EXPECTED_ECUS
    presets = DID_PRESETS

    def ecu_label(self, ecu: int) -> str:
        return f"{ecu:02X}"

    def parse_ecu(self, text: str) -> int:
        v = int(text, 16)
        if not 0 <= v <= 0xFF:
            raise ValueError(f"Địa chỉ ECU BMW phải trong 00..FF: {text}")
        return v

    def id_label(self, rid: int) -> str:
        return f"{rid:04X}"

    def request(self, rid: int) -> str:
        return f"22{rid:04X}"

    def address(self, ecu: int, header: str = BMW_TESTER_HEADER) -> Address:
        return Address(header, bmw_rx(ecu), ecu, None)

    def parse_ranges(self, text: str) -> list[tuple[int, int]]:
        return parse_ranges(text)

    def format_ranges(self, ranges: Iterable[tuple[int, int]]) -> str:
        return format_ranges(ranges)

    def describe_id(self, rid: int) -> str:
        return f"DID {rid:04X}"


TOYOTA_BODY_HEADER = 0x750  # gateway thân xe: byte đầu frame = địa chỉ ECU, trả lời ở 758
# ECU chẩn đoán 11-bit của Toyota (trả lời ở +8). Nguồn: openpilot (MIT) selfdrive/car/toyota — địa chỉ dùng để đọc
# phiên bản firmware; chức năng ghi bên cạnh là GỢI Ý chưa kiểm chứng trên Vios. Thêm ECU khác bằng --ecus.
TOYOTA_STD_ECUS: dict[int, str] = {
    0x7E0: "động cơ (ECM): phanh? ga?",
    0x7E1: "hộp số (ECT): vị trí số?",
    0x7E2: "hybrid",
    0x7B0: "ABS/VSC: phanh, góc lái?",
    0x7A1: "trợ lực lái (EPS): góc lái?",
    0x7C0: "đồng hồ (combination meter): số, phanh tay, dây an toàn?",
    0x7C4: "điều hoà",
    0x780: "túi khí (SRS): dây an toàn?",
    0x791: "radar/DSU",
    0x7D2: "hybrid 2",
}


def toyota_body(addr: int) -> int:
    """ECU thân xe sau gateway 750 -> mã ECU trong phiên (khác hẳn dải 11-bit 0x700..0x7FF)."""
    return (TOYOTA_BODY_HEADER << 8) | addr


class ToyotaScheme(Scheme):
    name = "toyota"
    title = "Toyota (0x21 / 0x22, ECU 7xx + thân xe 750)"
    protocol_note = "Toyota: CAN 11-bit 500k"
    presence_id = 0x2101
    find_note = "hỏi 2101 tới các ECU chẩn đoán Toyota + 256 địa chỉ thân xe sau 750, ~1–2 phút"
    none_found = ("Không ECU Toyota nào trả lời (7E0/7E1/7B0/7C0... hoặc 750+địa chỉ). Bật khoá điện (ON), "
                  "kiểm tra protocol.")
    report_title = "=== Kết quả dò dữ liệu chẩn đoán Toyota (21xx / 22xxxx, chỉ đọc) ==="
    default_ecus = tuple(TOYOTA_STD_ECUS) + tuple(toyota_body(a) for a in range(0x100))
    priority_ecus = (0x7E1, 0x7C0, 0x7B0, toyota_body(0x40), 0x7A1, 0x780, 0x7E0)
    ecu_hints = {**TOYOTA_STD_ECUS, toyota_body(0x40): "thân xe chính (main body): cửa, xi-nhan, phanh tay?"}
    expected_ecus = {"gear": {0x7E1, 0x7C0, 0x7E0}, "brake": {0x7B0, 0x7E0}, "park": {0x7C0, toyota_body(0x40), 0x7B0},
                     "steer": {0x7B0, 0x7A1}, "belt": {0x780, 0x7C0, toyota_body(0x40)},
                     "door": {toyota_body(0x40), 0x7C0}}
    # XP150: dữ liệu riêng gần như chỉ qua 21xx -> "nhanh" = "chuan". Đời mới (UDS) mới cần 22xxxx ("day_du", rất lâu).
    presets = {"nhanh": [(0x2101, 0x21FF)], "chuan": [(0x2101, 0x21FF)],
               "day_du": [(0x2101, 0x21FF), (0x220000, 0x22FFFF)]}

    def ecu_label(self, ecu: int) -> str:
        if ecu > 0xFFF:
            return f"{ecu >> 8:03X}+{ecu & 0xFF:02X}"
        return f"{ecu:03X}"

    def parse_ecu(self, text: str) -> int:
        t = text.strip().upper()
        if "+" in t:
            h, _, a = t.partition("+")
            if int(h, 16) != TOYOTA_BODY_HEADER or not 0 <= int(a, 16) <= 0xFF:
                raise ValueError(f"ECU thân xe Toyota phải dạng 750+<00..FF>: {text}")
            return toyota_body(int(a, 16))
        v = int(t, 16)
        if not 0x700 <= v <= 0x7F7 or v == 0x7DF:
            raise ValueError(f"ECU Toyota phải là CAN ID chẩn đoán 700..7F7 (không phải 7DF) hoặc 750+xx: {text}")
        return v

    def id_label(self, rid: int) -> str:
        return f"{rid:04X}" if rid <= 0xFFFF else f"{rid:06X}"

    def request(self, rid: int) -> str:
        return self.id_label(rid)

    def address(self, ecu: int, header: str = BMW_TESTER_HEADER) -> Address:
        if ecu > 0xFFF:
            h, a = ecu >> 8, ecu & 0xFF
            return Address(f"{h:03X}", f"{h + 8:03X}", a, a)
        return Address(f"{ecu:03X}", f"{ecu + 8:03X}")

    def parse_ranges(self, text: str) -> list[tuple[int, int]]:
        """"2101-21FF,220100-2201FF" -> dải request 21xx (LID) / 22xxxx (DID)."""
        out: list[tuple[int, int]] = []
        for part in text.replace(" ", "").upper().split(","):
            if not part:
                continue
            a, _, b = part.partition("-")
            b = b or a
            if len(a) != len(b) or len(a) not in (4, 6) or a[:2] != b[:2] or a[:2] != ("21" if len(a) == 4 else "22"):
                raise ValueError(f"Dải Toyota phải là 21xx-21yy hoặc 22xxxx-22yyyy: {part}")
            lo, hi = int(a, 16), int(b, 16)
            if lo > hi:
                raise ValueError(f"Dải không hợp lệ: {part}")
            out.append((lo, hi))
        if not out:
            raise ValueError("Chưa có dải nào")
        return out

    def format_ranges(self, ranges: Iterable[tuple[int, int]]) -> str:
        return ",".join(f"{self.id_label(lo)}-{self.id_label(hi)}" for lo, hi in ranges)


BMW = BmwScheme()
TOYOTA = ToyotaScheme()
SCHEMES: dict[str, Scheme] = {BMW.name: BMW, TOYOTA.name: TOYOTA}
AUTO_SCHEME = "auto"  # chọn scheme theo hãng trong VIN (scheme_for_vin)
_SCHEME_FOR_MAKE = {"toyota": TOYOTA, "lexus": TOYOTA, "bmw": BMW, "mini": BMW, "rolls-royce": BMW}


def scheme_for_vin(vin: str | None) -> Scheme | None:
    """Hãng theo WMI của VIN (data/wmi.json) -> cách dò chẩn đoán. None = không đọc được VIN / hãng chưa hỗ trợ."""
    from .obd.vin import decode_vin

    if not vin or len(vin) != 17:
        return None
    make = str((decode_vin(vin.upper()) or {}).get("make") or "")
    return _SCHEME_FOR_MAKE.get(make.split(" ")[0].lower()) if make else None


def get_scheme(name: str | None) -> Scheme:
    try:
        return SCHEMES[(name or "bmw").lower()]
    except KeyError:
        raise ValueError(f"Scheme lạ: {name!r} (có: {', '.join(SCHEMES)})") from None


# --------------------------------------------------------------------------- phiên dò (lưu JSON)


@dataclass
class Snapshot:
    label: str
    ts: float
    values: dict[str, str | None]  # "18:D123" -> hex dữ liệu sau "62 D1 23", None = lần này đọc lỗi

    def to_dict(self) -> dict[str, Any]:
        return {"label": self.label, "ts": round(self.ts, 3), "values": self.values}

    @staticmethod
    def from_dict(d: dict[str, Any]) -> Snapshot:
        return Snapshot(str(d["label"]), float(d.get("ts", 0.0)), {str(k): v for k, v in d["values"].items()})


@dataclass
class UdsSession:
    created: str = field(default_factory=lambda: dt.datetime.now().isoformat(timespec="seconds"))
    header: str = BMW_TESTER_HEADER
    vin: str | None = None
    adapter: dict[str, str] = field(default_factory=dict)
    ecus: dict[int, str] = field(default_factory=dict)  # địa chỉ -> cách ECU trả lời lúc dò ("ok", "NRC 31")
    scanned: dict[int, list[str]] = field(default_factory=dict)  # địa chỉ -> các dải DID đã quét xong
    dids: dict[int, dict[int, str]] = field(default_factory=dict)  # địa chỉ -> DID -> hex lúc quét
    multi_frame: set[str] = field(default_factory=set)
    snapshots: list[Snapshot] = field(default_factory=list)
    scheme: str = "bmw"

    @property
    def sch(self) -> Scheme:
        return get_scheme(self.scheme)

    def targets(self) -> list[tuple[int, int]]:
        return [(ecu, did) for ecu in sorted(self.dids) for did in sorted(self.dids[ecu])]

    def did_count(self) -> int:
        return sum(len(v) for v in self.dids.values())

    def to_dict(self) -> dict[str, Any]:
        sc = self.sch
        return {
            "format": FORMAT,
            "version": FORMAT_VERSION,
            "scheme": sc.name,
            "created": self.created,
            "header": self.header,
            "vin": self.vin,
            "adapter": self.adapter,
            "ecus": {sc.ecu_label(a): v for a, v in sorted(self.ecus.items())},
            "scanned": {sc.ecu_label(a): v for a, v in sorted(self.scanned.items())},
            "dids": {sc.ecu_label(a): {sc.id_label(d): h for d, h in sorted(m.items())}
                     for a, m in sorted(self.dids.items())},
            "multi_frame": sorted(self.multi_frame),
            "snapshots": [s.to_dict() for s in self.snapshots],
        }

    @staticmethod
    def from_dict(d: dict[str, Any]) -> UdsSession:
        if d.get("format") != FORMAT:
            raise ValueError(f"Không phải file phiên dò UDS của obdpi (format={d.get('format')!r})")
        if int(d.get("version", 0)) > FORMAT_VERSION:
            raise ValueError(f"File phiên dò phiên bản {d.get('version')} mới hơn chương trình — cập nhật obdpi")
        sc = get_scheme(d.get("scheme"))  # file v1 không có scheme = bmw
        return UdsSession(
            created=str(d.get("created", "")),
            header=str(d.get("header", BMW_TESTER_HEADER)),
            vin=d.get("vin"),
            adapter={str(k): str(v) for k, v in (d.get("adapter") or {}).items()},
            ecus={sc.parse_ecu(a): str(v) for a, v in (d.get("ecus") or {}).items()},
            scanned={sc.parse_ecu(a): [str(x) for x in v] for a, v in (d.get("scanned") or {}).items()},
            dids={sc.parse_ecu(a): {int(k, 16): str(h) for k, h in m.items()} for a, m in (d.get("dids") or {}).items()},
            multi_frame=set(d.get("multi_frame") or []),
            snapshots=[Snapshot.from_dict(s) for s in d.get("snapshots") or []],
            scheme=sc.name,
        )

    def save(self, path: Path) -> None:
        tmp = path.with_suffix(path.suffix + ".tmp")
        tmp.write_text(json.dumps(self.to_dict(), indent=1, ensure_ascii=False), encoding="utf-8")
        tmp.replace(path)  # ghi file tạm rồi đổi tên: mất điện giữa chừng không làm hỏng file phiên cũ

    @staticmethod
    def load(path: Path) -> UdsSession:
        return UdsSession.from_dict(json.loads(path.read_text(encoding="utf-8")))


# --------------------------------------------------------------------------- dò trên xe


class UdsScanner:
    """Gửi câu hỏi đọc (BMW: 22 qua 6F1; Toyota: 21/22 qua 7xx hoặc 750) qua ELM327. Mọi lệnh đi qua Elm327.query
    (whitelist chỉ-đọc). `ecu` / `did` là số do scheme mã hoá (Toyota: did = cả request, ví dụ 0x2181)."""

    def __init__(
        self,
        elm: Elm327,
        header: str = BMW_TESTER_HEADER,
        progress: ProgressFn | None = None,
        should_stop: Callable[[], bool] | None = None,
        fast: bool = True,
        multi_frame: set[str] | None = None,
        scheme: Scheme | None = None,
    ):
        self.elm = elm
        self.scheme = scheme or BMW
        self.header = header
        self.progress = progress or (lambda *_: None)
        self.should_stop = should_stop or (lambda: False)
        self.fast = fast
        self.multi_frame: set[str] = multi_frame if multi_frame is not None else set()
        self.nrc: Counter[int] = Counter()
        self.stats = {"requests": 0, "positive": 0, "negative": 0, "no_data": 0}

    def _check_stop(self) -> None:
        if self.should_stop():
            raise ScanStopped()

    def _query(self, ecu: int, req: str, fast: bool, timeout: float = 2.0) -> bytes:
        a = self.scheme.address(ecu, self.header)
        self.elm.set_receive_address(a.rx)
        self.stats["requests"] += 1
        resp = self.elm.query(req, header=a.header, timeout=timeout, response_count=1 if fast else None,
                              ext_addr=a.ext_addr, ext_rx=a.ext_rx)
        return resp.get(int(a.rx, 16)) or next(iter(resp.values()))

    def read_did(self, ecu: int, did: int) -> bytes:
        """Đọc 1 DID (Toyota: 1 request 21xx/22xxxx) -> dữ liệu sau tiền tố phản hồi ('62 <DID>' / '61 <LID>').
        Ném NegativeResponse / ElmNoData nếu không đọc được."""
        key = self.scheme.key(ecu, did)
        req = self.scheme.request(did)
        fast = self.fast and key not in self.multi_frame
        try:
            payload = self._query(ecu, req, fast)
        except IncompleteResponse:
            if not fast:
                raise
            self.multi_frame.add(key)  # "response count = 1" cắt phản hồi nhiều frame -> lần sau đọc đầy đủ
            self.elm.drain(0.1)
            payload = self._query(ecu, req, fast=False)
        except NegativeResponse as exc:
            if exc.nrc != 0x78:
                raise
            # 0x78 = "đang xử lý, chờ": phản hồi thật đến sau -> dọn bộ đệm rồi đọc lại, chờ lâu hơn
            self.elm.drain(0.3)
            payload = self._query(ecu, req, fast=False, timeout=5.0)
        expect = self.scheme.prefix(did)
        if payload[: len(expect)] != expect:
            raise ElmNoData(f"{key}: phản hồi không khớp DID ({payload.hex()})")
        return payload[len(expect) :]

    def probe_ecu(self, ecu: int) -> str | None:
        """ECU có mặt -> 'ok' hoặc 'NRC xx' (vẫn là có mặt); None nếu không ai trả lời."""
        try:
            self.read_did(ecu, self.scheme.presence_id)
            return "ok"
        except NegativeResponse as exc:
            return f"NRC {exc.nrc:02X}"
        except ElmNoData:
            return None

    def find_ecus(self, addrs: Iterable[int] | None = None) -> dict[int, str]:
        sc = self.scheme
        addrs = list(sc.default_ecus if addrs is None else addrs)
        found: dict[int, str] = {}
        for i, a in enumerate(addrs):
            self._check_stop()
            self.progress("ecu", i, len(addrs), f"địa chỉ {sc.ecu_label(a)} — đã thấy {len(found)} ECU")
            r = self.probe_ecu(a)
            if r is not None:
                found[a] = r
                log.info("ECU %s trả lời (%s) %s", sc.ecu_label(a), r, sc.hint(a))
        self.progress("ecu", len(addrs), len(addrs), f"xong — {len(found)} ECU")
        return found

    def scan_dids(self, ecu: int, ranges: list[tuple[int, int]], found: dict[int, str] | None = None,
                  on_found: Callable[[int, bytes], None] | None = None) -> dict[int, str]:
        """Quét các dải DID trên 1 ECU. `found` (nếu truyền) được cập nhật dần để dừng giữa chừng không mất kết quả."""
        found = {} if found is None else found
        total = sum(hi - lo + 1 for lo, hi in ranges)
        done = 0
        silent = 0
        t0 = time.monotonic()
        for lo, hi in ranges:
            for did in range(lo, hi + 1):
                self._check_stop()
                if done % 16 == 0:
                    rate = done / max(time.monotonic() - t0, 1e-3)
                    eta = (total - done) / rate if done else 0
                    self.progress("did", done, total, f"ECU {self.scheme.ecu_label(ecu)} "
                                                      f"{self.scheme.describe_id(did)} — tìm được {len(found)}, "
                                                      f"còn ~{eta / 60:.0f} phút")
                done += 1
                try:
                    data = self.read_did(ecu, did)
                except NegativeResponse as exc:
                    self.stats["negative"] += 1
                    self.nrc[exc.nrc] += 1
                    silent = 0
                    continue
                except ElmNoData:
                    self.stats["no_data"] += 1
                    silent += 1
                    if silent >= 25 and self.probe_ecu(ecu) is None:
                        raise ElmError(f"ECU {self.scheme.ecu_label(ecu)} ngừng trả lời (tắt khoá điện? xe vào chế "
                                       "độ ngủ?)") from None
                    if silent >= 25:
                        silent = 0
                    continue
                silent = 0
                self.stats["positive"] += 1
                found[did] = data.hex().upper()
                if on_found:
                    on_found(did, data)
        self.progress("did", total, total, f"ECU {self.scheme.ecu_label(ecu)} xong — {len(found)} DID")
        return found

    def snapshot(self, targets: list[tuple[int, int]], label: str) -> Snapshot:
        values: dict[str, str | None] = {}
        for i, (ecu, did) in enumerate(targets):
            self._check_stop()
            if i % 8 == 0:
                self.progress("snapshot", i, len(targets), f"chụp '{label}' {i}/{len(targets)}")
            try:
                values[self.scheme.key(ecu, did)] = self.read_did(ecu, did).hex().upper()
            except (NegativeResponse, ElmNoData):
                values[self.scheme.key(ecu, did)] = None
        self.progress("snapshot", len(targets), len(targets), f"đã chụp '{label}'")
        return Snapshot(label, time.time(), values)

    def finish(self) -> None:
        """Trả ELM về OBD chuẩn (tắt CEA, bỏ bộ lọc nhận)."""
        try:
            self.elm.set_extended_address(None)
            self.elm.set_receive_address(None)
        except ElmError:
            pass


def prepare(elm: Elm327, session: UdsSession, timeout_ms: int = 150) -> None:
    """Khởi tạo ELM cho CAN 11-bit 500k (protocol 6: D-CAN BMW, Toyota đời CAN), ghi thông tin adapter + VIN."""
    info = elm.initialize(protocol="6", timeout_ms=timeout_ms)
    elm.ensure_protocol()
    if elm.protocol_num and elm.protocol_num != "6":
        log.warning("Protocol %s (mong đợi 6 = CAN 11-bit 500k, %s)", elm.protocol_num, session.sch.protocol_note)
    session.adapter = {k: info[k] for k in ("elm", "device", "stn", "protocol", "voltage") if info.get(k)}
    if not session.vin:
        session.vin = elm.read_vin()


def scan_targets(session: UdsSession, ecus: Iterable[int] | None = None) -> list[int]:
    """ECU sẽ quét DID: theo danh sách người dùng chọn, không thì các ECU ưu tiên tìm thấy (hoặc mọi ECU tìm thấy)."""
    if ecus is not None:
        return [e for e in ecus]
    preferred = [e for e in session.sch.priority_ecus if e in session.ecus]
    return preferred or sorted(session.ecus)


def new_session_path(out_dir: Path) -> Path:
    return out_dir / f"uds_{dt.datetime.now().strftime('%Y%m%d_%H%M%S')}.json"


# --------------------------------------------------------------------------- dòng lệnh (python main.py udsscan)


def run_uds_scan(
    link_cfg: Any,
    out_dir: Path,
    ecus: list[int] | None = None,
    ranges: list[tuple[int, int]] | None = None,
    resume: Path | None = None,
    skip_scan: bool = False,
    timeout_ms: int = 150,
    scheme: str = "bmw",
    preset: str | None = None,
) -> Path:
    """Quy trình tương tác trên laptop/Pi: tìm ECU -> quét DID -> chụp theo nhãn -> phân tích. Trả về file phiên.

    `resume`: scheme lấy theo file phiên (bỏ qua tham số `scheme`). `scheme="auto"`: theo hãng trong VIN."""
    from .elm.link import make_link

    out_dir.mkdir(parents=True, exist_ok=True)
    auto = scheme == AUTO_SCHEME and resume is None
    session = UdsSession.load(resume) if resume else UdsSession(scheme=BMW.name if auto else get_scheme(scheme).name)
    path = resume or new_session_path(out_dir)

    def progress(stage: str, done: int, total: int, note: str) -> None:
        pct = 100 * done / total if total else 100
        print(f"\r  [{stage:8s}] {pct:5.1f}%  {note[:90]:90s}", end="", flush=True)
        if done >= total:
            print()

    link = make_link(link_cfg)
    link.open()
    elm = Elm327(link)
    scanner: UdsScanner | None = None
    try:
        prepare(elm, session, timeout_ms)
        if auto:
            found_sc = scheme_for_vin(session.vin)
            if found_sc is None:
                raise SystemExit(f"Không nhận ra hãng từ VIN {session.vin or '(không đọc được)'} — chạy lại với "
                                 f"--scheme {' | '.join(SCHEMES)}")
            session.scheme = found_sc.name
        sc = session.sch
        ranges = ranges or sc.presets[preset or "chuan"]
        rtext = sc.format_ranges(ranges)
        scanner = UdsScanner(elm, header=session.header, progress=progress, multi_frame=session.multi_frame, scheme=sc)
        print(f"{sc.title} · adapter {session.adapter.get('elm', '?')} · protocol {elm.protocol_num} · "
              f"VIN {session.vin or '?'}")
        if not session.ecus:
            print(f"Bước 1/3: tìm ECU ({sc.find_note})...")
            session.ecus = scanner.find_ecus(ecus if ecus else None)
            session.save(path)
        if not session.ecus:
            raise SystemExit(sc.none_found)
        print("ECU tìm thấy: " + ", ".join(f"{sc.ecu_label(a)}{' ' + sc.hint(a) if sc.hint(a) else ''}"
                                         for a in sorted(session.ecus)))
        if not skip_scan:
            targets = scan_targets(session, ecus)
            print(f"Bước 2/3: quét {rtext} trên ECU {' '.join(sc.ecu_label(e) for e in targets)} "
                  "(Ctrl+C để dừng — kết quả đã quét vẫn được lưu)")
            try:
                for ecu in targets:
                    if rtext in session.scanned.get(ecu, []):
                        continue
                    found = session.dids.setdefault(ecu, {})
                    count = [0]

                    def on_found(_did: int, _data: bytes) -> None:
                        count[0] += 1
                        if count[0] % 20 == 0:
                            session.save(path)

                    scanner.scan_dids(ecu, ranges, found, on_found)
                    session.scanned.setdefault(ecu, []).append(rtext)
                    session.save(path)
            except KeyboardInterrupt:
                print("\nĐã dừng quét.")
            except ElmError as exc:
                print(f"\nDừng quét: {exc}")
            session.save(path)
        print(f"Đã có {session.did_count()} DID. File phiên: {path}")
        targets_all = session.targets()
        if not targets_all:
            raise SystemExit("Chưa có DID nào để chụp. Quét thêm dải (--ranges) hoặc ECU khác (--ecus).")
        print("Bước 3/3: giữ xe ở MỘT trạng thái rồi gõ nhãn + Enter để chụp. Nhãn gợi ý: " + " ".join(LABEL_PRESETS))
        print("  a = phân tích ngay · q = kết thúc (tự phân tích)")
        while True:
            try:
                label = input("nhãn> ").strip()
            except (EOFError, KeyboardInterrupt):
                break
            if label in ("q", "quit", "exit"):
                break
            if label == "a":
                print(render_report(session, analyze_snapshots(session.snapshots, scheme=sc)))
                continue
            if not label:
                continue
            try:
                session.snapshots.append(scanner.snapshot(targets_all, label))
            except KeyboardInterrupt:
                print("\nBỏ ảnh chụp dở.")
                continue
            except ElmError as exc:
                print(f"\nLỗi khi chụp: {exc}")
                continue
            session.save(path)
            print(f"  đã lưu ({sum(1 for s in session.snapshots if s.label == label)} lần '{label}')")
    finally:
        if scanner is not None:
            scanner.finish()
        elm.close()
    write_report(session, path)
    return path


def write_report(session: UdsSession, path: Path) -> str:
    report = render_report(session, analyze_snapshots(session.snapshots, scheme=session.sch))
    print(report)
    out = path.with_name(path.stem + "_report.txt")
    out.write_text(report + "\n", encoding="utf-8")
    print(f"\nĐã ghi báo cáo: {out}")
    return report


# --------------------------------------------------------------------------- phân tích ảnh chụp


@dataclass
class Candidate:
    dim: str  # nhóm nhãn: gear | brake | park | steer | belt | door | ...
    key: str  # "18:D123"
    kind: str  # byte | bit | word
    pos: int  # vị trí byte trong dữ liệu sau "62 <DID>" (word: byte đầu, big-endian)
    values: dict[str, list[int]]  # trạng thái -> các giá trị đã thấy
    score: float
    bit: int | None = None
    signed: bool = False
    note: str = ""
    scheme: Scheme = field(default=BMW, compare=False, repr=False)

    @property
    def ecu(self) -> int:
        return self.scheme.split_key(self.key)[0]

    @property
    def did(self) -> int:
        return self.scheme.split_key(self.key)[1]

    def describe(self) -> str:
        where = f"byte {self.pos}" if self.kind == "byte" else (
            f"byte {self.pos} bit {self.bit}" if self.kind == "bit" else
            f"byte {self.pos}-{self.pos + 1} ({'có dấu' if self.signed else 'không dấu'})")
        vals = ", ".join(f"{st}={'/'.join(_fmt_val(v, self.kind) for v in sorted(set(vs)))}"
                         for st, vs in self.values.items())
        sc = self.scheme
        hint = sc.hint(self.ecu)
        return (f"ECU {sc.ecu_label(self.ecu)}{f' {hint}' if hint else ''} · {sc.describe_id(self.did)} · {where} · "
                f"{vals} · điểm {self.score:.1f}")

    def poll_yaml(self, header: str = BMW_TESTER_HEADER) -> str | None:
        signal = SIGNAL_FOR_DIM.get(self.dim)
        if signal is None:
            return None
        base = self.scheme.poll_base(self.ecu, self.did, signal, self.pos, header)
        rep = {st: vs[0] for st, vs in self.values.items()}
        if self.dim == "gear":
            if self.kind != "byte":
                return None
            m = ", ".join(f'{v}: "{st.upper()}"' for st, v in sorted(rep.items(), key=lambda x: x[1]))
            return f"{base}, length: 1, map: {{ {m} }} }}"
        if self.dim in BOOL_STATES:
            on, off = BOOL_STATES[self.dim]
            if self.kind == "bit" and self.bit is not None and (rep[on] >> self.bit) & 1:
                return f"{base}, length: 1, bit: {self.bit} }}"
            if self.kind in ("bit", "byte"):
                return f'{base}, length: 1, map: {{ {rep[on]}: "true", {rep[off]}: "false" }} }}'
            return None
        if self.dim == "steer" and self.kind == "word":
            means = {st: statistics.fmean(vs) for st, vs in self.values.items()}
            sides = [s for s in ("left", "right") if s in means]
            sign = 1.0 if len(sides) < 2 or means["left"] > means["right"] else -1.0  # hợp đồng: DƯƠNG = trái
            signed = "true" if self.signed else "false"
            return f"{base}, length: 2, signed: {signed}, scale: {sign:.1f} }}   # TODO: đo hệ số scale (độ/bit)"
        return None


def _fmt_val(v: int, kind: str) -> str:
    return str(v) if kind == "word" else f"{v:02X}"  # byte/bit: giá trị cả byte dạng hex


def _group(snaps: Iterable[Snapshot]) -> dict[str, dict[str, list[Snapshot]]]:
    groups: dict[str, dict[str, list[Snapshot]]] = {}
    for s in snaps:
        dim, sep, state = s.label.strip().partition("_")
        if not sep or not dim or not state:
            continue
        dim = dim.lower()
        state = state.upper() if dim == "gear" else state.lower()
        groups.setdefault(dim, {}).setdefault(state, []).append(s)
    return groups


def analyze_snapshots(snaps: list[Snapshot], top: int = 5, scheme: Scheme | None = None) -> dict[str, list[Candidate]]:
    """Mỗi nhóm nhãn (cần >= 2 trạng thái) -> các ứng viên xếp theo điểm giảm dần.

    Một byte là ứng viên khi: KHÔNG đổi giữa các ảnh chụp cùng trạng thái (loại nhiễu, bộ đếm) và CÓ đổi giữa các
    trạng thái. Đủ mọi trạng thái khác nhau -> điểm cao; mỗi trạng thái đã chụp >= 2 lần -> cộng điểm (đáng tin hơn).
    Nhóm steer (liên tục): tìm word 16-bit có giá trị trung bình đơn điệu trái < giữa < phải (hoặc ngược lại).
    """
    sc = scheme or BMW
    out: dict[str, list[Candidate]] = {}
    for dim, states in _group(snaps).items():
        if len(states) < 2:
            continue
        repeated = all(len(v) >= 2 for v in states.values())
        members = [s for lst in states.values() for s in lst]
        keys = set(members[0].values)
        for s in members[1:]:
            keys &= set(s.values)
        cands: list[Candidate] = []
        for key in sorted(keys):
            if any(s.values.get(key) is None for s in members):
                continue
            vals = {st: [bytes.fromhex(s.values[key] or "") for s in lst] for st, lst in states.items()}
            lengths = {len(b) for lst in vals.values() for b in lst}
            if len(lengths) != 1:
                continue
            n = lengths.pop()
            found = (_word_candidates if dim == "steer" else _byte_candidates)(dim, key, vals, n, repeated)
            for c in found:
                c.scheme = sc
            cands += found
        expected = sc.expected_ecus.get(dim, set())
        cands.sort(key=lambda c: (-(c.score + (0.1 if c.ecu in expected else 0.0)), c.key, c.pos))
        out[dim] = cands[:top]
    return out


def _byte_candidates(dim: str, key: str, vals: dict[str, list[bytes]], n: int, repeated: bool) -> list[Candidate]:
    out: list[Candidate] = []
    for pos in range(n):
        per = {st: [b[pos] for b in lst] for st, lst in vals.items()}
        if any(len(set(v)) > 1 for v in per.values()):
            continue  # đổi ngay trong cùng một trạng thái -> nhiễu / bộ đếm
        rep = {st: v[0] for st, v in per.items()}
        distinct = len(set(rep.values()))
        if distinct < 2:
            continue
        full = distinct == len(rep)
        score = (2.0 if full else distinct / len(rep)) + (1.0 if repeated else 0.0)
        cand = Candidate(dim, key, "byte", pos, per, score)
        pair = BOOL_STATES.get(dim)
        if pair and pair[0] in rep and pair[1] in rep:
            diff = rep[pair[0]] ^ rep[pair[1]]
            bits = [k for k in range(8) if (diff >> k) & 1]
            if len(bits) == 1:  # đúng 1 bit đổi -> cờ bật/tắt, đáng tin hơn cả byte
                cand = Candidate(dim, key, "bit", pos, per, score + 0.5, bit=bits[0])
        out.append(cand)
    return out


def _word_candidates(dim: str, key: str, vals: dict[str, list[bytes]], n: int, repeated: bool) -> list[Candidate]:
    order = [s for s in STEER_ORDER if s in vals]
    if len(order) < 2:
        return []
    out: list[Candidate] = []
    for pos in range(n - 1):
        for signed in (True, False):
            per = {st: [int.from_bytes(b[pos:pos + 2], "big", signed=signed) for b in lst] for st, lst in vals.items()}
            means = [statistics.fmean(per[s]) for s in order]
            spread = max(max(v) - min(v) for v in per.values())
            steps = [b - a for a, b in zip(means, means[1:])]
            if not (all(x > 0 for x in steps) or all(x < 0 for x in steps)):
                continue
            gap = min(abs(x) for x in steps)
            if gap <= 3 * spread + 2:
                continue
            # tín hiệu thật: khoảng cách giữa các trạng thái lớn hơn hẳn dao động trong cùng trạng thái
            clarity = 0.1 * min(math.log10(gap / (spread + 1)), 5.0)
            score = 2.0 + (1.0 if repeated else 0.0) + (0.5 if len(order) == 3 else 0.0) + clarity
            out.append(Candidate(dim, key, "word", pos, {s: per[s] for s in order}, score, signed=signed))
            break  # đọc có dấu đã đạt thì không cần thử không dấu
    return out


STANDARD_POLL = (
    '{ pid: "0C" }',  # rpm
    '{ pid: "0D" }',  # speed_kph
    '{ pid: "5A", signal: accel_pct }',
    '{ pid: "49", signal: accel_pct, calib: [15.0, 80.0] }   # chỉ chạy khi xe không có 5A; calib: đo lại',
    '{ pid: "11", every: 5 }',
    '{ pid: "05", every: 20 }',
    '{ pid: "42", every: 20 }',
)


def render_vehicle_profile(session: UdsSession, results: dict[str, list[Candidate]], name: str) -> str:
    """Kết quả dò -> nội dung hồ sơ xe vehicles/<id>.yaml (dòng poll tốt nhất của mỗi tín hiệu + PID chuẩn).

    Tự nhận xe bằng `vin_pattern` = 8 ký tự đầu VIN (hãng + mã dòng xe): chỉ khớp đúng dòng xe đã dò, không khớp
    nhầm sang xe khác cùng hãng.
    """
    from .obd.vin import decode_vin

    sc = session.sch
    vin = (session.vin or "").upper()
    make = (decode_vin(vin) or {}).get("make") if len(vin) == 17 else None
    out = [
        f"# Hồ sơ xe tạo tự động từ phiên dò DID {session.created} ({session.did_count()} DID, "
        f"{len(session.snapshots)} ảnh chụp).",
        "# KIỂM CHỨNG trên xe trước khi dùng cho thử thách: đổi trạng thái thật và xem giá trị trên màn hình gateway.",
        "vehicle:",
        f"  name: {json.dumps(name, ensure_ascii=False)}",
    ]
    if make and make != "Unknown":
        out.append(f"  make: {json.dumps(make, ensure_ascii=False)}")
    if len(vin) == 17:
        out.append(f'  vin_pattern: "^{vin[:8]}"   # 8 ký tự đầu VIN {vin}: hãng + mã dòng xe')
    out += [
        f"  notes: {json.dumps(f'Tạo từ dò DID {session.created}. Hệ số góc lái (scale) cần đo lại.', ensure_ascii=False)}",
        "transport:",
        "  elm:",
        f'    protocol: "6"   # {sc.protocol_note}',
        "    mode: poll",
        "    poll:",
        *[f"      - {x}" for x in STANDARD_POLL],
    ]
    missing = []
    for dim in SIGNAL_FOR_DIM:
        cands = results.get(dim) or []
        line = cands[0].poll_yaml(session.header) if cands else None
        if line:
            out.append(f"      - {line}")
        else:
            missing.append(dim)
    if missing:
        out.append(f"      # chưa tìm thấy: {', '.join(missing)} — chụp thêm rồi tạo lại hồ sơ")
    fp = vehicle_fingerprint(session, results)
    if fp:
        at = out.index("transport:") - 1  # ngay trước "notes:"
        out[at:at] = ["  fingerprint:   # câu hỏi chỉ đọc mà xe này trả lời: tự nhận xe cả khi không đọc được VIN",
                      *[f"    - {x}" for x in fp]]
    return "\n".join(out) + "\n"


def vehicle_fingerprint(session: UdsSession, results: dict[str, list[Candidate]], limit: int = 4) -> list[str]:
    """Vân tay cho hồ sơ xe: các câu hỏi chứa tín hiệu tốt nhất (không trùng), độ dài phản hồi như lúc quét."""
    sc = session.sch
    out: list[str] = []
    seen: set[tuple[int, int]] = set()
    for dim in SIGNAL_FOR_DIM:
        cands = results.get(dim) or []
        if not cands or (cands[0].ecu, cands[0].did) in seen:
            continue
        ecu, did = cands[0].ecu, cands[0].did
        seen.add((ecu, did))
        data = session.dids.get(ecu, {}).get(did)
        if data is None:
            continue
        out.append(sc.fingerprint_yaml(ecu, did, len(data) // 2, session.header))
        if len(out) >= limit:
            break
    return out


def render_report(session: UdsSession, results: dict[str, list[Candidate]]) -> str:
    lines = [
        session.sch.report_title,
        f"Phiên: {session.created} · VIN: {session.vin or '?'} · {len(session.ecus)} ECU · "
        f"{session.did_count()} DID · {len(session.snapshots)} ảnh chụp",
    ]
    labels = Counter(s.label for s in session.snapshots)
    if labels:
        lines.append("Ảnh chụp: " + ", ".join(f"{k}×{v}" for k, v in sorted(labels.items())))
    if not results:
        lines.append("Chưa so sánh được: cần ít nhất 2 trạng thái của cùng một nhóm (ví dụ brake_on và brake_off).")
    yaml_lines: list[str] = []
    for dim, cands in results.items():
        signal = SIGNAL_FOR_DIM.get(dim, dim)
        lines.append(f"\n[{dim} -> {signal}]")
        if not cands:
            lines.append("  (không có ứng viên — chụp thêm, hoặc tín hiệu nằm ở ECU/dải DID chưa quét)")
            continue
        for i, c in enumerate(cands, 1):
            lines.append(f"  {i}. {c.describe()}")
        y = cands[0].poll_yaml(session.header)
        if y:
            yaml_lines.append(f"      - {y}")
    if yaml_lines:
        lines += [
            "",
            "Gợi ý thêm vào transport.elm.poll (hồ sơ xe thật) — CHỈ dùng sau khi kiểm chứng trên xe:",
            *yaml_lines,
        ]
    lines += [
        "",
        "Kiểm chứng: thêm dòng gợi ý vào một hồ sơ riêng, Start gateway, đổi trạng thái thật (về số, đạp phanh...)",
        "và xem giá trị trên màn hình OBD Gateway có đổi đúng không. Sai số N / phanh tay thì interlock mất tác dụng.",
    ]
    return "\n".join(lines)
