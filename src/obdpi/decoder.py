"""CAN frame -> tín hiệu chuẩn, dựa trên file DBC + bảng ánh xạ trong config.

Tách "DBC" (mô tả bit/byte của xe, kết quả reverse-engineer) khỏi "mapping" (tên chuẩn của hợp đồng)
=> khi đổi xe chỉ cần đổi DBC + mapping, UI của teammate không phải sửa gì.
"""

from __future__ import annotations

import logging
from pathlib import Path
from typing import Any

import cantools

from .config import ConfigError, SignalMapConfig
from .contract import coerce
from .models import CanFrame, SignalUpdate

log = logging.getLogger(__name__)


class CanDecoder:
    def __init__(self, dbc_path: Path, mappings: dict[str, SignalMapConfig]):
        if not dbc_path.exists():
            raise ConfigError(f"Không tìm thấy DBC: {dbc_path}")
        self.dbc_path = dbc_path
        try:
            self.db = cantools.database.load_file(str(dbc_path), strict=False)
        except Exception as exc:  # noqa: BLE001 — cantools có nhiều loại lỗi parse khác nhau
            raise ConfigError(f"DBC {dbc_path.name} lỗi cú pháp: {exc}") from None
        self._last_true: dict[str, float] = {}  # canonical -> ts lần cuối true (cho hold_true_s)
        self._by_id: dict[int, tuple[Any, list[tuple[str, SignalMapConfig]]]] = {}
        names = [m.name for m in self.db.messages]
        for canonical, m in mappings.items():
            try:
                msg = self.db.get_message_by_name(m.message)
            except KeyError:
                raise ConfigError(
                    f"decoder.signals.{canonical}: DBC {dbc_path.name} không có message '{m.message}' (có: {names})"
                ) from None
            if m.signal not in {s.name for s in msg.signals}:
                raise ConfigError(
                    f"decoder.signals.{canonical}: message {m.message} không có signal '{m.signal}' "
                    f"(có: {[s.name for s in msg.signals]})"
                )
            self._by_id.setdefault(msg.frame_id, (msg, []))[1].append((canonical, m))
        self.decode_errors = 0
        self.dlc_mismatch: dict[int, tuple[int, int]] = {}  # id -> (DLC nhận, DLC trong DBC)
        log.info("Decoder: %d tín hiệu từ %d message (%s)", len(mappings), len(self._by_id), dbc_path.name)

    @property
    def wanted_ids(self) -> list[int]:
        """Các CAN ID cần nghe — dùng để cấu hình filter trên adapter (giảm tải Bluetooth)."""
        return sorted(self._by_id)

    def decode(self, frame: CanFrame) -> list[SignalUpdate]:
        entry = self._by_id.get(frame.arb_id)
        if entry is None:
            return []
        msg, maps = entry
        if len(frame.data) < msg.length:
            self.decode_errors += 1
            if frame.arb_id not in self.dlc_mismatch:
                self.dlc_mismatch[frame.arb_id] = (len(frame.data), msg.length)
                log.warning("ID %s: frame có %d byte nhưng DBC (%s) khai báo %d byte -> bỏ qua. Kiểm tra lại DBC/log.",
                            frame.id_hex(), len(frame.data), msg.name, msg.length)
            return []
        try:
            # allow_truncated=False: frame thiếu byte so với DBC (dòng hỏng qua Bluetooth) bị loại,
            # không decode một phần -> tránh giá trị "nhảy" giả trên UI.
            values = msg.decode(frame.data, decode_choices=False, scaling=True, allow_truncated=False)
        except Exception:  # noqa: BLE001 — frame lỗi/không khớp DLC: đếm và bỏ qua
            self.decode_errors += 1
            return []
        out: list[SignalUpdate] = []
        source = f"can:{frame.id_hex()}"
        for canonical, m in maps:
            raw = values.get(m.signal)
            if raw is None:
                continue
            value = self.transform(canonical, m, raw)
            if m.hold_true_s and isinstance(value, bool):
                value = self._hold(canonical, value, frame.ts, m.hold_true_s)
            out.append(SignalUpdate(canonical, value, frame.ts, source))
        return out

    def _hold(self, canonical: str, value: bool, ts: float, hold_s: float) -> bool:
        """Đèn xi-nhan nhấp nháy on/off ~1,5 Hz -> giữ true thêm hold_s sau lần sáng cuối = "đang bật xi-nhan"."""
        if value:
            self._last_true[canonical] = ts
            return True
        last = self._last_true.get(canonical)
        return last is not None and 0 <= ts - last < hold_s

    @staticmethod
    def transform(canonical: str, m: SignalMapConfig, raw: Any) -> Any:
        if m.map is not None:
            return m.map.get(int(raw), "UNKNOWN")
        v = float(raw) * m.scale + m.offset
        if m.invert:
            v = -v
        if m.threshold is not None:
            return v >= m.threshold
        return coerce(canonical, v)
