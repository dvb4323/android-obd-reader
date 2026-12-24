"""Interface chung cho mọi nguồn dữ liệu.

Thay cho interface `ObdDataSource` (connect/readSpeed/readRpm/...) của app Android: thay vì mỗi
tín hiệu một hàm đọc đồng bộ, transport chạy trong thread riêng và ĐẨY event ra `sink`.
"""

from __future__ import annotations

import logging
import threading
from abc import ABC, abstractmethod
from typing import Any, Callable

from ..models import LinkState, LinkStatus, Sink

log = logging.getLogger(__name__)


class Transport(ABC):
    kind = "base"

    def __init__(self) -> None:
        self._stop = threading.Event()
        self._thread: threading.Thread | None = None
        self.stats: dict[str, Any] = {}
        # Gọi khi thread transport chết vì lỗi KHÔNG lường trước (bug, thiếu thư viện...). App dùng để dừng cả
        # tiến trình với mã lỗi != 0 -> systemd (Restart=always) khởi động lại, thay vì chạy "sống mà như chết".
        self.on_fatal: Callable[[BaseException], None] | None = None
        self.fatal_error: str | None = None

    def start(self, sink: Sink) -> None:
        if self._thread is not None:
            raise RuntimeError("Transport đã chạy")
        self._stop.clear()
        self._thread = threading.Thread(target=self._safe_run, args=(sink,), name=f"transport-{self.kind}", daemon=True)
        self._thread.start()

    def _safe_run(self, sink: Sink) -> None:
        try:
            self._run(sink)
        except Exception as exc:  # noqa: BLE001 — không để thread chết im lặng
            if self.stopping and isinstance(exc, RuntimeError):  # event loop đã đóng khi đang shutdown: bình thường
                log.debug("Transport dừng: %s", exc)
                return
            log.exception("Transport %s bị lỗi không mong đợi", self.kind)
            self.fatal_error = f"{type(exc).__name__}: {exc}"
            try:
                sink(LinkStatus(LinkState.DOWN, f"crash: {exc}"))
            except RuntimeError:
                pass
            if self.on_fatal is not None and not self.stopping:
                try:
                    self.on_fatal(exc)
                except RuntimeError:  # event loop đã đóng
                    pass

    def stop(self, timeout: float = 5.0) -> None:
        self._stop.set()
        self._interrupt()
        if self._thread is not None:
            self._thread.join(timeout)
            if self._thread.is_alive():
                log.warning("Transport %s không dừng trong %.1fs", self.kind, timeout)
            self._thread = None

    @property
    def signal_names(self) -> list[str]:
        """Tên các tín hiệu transport tự đẩy ra (không qua DBC) — dùng để đặt cột cho CSV tín hiệu."""
        return []

    @property
    def stopping(self) -> bool:
        return self._stop.is_set()

    def _interrupt(self) -> None:
        """Ghi đè để gỡ các lệnh đang block (đóng socket...)."""

    def control(self, msg: dict[str, Any]) -> dict[str, Any]:
        raise ValueError(f"Transport '{self.kind}' không hỗ trợ lệnh '{msg.get('cmd')}'")

    @abstractmethod
    def _run(self, sink: Sink) -> None: ...
