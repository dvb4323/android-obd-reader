"""Thư viện HỒ SƠ XE (vehicles/*.yaml) — một app cho nhiều hãng xe, giống app đi kèm adapter OBD.

Mỗi file mô tả MỘT dòng xe: cách đọc tín hiệu (protocol, PID/DID cần poll, DBC + mapping) và luật TỰ NHẬN XE theo
VIN. Hồ sơ adapter (config/*.yaml) giữ phần không phụ thuộc xe: Bluetooth, WebSocket, log, interlock (an toàn).

    vehicle:
      name: "BMW đời F/G (X3 F25/G01...)"   # bắt buộc
      make: BMW
      wmi: ["WBA", "5UX"]                   # 3 ký tự đầu VIN -> tự nhận
      years: [2011, 2030]                   # tuỳ chọn: năm model (ký tự 10 của VIN)
      vin_pattern: "^WBAXY1C5"              # tuỳ chọn: regex cụ thể hơn wmi (có thì wmi bị bỏ qua)
    transport:
      elm: { protocol: "6", mode: poll, poll: [ ... ] }
    decoder: { dbc: ../dbc/xe.dbc, signals: { ... } }

Thêm xe mới = thêm 1 file (Android: nút "Nhập hồ sơ xe" hoặc `adb push`), KHÔNG cần build lại APK.
Bản Kotlin: android/core/.../vehicle/Vehicles.kt (cùng luật chấm điểm).
"""

from __future__ import annotations

import logging
import re
from dataclasses import dataclass
from pathlib import Path

from .config import AppConfig, ConfigError, VehicleConfig, from_dict, load_config, read_vehicle_overlay, validate_vehicle
from .obd.vin import resolve_model_year

log = logging.getLogger(__name__)

AUTO = "auto"  # chọn hồ sơ theo VIN đọc được
GENERIC = "generic"  # không ghép hồ sơ xe: chỉ PID OBD chuẩn của hồ sơ adapter


def match_score(v: VehicleConfig, vin: str | None) -> int:
    """Điểm khớp VIN: 0 = không khớp. vin_pattern khớp = 4, wmi khớp = 2; khai báo years và năm khớp +1
    (pattern luôn thắng hồ sơ cả hãng, kể cả khi hồ sơ hãng có years).

    Có vin_pattern thì CHỈ xét pattern: hồ sơ dò riêng cho một chiếc X3 không được tự nhận nhầm sang BMW khác.
    """
    if not vin or len(vin) != 17:
        return 0
    vin = vin.upper()
    if v.vin_pattern:
        if not re.search(v.vin_pattern, vin):
            return 0
        score = 4
    elif v.wmi and vin[:3] in {w.upper() for w in v.wmi}:
        score = 2
    else:
        return 0
    if v.years:
        year = resolve_model_year(vin)
        if year is None or not v.years[0] <= year <= v.years[1]:
            return 0
        score += 1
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

    def match(self, vin: str | None) -> VehicleProfile | None:
        """Hồ sơ khớp VIN nhất (điểm cao nhất, hoà thì theo tên file), None nếu không hồ sơ nào khớp."""
        best: tuple[int, str, VehicleProfile] | None = None
        for prof in self.profiles():
            if prof.vehicle is None:
                continue
            s = match_score(prof.vehicle, vin)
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


def read_vin(cfg: AppConfig) -> str | None:
    """Kết nối adapter theo hồ sơ `cfg`, đọc VIN (09 02) rồi ngắt — dùng cho `--vehicle auto`. Lỗi -> None."""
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
