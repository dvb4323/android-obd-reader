"""Thư viện HỒ SƠ XE (vehicles/*.yaml) — một app cho nhiều hãng xe, giống app đi kèm adapter OBD.

Mỗi file mô tả MỘT dòng xe: cách đọc tín hiệu (protocol, PID/DID cần poll, DBC + mapping) và luật TỰ NHẬN XE theo
VIN. Hồ sơ adapter (config/*.yaml) giữ phần không phụ thuộc xe: Bluetooth, WebSocket, log, interlock (an toàn).

    vehicle:
      name: "BMW đời F/G (X3 F25/G01...)"   # bắt buộc
      make: BMW
      wmi: ["WBA", "5UX"]                   # 3 ký tự đầu VIN -> tự nhận
      years: [2011, 2030]                   # tuỳ chọn: năm model (ký tự 10 của VIN)
      vin_pattern: "^WBAXY1C5"              # tuỳ chọn: regex cụ thể hơn wmi (có thì wmi bị bỏ qua)
      fingerprint:                          # tuỳ chọn: câu hỏi CHỈ ĐỌC xác nhận đúng dòng xe (vân tay)
        - { header: "7E1", request: "2181", length: 3 }
    transport:
      elm: { protocol: "6", mode: poll, poll: [ ... ] }
    decoder: { dbc: ../dbc/xe.dbc, signals: { ... } }

Thêm xe mới = thêm 1 file (Android: nút "Nhập hồ sơ xe" hoặc `adb push`), KHÔNG cần build lại APK.
Bản Kotlin: android/core/.../vehicle/Vehicles.kt (cùng luật chấm điểm).

TỰ NHẬN XE = VIN + VÂN TAY. VIN chỉ chắc chắn cho biết HÃNG (WMI); ký tự 4-8 mỗi hãng mã hoá một kiểu, nên VIN
không đủ để phân biệt hai dòng xe cùng nhà máy, và có xe không trả lời 09 02. Vân tay = vài câu hỏi chỉ đọc mà
chỉ đúng dòng xe đó trả lời dương tính (hồ sơ tạo từ phiên dò tự có). An toàn khi hỏi một chiếc xe CHƯA BIẾT:
  - VIN đọc được và KHÔNG khớp luật VIN của hồ sơ -> không hỏi gì;
  - VIN khớp -> hỏi mọi câu (kể cả kiểu hãng: 6F1 + địa chỉ BMW, 750 + địa chỉ Toyota);
  - không có VIN (hoặc hồ sơ không có luật VIN) -> CHỈ hỏi ECU chẩn đoán chuẩn ISO 15765-4 (7E0..7E7 -> 7E8..7EF),
    các ID mọi xe OBD-II dành riêng cho chẩn đoán, nên không trùng message thật trên bus.
Mọi câu hỏi đi qua Elm327.query (whitelist chỉ-đọc).
"""

from __future__ import annotations

import logging
import re
from dataclasses import dataclass
from pathlib import Path
from typing import Any

from .config import (
    AppConfig,
    ConfigError,
    FingerprintProbeConfig,
    VehicleConfig,
    from_dict,
    load_config,
    read_vehicle_overlay,
    validate_vehicle,
)
from .obd.vin import resolve_model_year

log = logging.getLogger(__name__)

AUTO = "auto"  # chọn hồ sơ theo VIN + vân tay đọc được
GENERIC = "generic"  # không ghép hồ sơ xe: chỉ PID OBD chuẩn của hồ sơ adapter

NEGATIVE = "-"  # kết quả vân tay: ECU trả lời "không có" (NRC 11/12/31) hoặc phản hồi sai tiền tố
MAX_PROBES = 32  # tổng số câu hỏi vân tay mỗi lần kết nối (mọi hồ sơ cộng lại)
_DECISIVE_NRC = {0x11, 0x12, 0x31}  # service / sub-function / LID-DID không hỗ trợ = chắc chắn không phải xe này


def _norm_vin(vin: str | None) -> str | None:
    return vin.upper() if vin and len(vin) == 17 else None


def _has_vin_rules(v: VehicleConfig) -> bool:
    return bool(v.vin_pattern or v.wmi)


def probe_rx(p: FingerprintProbeConfig) -> str:
    """CAN ID nhận phản hồi: khai báo, hoặc header + 8 (ECU chẩn đoán 11-bit)."""
    return (p.rx or f"{int(p.header, 16) + 8:03X}").upper()


def probe_key(p: FingerprintProbeConfig) -> str:
    """Khoá kết quả của một câu hỏi (header|rx|ext_addr|ext_rx|request) — hai hồ sơ hỏi cùng câu thì chỉ gửi một lần."""
    return "|".join([p.header.upper(), probe_rx(p), (p.ext_addr or "").upper(), (p.ext_rx or "").upper(),
                     p.request.replace(" ", "").upper()])


def is_standard_probe(p: FingerprintProbeConfig) -> bool:
    """Câu hỏi tới ECU chẩn đoán chuẩn ISO 15765-4 (7E0..7E7, trả lời +8, không địa chỉ mở rộng): gửi được tới xe chưa
    biết hãng vì mọi xe OBD-II dành các ID này cho chẩn đoán."""
    if p.ext_addr is not None or len(p.header) != 3:
        return False
    h = int(p.header, 16)
    return 0x7E0 <= h <= 0x7E7 and int(probe_rx(p), 16) == h + 8


def _vin_score(v: VehicleConfig, vin: str | None) -> int:
    """Phần điểm VIN (không tính vân tay): vin_pattern khớp = 4, wmi khớp = 2, không khớp / không VIN = 0."""
    if vin is None or not _has_vin_rules(v):
        return 0
    if v.vin_pattern:
        return 4 if re.search(v.vin_pattern, vin) else 0
    return 2 if vin[:3] in {w.upper() for w in v.wmi} else 0


def _years_ok(v: VehicleConfig, vin: str | None) -> bool:
    if vin is None or not v.years:
        return True  # không VIN thì không kiểm được năm
    year = resolve_model_year(vin)
    if year is None:
        return True  # VIN không ghi năm (BMW sản xuất ở châu Âu để "0" ở ký tự 10): không kiểm được, không loại
    return v.years[0] <= year <= v.years[1]


def sendable_probes(v: VehicleConfig, vin: str | None) -> list[FingerprintProbeConfig]:
    """Câu hỏi vân tay của hồ sơ `v` được phép gửi tới xe có `vin` (None = chưa đọc được) — xem docstring module."""
    vin = _norm_vin(vin)
    if vin is not None and _has_vin_rules(v):
        if not _vin_score(v, vin) or not _years_ok(v, vin):
            return []  # VIN nói rõ không phải xe này -> không hỏi
        return list(v.fingerprint)
    return [p for p in v.fingerprint if is_standard_probe(p)]


def probes_to_send(vehicles: list[VehicleConfig], vin: str | None) -> list[FingerprintProbeConfig]:
    """Gộp câu hỏi vân tay của mọi hồ sơ (bỏ trùng, tối đa MAX_PROBES) cho xe có `vin`."""
    out: list[FingerprintProbeConfig] = []
    seen: set[str] = set()
    for v in vehicles:
        for p in sendable_probes(v, vin):
            k = probe_key(p)
            if k in seen:
                continue
            if len(out) >= MAX_PROBES:
                log.warning("Quá %d câu hỏi vân tay -> bỏ bớt (hồ sơ %s)", MAX_PROBES, v.name)
                return out
            seen.add(k)
            out.append(p)
    return out


def fingerprint_verdict(v: VehicleConfig, vin: str | None, results: dict[str, str] | None) -> bool | None:
    """True = mọi câu hỏi được phép gửi đều đúng; False = có câu sai (không hỗ trợ / sai độ dài); None = chưa kết luận
    (không có vân tay, chưa hỏi, hoặc có câu không ai trả lời)."""
    if results is None:
        return None
    probes = sendable_probes(v, vin)
    if not probes:
        return None
    unknown = False
    for p in probes:
        r = results.get(probe_key(p))
        if r is None:
            unknown = True
        elif r == NEGATIVE or (p.length is not None and len(r) // 2 != p.length):
            return False
    return None if unknown else True


def match_score(v: VehicleConfig, vin: str | None, probes: dict[str, str] | None = None) -> int:
    """Điểm tự nhận xe, 0 = không khớp. VIN: vin_pattern khớp = 4, wmi khớp = 2 (có vin_pattern thì CHỈ xét pattern:
    hồ sơ dò riêng một chiếc X3 không nhận nhầm sang BMW khác). Vân tay đúng +3, sai -> 0 (dù VIN khớp).
    Khai báo years: năm theo VIN ngoài khoảng -> 0, trong khoảng +1; VIN không ghi năm (BMW châu Âu) -> không cộng, không loại. Hồ sơ có luật VIN mà VIN đọc được không khớp -> 0
    (VIN mạnh hơn vân tay). Không đọc được VIN: chỉ còn vân tay (câu hỏi ECU chuẩn).

    `probes` = kết quả vân tay ({probe_key: hex dữ liệu | NEGATIVE}); None = chưa hỏi (chỉ xét VIN như trước)."""
    vin = _norm_vin(vin)
    fp = fingerprint_verdict(v, vin, probes)
    if fp is False:
        return 0
    score = _vin_score(v, vin)
    if vin is not None and _has_vin_rules(v) and score == 0:
        return 0
    if fp:
        score += 3
    if score == 0 or not _years_ok(v, vin):
        return 0
    if vin is not None and v.years and resolve_model_year(vin) is not None:
        score += 1  # chỉ cộng khi VIN thật sự ghi năm
    return score


@dataclass
class VehicleProfile:
    id: str  # tên file không đuôi
    path: Path
    vehicle: VehicleConfig | None  # None = file lỗi (xem `error`)
    error: str | None = None

    @property
    def name(self) -> str:
        return self.vehicle.name if self.vehicle else self.id

    def describe(self) -> str:
        if self.vehicle is None:
            return f"{self.id}: LỖI — {self.error}"
        v = self.vehicle
        rules = []
        if v.vin_pattern:
            rules.append(f"VIN ~ {v.vin_pattern}")
        elif v.wmi:
            rules.append("WMI " + "/".join(v.wmi))
        if v.fingerprint:
            rules.append(f"vân tay {len(v.fingerprint)} câu hỏi")
        if rules and v.years:  # chỉ có years thì không tự nhận được (match_score = 0) -> không ghi "tự nhận"
            rules.append(f"{v.years[0]}–{v.years[1]}")
        return f"{self.id}: {v.name}" + (f"  [tự nhận: {', '.join(rules)}]" if rules else "  [chỉ chọn tay]")


def read_profile(path: Path) -> VehicleProfile:
    try:
        raw = read_vehicle_overlay(path)
        v: VehicleConfig = from_dict(VehicleConfig, raw["vehicle"], "vehicle")
        validate_vehicle(v)
        return VehicleProfile(path.stem, path, v)
    except ConfigError as exc:
        return VehicleProfile(path.stem, path, None, str(exc))


class VehicleLibrary:
    def __init__(self, directory: str | Path):
        self.dir = Path(directory)

    def profiles(self) -> list[VehicleProfile]:
        if not self.dir.is_dir():
            return []
        return [read_profile(p) for p in sorted(self.dir.glob("*.yaml"))]

    def get(self, vehicle_id: str) -> VehicleProfile | None:
        p = self.dir / f"{vehicle_id}.yaml"
        return read_profile(p) if p.is_file() else None

    def match(self, vin: str | None, probes: dict[str, str] | None = None) -> VehicleProfile | None:
        """Hồ sơ khớp nhất theo VIN + vân tay (điểm cao nhất, hoà thì theo tên file), None nếu không hồ sơ nào khớp."""
        best: tuple[int, str, VehicleProfile] | None = None
        for prof in self.profiles():
            if prof.vehicle is None:
                continue
            s = match_score(prof.vehicle, vin, probes)
            if s and (best is None or (-s, prof.id) < (-best[0], best[1])):
                best = (s, prof.id, prof)
        return best[2] if best else None

    def resolve(self, choice: str | None) -> Path | None:
        """Tên hồ sơ (id), đường dẫn file, hoặc None/"generic" -> đường dẫn để ghép (None = không ghép)."""
        if not choice or choice == GENERIC:
            return None
        p = Path(choice)
        if p.suffix == ".yaml" and p.is_file():
            return p
        prof = self.get(choice)
        if prof is None:
            known = ", ".join(x.id for x in self.profiles()) or "(trống)"
            raise ConfigError(f"Không có hồ sơ xe '{choice}' trong {self.dir} (có: {known})")
        return prof.path

    def fingerprinted(self) -> list[VehicleConfig]:
        """Hồ sơ hợp lệ có vân tay (theo thứ tự tên file) — danh sách để transport / identify() hỏi xe."""
        return [p.vehicle for p in self.profiles() if p.vehicle is not None and p.vehicle.fingerprint]

    def check(self, base: str | Path) -> dict[str, str | None]:
        """Ghép thử MỌI hồ sơ xe lên hồ sơ adapter `base` -> {id: None nếu hợp lệ, hoặc thông báo lỗi}."""
        out: dict[str, str | None] = {}
        for prof in self.profiles():
            try:
                load_config(base, prof.path)
                out[prof.id] = None
            except ConfigError as exc:
                out[prof.id] = str(exc)
        return out


def run_probes(elm: Any, probes: list[FingerprintProbeConfig]) -> dict[str, str]:
    """Gửi các câu hỏi vân tay -> {probe_key: hex dữ liệu sau tiền tố | NEGATIVE}. Không ai trả lời / NRC khác
    (đang bận, điều kiện chưa đúng...) -> không ghi gì (chưa kết luận). Mất kết nối adapter (ElmTimeout) -> ném lên."""
    from .elm.protocol import ElmError, ElmNoData, ElmTimeout, NegativeResponse

    results: dict[str, str] = {}
    try:
        for p in probes:
            req = p.request.replace(" ", "").upper()
            raw = bytes.fromhex(req)
            prefix = bytes([raw[0] + 0x40]) + raw[1:]
            rx = probe_rx(p)
            try:
                elm.set_receive_address(rx)
                resp = elm.query(req, header=p.header.upper(),
                                 ext_addr=int(p.ext_addr, 16) if p.ext_addr else None,
                                 ext_rx=int(p.ext_rx, 16) if p.ext_rx else None)
            except NegativeResponse as exc:
                if exc.nrc in _DECISIVE_NRC:
                    results[probe_key(p)] = NEGATIVE
                continue
            except ElmTimeout:
                raise
            except (ElmNoData, ElmError):
                continue
            payload = resp.get(int(rx, 16)) or next(iter(resp.values()), b"")
            results[probe_key(p)] = payload[len(prefix):].hex().upper() if payload.startswith(prefix) else NEGATIVE
    finally:
        try:  # trả ELM về OBD chuẩn (tắt CEA, bỏ bộ lọc nhận) cho phần còn lại của phiên
            elm.set_extended_address(None)
            elm.set_receive_address(None)
        except ElmError:
            pass
    if probes:
        log.info("Vân tay xe: %d/%d câu có kết quả", len(results), len(probes))
    return results


def identify(cfg: AppConfig, lib: VehicleLibrary | None = None) -> tuple[str | None, dict[str, str]]:
    """Kết nối adapter theo hồ sơ `cfg`, đọc VIN (09 02) + hỏi vân tay các hồ sơ trong `lib` rồi ngắt — dùng cho
    `--vehicle auto`. Lỗi kết nối -> (None, {})."""
    if cfg.transport.type != "elm":
        return None, {}
    from .elm.link import make_link
    from .elm.protocol import Elm327, ElmError

    e = cfg.transport.elm
    try:
        link = make_link(e.link)
        link.open()
    except OSError as exc:
        log.warning("Không kết nối được adapter để nhận xe: %s", exc)
        return None, {}
    elm = Elm327(link)
    vin: str | None = None
    try:
        elm.initialize(protocol=e.protocol, timeout_ms=e.timeout_ms, adaptive=e.adaptive_timing)
        elm.ensure_protocol()
        try:
            vin = elm.read_vin()
        except ElmError as exc:
            log.info("Không đọc được VIN (%s) -> chỉ dựa vào vân tay", exc)
        probes = run_probes(elm, probes_to_send(lib.fingerprinted(), vin)) if lib is not None else {}
        return vin, probes
    except (ElmError, OSError) as exc:
        log.warning("Không nhận được xe: %s", exc)
        return vin, {}
    finally:
        elm.close()


def read_vin(cfg: AppConfig) -> str | None:
    """Kết nối adapter theo hồ sơ `cfg`, đọc VIN (09 02) rồi ngắt. Lỗi -> None."""
    if cfg.transport.type != "elm":
        return None
    from .elm.link import make_link
    from .elm.protocol import Elm327, ElmError

    e = cfg.transport.elm
    try:
        link = make_link(e.link)
        link.open()
    except OSError as exc:
        log.warning("Không kết nối được adapter để đọc VIN: %s", exc)
        return None
    elm = Elm327(link)
    try:
        elm.initialize(protocol=e.protocol, timeout_ms=e.timeout_ms, adaptive=e.adaptive_timing)
        elm.ensure_protocol()
        return elm.read_vin()
    except (ElmError, OSError) as exc:
        log.warning("Không đọc được VIN: %s", exc)
        return None
    finally:
        elm.close()


def unique_path(directory: Path, base_id: str) -> Path:
    """vehicles/<id>.yaml chưa tồn tại (thêm _2, _3... nếu trùng) — không bao giờ ghi đè hồ sơ đã có."""
    p = directory / f"{base_id}.yaml"
    n = 2
    while p.exists():
        p = directory / f"{base_id}_{n}.yaml"
        n += 1
    return p


def slugify(name: str) -> str:
    """"BMW X3 của tôi" -> "bmw_x3_cua_toi" (tên file hồ sơ xe)."""
    import unicodedata

    s = unicodedata.normalize("NFKD", name.replace("đ", "d").replace("Đ", "D"))
    s = "".join(c for c in s if not unicodedata.combining(c)).lower()
    s = re.sub(r"[^a-z0-9]+", "_", s).strip("_")
    return s[:48] or "xe"
