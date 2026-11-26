"""Cấu hình dạng YAML -> dataclass có kiểu.

- Key lạ trong YAML sẽ báo lỗi ngay (bắt lỗi gõ sai tên key thay vì âm thầm bỏ qua).
- Đường dẫn tương đối (dbc, logging.dir, replay.path) được tính **theo thư mục chứa file config**.
"""

from __future__ import annotations

import dataclasses
import re
import types
import typing
from dataclasses import dataclass, field
from pathlib import Path
from typing import Any

import yaml


class ConfigError(ValueError):
    pass


# --------------------------------------------------------------------------- links / transports


@dataclass
class LinkConfig:
    """Kênh byte tới adapter ELM327.

    type:
      rfcomm -> Bluetooth Classic SPP. Cần `mac`. Python: socket AF_BLUETOOTH (Linux). Android: BluetoothSocket (UUID SPP).
      serial -> cổng serial: COMx (Windows, Bluetooth SPP đã pair) hoặc /dev/rfcomm0, /dev/ttyUSB0.
      tcp    -> host:port (ELM327-emulator, adapter WiFi 192.168.0.10:35000).
    """

    type: str = "rfcomm"
    mac: str = ""
    channel: int | str = 1  # số kênh RFCOMM, hoặc "auto" để thử 1..5
    port: str = ""
    baudrate: int = 38400
    host: str = "127.0.0.1"
    tcp_port: int = 35000
    connect_timeout_s: float = 10.0


@dataclass
class PollRequestConfig:
    """Một yêu cầu poll. Chọn MỘT trong hai: `pid` (Mode 01 chuẩn) hoặc `request` (tuỳ biến, ví dụ UDS 0x22)."""

    pid: str | None = None  # hex, ví dụ "0C"
    signal: str | None = None  # đổi tên tín hiệu chuẩn (ví dụ pid 49 -> accel_pct)
    every: int = 1  # chạy mỗi N vòng poll
    calib: list[float] | None = None  # [raw_at_0%, raw_at_100%] -> quy về 0..100
    # --- request tuỳ biến (Path B: xe có gateway) ---
    name: str | None = None
    header: str | None = None  # CAN ID gửi (ATSH), ví dụ "7E0"
    rx: str | None = None  # CAN ID nhận (ATCRA), mặc định ELM tự tính (+8)
    request: str | None = None  # ví dụ "22F010"
    response_prefix: str | None = None  # ví dụ "62F010"
    byte: int = 0  # offset trong payload sau prefix
    length: int = 1
    signed: bool = False
    scale: float = 1.0
    offset: float = 0.0
    bit: int | None = None  # nếu đặt -> giá trị bool của bit này
    map: dict[int, str] | None = None


def _default_poll() -> list[PollRequestConfig]:
    return [
        PollRequestConfig(pid="0C"),  # rpm
        PollRequestConfig(pid="0D"),  # speed_kph
        PollRequestConfig(pid="5A", signal="accel_pct"),  # relative accelerator pedal
        PollRequestConfig(pid="11", every=5),  # throttle
        PollRequestConfig(pid="05", every=20),  # coolant
        PollRequestConfig(pid="42", every=20),  # battery/module voltage
    ]


@dataclass
class ElmConfig:
    mode: str = "monitor"  # monitor | poll | hybrid
    protocol: str = "0"  # ATSP: "0" auto, "6" = ISO15765 CAN 11bit 500k (nên chốt sau Phase 0)
    timeout_ms: int = 200  # ATST (đơn vị 4ms)
    adaptive_timing: int = 1  # ATAT0/1/2
    fast_response: bool = True  # thêm số "1" sau PID -> ELM trả về ngay khi có ECU đầu tiên trả lời
    monitor_all: bool = False  # True: bỏ mọi filter, bắt toàn bộ bus (dùng khi reverse-engineer)
    monitor_ids: list[str] = field(default_factory=list)  # ID bổ sung (ngoài các ID trong DBC mapping)
    use_st_filters: str = "auto"  # auto | true | false (lệnh STFAP kiểu OBDLink/STN nếu adapter hỗ trợ)
    hybrid_monitor_ms: int = 400
    no_data_timeout_s: float = 3.0
    read_vehicle_info: bool = True  # đọc VIN + DTC khi kết nối
    reconnect_min_s: float = 1.0
    reconnect_max_s: float = 15.0
    poll: list[PollRequestConfig] = field(default_factory=_default_poll)
    link: LinkConfig = field(default_factory=LinkConfig)


@dataclass
class SocketCanConfig:
    interface: str = "socketcan"  # python-can interface: socketcan | slcan | gs_usb | virtual ...
    channel: str = "can0"
    bitrate: int | None = None  # chỉ cần cho slcan/gs_usb; socketcan cấu hình bằng `ip link`
    hw_filters: bool = True
    silence_timeout_s: float = 2.0


@dataclass
class ReplayConfig:
    path: str = ""
    speed: float = 1.0
    loop: bool = True


@dataclass
class SimulatorConfig:
    scenario: str = "demo"  # demo | idle
    noise_ids: int = 8  # số ID "rác" để giống bus thật


@dataclass
class TransportConfig:
    type: str = "elm"  # elm | socketcan | replay | simulator
    elm: ElmConfig = field(default_factory=ElmConfig)
    socketcan: SocketCanConfig = field(default_factory=SocketCanConfig)
    replay: ReplayConfig = field(default_factory=ReplayConfig)
    simulator: SimulatorConfig = field(default_factory=SimulatorConfig)


# --------------------------------------------------------------------------- decode / state


@dataclass
class SignalMapConfig:
    """Ánh xạ 1 tín hiệu trong DBC -> tên tín hiệu chuẩn của hợp đồng."""

    message: str
    signal: str
    scale: float = 1.0
    offset: float = 0.0
    invert: bool = False  # đảo dấu (ví dụ DBC quy ước phải dương, hợp đồng quy ước trái dương)
    map: dict[int, str] | None = None  # enum: raw -> "P"/"R"/"N"/"D"
    threshold: float | None = None  # analog -> bool (value >= threshold)
    # Giữ giá trị true thêm N giây sau lần true cuối — lọc nhấp nháy khi chỉ đọc được ĐÈN xi-nhan (~1,5 Hz)
    # thay vì công tắc. Ví dụ turn_left: { ..., hold_true_s: 0.8 }
    hold_true_s: float | None = None


@dataclass
class DecoderConfig:
    dbc: str | None = None
    signals: dict[str, SignalMapConfig] = field(default_factory=dict)


@dataclass
class StateConfig:
    stale_s: float = 0.5  # tín hiệu CAN quá thời gian này -> valid=false
    poll_stale_s: float = 2.5  # tín hiệu từ poll (chậm hơn)
    stale_overrides: dict[str, float] = field(default_factory=dict)
    engine_running_rpm: float = 350.0
    steer_rate_alpha: float = 0.3  # hệ số EMA khi tự tính tốc độ đánh lái


@dataclass
class InterlockConfig:
    # Đề tài: "chỉ hoạt động khi xe đang nổ máy và về số N". Xe số tự động ở P còn an toàn hơn (có chốt cơ khí) —
    # thêm "P" vào đây nếu GVHD đồng ý.
    allowed_gears: list[str] = field(default_factory=lambda: ["N"])
    max_speed_kph: float = 1.0
    require_gear: bool = True
    require_speed: bool = True
    require_engine_running: bool = True
    require_link: bool = True
    # Xe số tự động ở N KHÔNG có chốt cơ khí như P -> xe có thể trôi trên dốc. Bật khi đã đọc được phanh tay trên CAN.
    require_parking_brake: bool = False
    warn_rpm: float = 3000.0
    # "Fail nhanh, phục hồi chậm": báo KHÔNG an toàn ngay lập tức, nhưng chỉ báo an toàn trở lại khi mọi điều kiện
    # đạt liên tục recover_s giây -> tránh thử thách bị dừng/chạy liên tục khi tín hiệu chập chờn qua Bluetooth.
    recover_s: float = 1.0


@dataclass
class PublisherConfig:
    host: str = "0.0.0.0"
    port: int = 8765
    rate_hz: float = 30.0


@dataclass
class LoggingConfig:
    dir: str = "logs"
    candump: bool = True
    signals_csv: bool = False
    csv_hz: float = 10.0
    rotate_mb: float = 50.0
    keep_mb: float = 2000.0  # tổng dung lượng log tối đa; vượt thì xoá file CŨ nhất (0 = không giới hạn)
    min_free_mb: float = 200.0  # ổ đĩa còn ít hơn -> xoá log cũ; vẫn thiếu thì tạm ngừng ghi log (0 = tắt)
    label: str = ""
    level: str = "INFO"


@dataclass
class AppConfig:
    transport: TransportConfig = field(default_factory=TransportConfig)
    decoder: DecoderConfig = field(default_factory=DecoderConfig)
    state: StateConfig = field(default_factory=StateConfig)
    interlock: InterlockConfig = field(default_factory=InterlockConfig)
    publisher: PublisherConfig = field(default_factory=PublisherConfig)
    logging: LoggingConfig = field(default_factory=LoggingConfig)
    base_dir: str = "."  # được điền tự động = thư mục chứa file config

    def resolve_path(self, p: str | None) -> Path | None:
        if not p:
            return None
        path = Path(p)
        return path if path.is_absolute() else (Path(self.base_dir) / path).resolve()


# --------------------------------------------------------------------------- generic loader


def _convert(tp: Any, value: Any, where: str) -> Any:
    origin = typing.get_origin(tp)
    args = typing.get_args(tp)

    if tp is Any:
        return value
    if origin in (typing.Union, types.UnionType):
        if value is None and type(None) in args:
            return None
        errors = []
        for arg in args:
            if arg is type(None):
                continue
            try:
                return _convert(arg, value, where)
            except (ConfigError, TypeError, ValueError) as exc:
                errors.append(str(exc))
        raise ConfigError(f"{where}: giá trị {value!r} không hợp lệ ({'; '.join(errors)})")
    if dataclasses.is_dataclass(tp):
        if not isinstance(value, dict):
            raise ConfigError(f"{where}: cần một mapping, nhận {type(value).__name__}")
        return from_dict(tp, value, where)
    if origin is list:
        if not isinstance(value, list):
            raise ConfigError(f"{where}: cần một list")
        return [_convert(args[0], v, f"{where}[{i}]") for i, v in enumerate(value)]
    if origin is dict:
        if not isinstance(value, dict):
            raise ConfigError(f"{where}: cần một mapping")
        kt, vt = args
        return {_convert(kt, k, f"{where}.key"): _convert(vt, v, f"{where}.{k}") for k, v in value.items()}
    if tp is bool:
        if isinstance(value, bool):
            return value
        raise ConfigError(f"{where}: cần true/false")
    if tp is float:
        if isinstance(value, bool) or not isinstance(value, (int, float)):
            raise ConfigError(f"{where}: cần số")
        return float(value)
    if tp is int:
        if isinstance(value, bool):
            raise ConfigError(f"{where}: cần số nguyên")
        if isinstance(value, int):
            return value
        if isinstance(value, str) and value.strip().lstrip("-").isdigit():
            return int(value)
        raise ConfigError(f"{where}: cần số nguyên")
    if tp is str:
        if isinstance(value, (str, int, float)) and not isinstance(value, bool):
            return str(value)
        raise ConfigError(f"{where}: cần chuỗi")
    return value


def from_dict(cls: type, data: dict[str, Any], where: str = "config") -> Any:
    hints = typing.get_type_hints(cls)
    names = {f.name for f in dataclasses.fields(cls)}
    unknown = set(data) - names
    if unknown:
        raise ConfigError(f"{where}: key không hợp lệ {sorted(unknown)} (hợp lệ: {sorted(names)})")
    kwargs = {k: _convert(hints[k], v, f"{where}.{k}") for k, v in data.items()}
    try:
        return cls(**kwargs)
    except TypeError as exc:  # thiếu field bắt buộc
        raise ConfigError(f"{where}: {exc}") from exc


def load_config(path: str | Path | None) -> AppConfig:
    if path is None:
        return AppConfig()
    p = Path(path).resolve()
    if not p.exists():
        raise ConfigError(f"Không tìm thấy file config: {p}")
    try:
        raw = yaml.safe_load(p.read_text(encoding="utf-8")) or {}
    except yaml.YAMLError as exc:
        raise ConfigError(f"{p.name}: YAML sai cú pháp — {exc}") from None
    except UnicodeDecodeError as exc:
        raise ConfigError(f"{p.name}: file không phải UTF-8 ({exc})") from None
    if not isinstance(raw, dict):
        raise ConfigError(f"{p}: nội dung gốc phải là mapping")
    raw.pop("base_dir", None)
    cfg: AppConfig = from_dict(AppConfig, raw)
    cfg.base_dir = str(p.parent)
    validate(cfg)
    return cfg


_HEX = re.compile(r"^[0-9A-Fa-f]+$")


def _hex(where: str, value: str, lengths: tuple[int, ...] | None = None, even: bool = False) -> str:
    """Kiểm tra chuỗi hex trong config -> báo ConfigError rõ ràng thay vì ValueError lúc chạy."""
    v = str(value).replace(" ", "")
    if not v or not _HEX.fullmatch(v):
        raise ConfigError(f"{where}: '{value}' không phải số hex")
    if lengths and len(v) not in lengths:
        raise ConfigError(f"{where}: '{value}' phải dài {' hoặc '.join(map(str, lengths))} ký tự hex")
    if even and len(v) % 2:
        raise ConfigError(f"{where}: '{value}' phải có số ký tự hex chẵn (mỗi byte 2 ký tự)")
    return v


def _positive(where: str, value: float, allow_zero: bool = False) -> None:
    if value < 0 or (value == 0 and not allow_zero):
        raise ConfigError(f"{where} phải {'>= 0' if allow_zero else '> 0'} (đang là {value})")


def validate(cfg: AppConfig) -> None:
    from .contract import GEAR_VALUES
    from .obd.pids import PIDS

    t = cfg.transport
    if t.type not in {"elm", "socketcan", "replay", "simulator"}:
        raise ConfigError(f"transport.type không hợp lệ: {t.type}")
    if t.elm.mode not in {"monitor", "poll", "hybrid"}:
        raise ConfigError(f"transport.elm.mode không hợp lệ: {t.elm.mode}")
    if t.elm.link.type not in {"rfcomm", "serial", "tcp"}:
        raise ConfigError(f"transport.elm.link.type không hợp lệ: {t.elm.link.type}")
    if t.elm.use_st_filters not in {"auto", "true", "false"}:
        raise ConfigError("transport.elm.use_st_filters phải là auto | true | false")
    for i, x in enumerate(t.elm.monitor_ids):
        if int(_hex(f"transport.elm.monitor_ids[{i}]", x, lengths=tuple(range(1, 9))), 16) > 0x1FFFFFFF:
            raise ConfigError(f"transport.elm.monitor_ids[{i}]: {x} vượt quá CAN ID 29-bit")
    for i, req in enumerate(t.elm.poll):
        where = f"transport.elm.poll[{i}]"
        if (req.pid is None) == (req.request is None):
            raise ConfigError(f"{where}: cần đúng một trong 'pid' hoặc 'request'")
        if req.pid is not None:
            pid = int(_hex(f"{where}.pid", req.pid, lengths=(1, 2)), 16)
            if pid not in PIDS:
                raise ConfigError(f"{where}.pid {req.pid}: chưa có trong obd/pids.py (có: {[f'{p:02X}' for p in PIDS]})")
        if req.request is not None:
            if not (req.name or req.signal):
                raise ConfigError(f"{where}: request tuỳ biến cần 'name' (tên tín hiệu)")
            _hex(f"{where}.request", req.request, even=True)
        if req.header is not None:
            _hex(f"{where}.header", req.header, lengths=(3, 6, 8))
        if req.rx is not None:
            _hex(f"{where}.rx", req.rx, lengths=(3, 8))
        if req.response_prefix is not None:
            _hex(f"{where}.response_prefix", req.response_prefix, even=True)
        if req.every < 1:
            raise ConfigError(f"{where}: every phải >= 1")
        if not 1 <= req.length <= 8 or req.byte < 0:
            raise ConfigError(f"{where}: cần byte >= 0 và 1 <= length <= 8")
        if req.bit is not None and not 0 <= req.bit < 8 * req.length:
            raise ConfigError(f"{where}: bit phải trong [0, {8 * req.length - 1}]")
        if req.calib is not None and (len(req.calib) != 2 or req.calib[0] == req.calib[1]):
            raise ConfigError(f"{where}: calib phải là [raw_khi_nhả, raw_khi_đạp_hết] với 2 số khác nhau")
    if t.type == "replay" and not t.replay.path:
        raise ConfigError("transport.replay.path là bắt buộc khi type=replay")
    _positive("transport.elm.hybrid_monitor_ms", t.elm.hybrid_monitor_ms)
    for name, m in cfg.decoder.signals.items():
        if m.hold_true_s is not None:
            _positive(f"decoder.signals.{name}.hold_true_s", m.hold_true_s, allow_zero=True)
    _positive("state.stale_s", cfg.state.stale_s)
    _positive("state.poll_stale_s", cfg.state.poll_stale_s)
    il = cfg.interlock
    bad = [g for g in il.allowed_gears if g.upper() not in GEAR_VALUES or g.upper() == "UNKNOWN"]
    if bad or not il.allowed_gears:
        raise ConfigError(f"interlock.allowed_gears không hợp lệ: {il.allowed_gears} (chọn trong P R N D S L M)")
    _positive("interlock.recover_s", il.recover_s, allow_zero=True)
    if cfg.publisher.rate_hz <= 0 or cfg.publisher.rate_hz > 200:
        raise ConfigError("publisher.rate_hz phải trong (0, 200]")
    if not 0 <= cfg.publisher.port <= 65535:
        raise ConfigError("publisher.port phải trong [0, 65535]")
    _positive("logging.rotate_mb", cfg.logging.rotate_mb)
    _positive("logging.keep_mb", cfg.logging.keep_mb, allow_zero=True)
    _positive("logging.min_free_mb", cfg.logging.min_free_mb, allow_zero=True)
    _positive("logging.csv_hz", cfg.logging.csv_hz)
