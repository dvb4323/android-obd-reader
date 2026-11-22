"""Interface chung cho mọi nguồn dữ liệu.

Thay cho interface `ObdDataSource` (connect/readSpeed/readRpm/...) của app Android: thay vì mỗi
tín hiệu một hàm đọc đồng bộ, transport chạy trong thread riêng và ĐẨY event ra `sink`.
"""

from __future__ import annotations

import logging
import threading
from abc import ABC, abstractmethod
from typing import Any

from ..models import LinkState, LinkStatus, Sink

log = logging.getLogger(__name__)


class Transport(ABC):
    kind = "base"

    def __init__(self) -> None:
        self._stop = threading.Event()
        self._thread: threading.Thread | None = None
        self.stats: dict[str, Any] = {}

    def start(self, sink: Sink) -> None:
        if self._thread is not None:
            raise RuntimeError("Transport đã chạy")
        self._stop.clear()
        self._thread = threading.Thread(target=self._safe_run, args=(sink,), name=f"transport-{self.kind}", daemon=True)
        self._thread.start()

    def _safe_run(self, sink: Sink) -> None:
        try:
            self._run(sink)
        except RuntimeError as exc:  # event loop đã đóng khi đang shutdown
            log.debug("Transport dừng: %s", exc)
        except Exception as exc:  # noqa: BLE001 — không để thread chết im lặng
            log.exception("Transport %s bị lỗi không mong đợi", self.kind)
            try:
                sink(LinkStatus(LinkState.DOWN, f"crash: {exc}"))
            except RuntimeError:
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
    def stopping(self) -> bool:
        return self._stop.is_set()

    def _interrupt(self) -> None:
        """Ghi đè để gỡ các lệnh đang block (đóng socket...)."""

    def control(self, msg: dict[str, Any]) -> dict[str, Any]:
        raise ValueError(f"Transport '{self.kind}' không hỗ trợ lệnh '{msg.get('cmd')}'")

    @abstractmethod
    def _run(self, sink: Sink) -> None: ...
