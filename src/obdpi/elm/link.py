"""Kênh byte tới adapter.

Tương đương phần `BluetoothAdapter.getRemoteDevice(mac)` + `createRfcommSocketToServiceRecord(SPP_UUID)`
trong ObdJavaApiDataSource.kt. Trên Linux không cần UUID/secure-insecure fallback: pair + trust
bằng `bluetoothctl` (PIN Vgate = 1234) rồi mở RFCOMM socket thẳng tới kênh SPP.

Sửa lỗi so với bản Android: nếu kết nối thất bại thì **raise**, không đánh dấu "đã kết nối".
"""

from __future__ import annotations

import logging
import socket
import time
from abc import ABC, abstractmethod

from ..config import LinkConfig

log = logging.getLogger(__name__)


class LinkError(OSError):
    pass


class ByteLink(ABC):
    @abstractmethod
    def open(self) -> None: ...

    @abstractmethod
    def close(self) -> None: ...

    @abstractmethod
    def write(self, data: bytes) -> None: ...

    @abstractmethod
    def read(self, timeout: float) -> bytes:
        """Trả về b"" nếu hết timeout mà không có dữ liệu. Raise LinkError nếu mất kết nối."""

    @abstractmethod
    def describe(self) -> str: ...


RFCOMM_SETTLE_S = 1.0  # thời gian tối thiểu giữa lần đóng và lần mở lại tới cùng một adapter
_rfcomm_last_closed: dict[str, float] = {}  # MAC -> time.monotonic() lúc đóng gần nhất


class RfcommLink(ByteLink):
    """Bluetooth Classic SPP qua socket AF_BLUETOOTH (Linux/BlueZ).

    Vgate chỉ nhận MỘT kết nối RFCOMM. close() (gọi từ thread khác khi dừng) cắt cả socket đang connect() dở; nếu
    không, socket đó có thể kết nối xong sau khi đã dừng và giữ Vgate. Mở lại ngay sau khi đóng thì chờ đủ
    RFCOMM_SETTLE_S cho adapter nhả kết nối cũ. Giống BluetoothRfcommLink.kt (Android).
    """

    def __init__(self, mac: str, channel: int | str = 1, connect_timeout_s: float = 10.0):
        if not mac:
            raise LinkError("rfcomm: thiếu địa chỉ MAC của adapter (transport.elm.link.mac)")
        self.mac = mac
        self.channel = channel
        self.connect_timeout_s = connect_timeout_s
        self._sock: socket.socket | None = None
        self._connecting: socket.socket | None = None  # socket đang connect() dở (close() phải cắt được)
        self._closed = False  # đã close(): open() dừng, không thử kênh tiếp theo

    _CLOSED_MSG = "rfcomm: đã đóng (gateway dừng / khởi động lại) trong lúc kết nối"

    def _wait_settle(self) -> None:
        last = _rfcomm_last_closed.get(self.mac.upper())
        if last is None:
            return
        wait = RFCOMM_SETTLE_S - (time.monotonic() - last)
        if wait > 0:
            log.info("Vừa đóng kết nối tới %s -> chờ %.0f ms cho adapter nhả kết nối cũ", self.mac, wait * 1000)
            sleep_interruptible(wait, lambda: self._closed)
        if self._closed:
            raise LinkError(self._CLOSED_MSG)

    def open(self) -> None:
        if not hasattr(socket, "AF_BLUETOOTH"):
            raise LinkError("Python trên máy này không hỗ trợ AF_BLUETOOTH; dùng link.type=serial (COM port)")
        channels = list(range(1, 6)) if str(self.channel).lower() == "auto" else [int(self.channel)]
        self._wait_settle()
        last: Exception | None = None
        for ch in channels:
            if self._closed:
                raise LinkError(self._CLOSED_MSG)
            sock = socket.socket(socket.AF_BLUETOOTH, socket.SOCK_STREAM, socket.BTPROTO_RFCOMM)  # type: ignore[attr-defined]
            sock.settimeout(self.connect_timeout_s)
            self._connecting = sock
            try:
                if self._closed:  # close() chen vào giữa lúc tạo socket và gán _connecting
                    raise OSError(self._CLOSED_MSG)
                sock.connect((self.mac, ch))
                if self._closed:  # kết nối xong đúng lúc bị đóng -> không giữ lại
                    raise OSError(self._CLOSED_MSG)
                self._sock = sock
                self.channel = ch
                log.info("RFCOMM đã kết nối %s kênh %d", self.mac, ch)
                return
            except OSError as exc:
                last = exc
                sock.close()
                if self._closed:
                    raise LinkError(self._CLOSED_MSG) from exc
                log.info("RFCOMM %s kênh %d lỗi: %s -> thử kênh tiếp theo", self.mac, ch, exc)
            finally:
                self._connecting = None
        raise LinkError(f"Không kết nối được RFCOMM {self.mac} (kênh {channels}): {last}")

    def close(self) -> None:
        """An toàn khi gọi từ thread khác (transport dừng): cắt cả kết nối đang thành lập."""
        self._closed = True
        open_socks = [x for x in (self._connecting, self._sock) if x is not None]
        for sock in open_socks:
            try:
                sock.shutdown(socket.SHUT_RDWR)  # đánh thức connect()/recv() đang chờ ở thread khác
            except OSError:
                pass
            try:
                sock.close()
            except OSError:
                pass
        if open_socks:
            _rfcomm_last_closed[self.mac.upper()] = time.monotonic()
        self._sock = None

    def write(self, data: bytes) -> None:
        if self._sock is None:
            raise LinkError("rfcomm chưa mở")
        try:
            self._sock.sendall(data)
        except OSError as exc:
            raise LinkError(f"rfcomm write lỗi: {exc}") from exc

    def read(self, timeout: float) -> bytes:
        if self._sock is None:
            raise LinkError("rfcomm chưa mở")
        self._sock.settimeout(max(timeout, 0.001))
        try:
            data = self._sock.recv(4096)
        except socket.timeout:
            return b""
        except OSError as exc:
            raise LinkError(f"rfcomm read lỗi: {exc}") from exc
        if not data:
            raise LinkError("rfcomm: adapter đóng kết nối")
        return data

    def describe(self) -> str:
        return f"rfcomm://{self.mac}/{self.channel}"


class SerialLink(ByteLink):
    """pyserial: COMx, /dev/rfcomm0, /dev/ttyUSB0, hoặc URL `socket://host:port`."""

    def __init__(self, url: str, baudrate: int = 38400):
        if not url:
            raise LinkError("serial: thiếu cổng (transport.elm.link.port), ví dụ COM5 hoặc /dev/rfcomm0")
        self.url = url
        self.baudrate = baudrate
        self._ser = None

    def open(self) -> None:
        import serial  # lazy import

        try:
            self._ser = serial.serial_for_url(self.url, baudrate=self.baudrate, timeout=0.1, write_timeout=2.0)
        except (serial.SerialException, OSError, ValueError) as exc:
            raise LinkError(f"Không mở được {self.url}: {exc}") from exc
        log.info("Serial đã mở %s", self.url)

    def close(self) -> None:
        if self._ser is not None:
            try:
                self._ser.close()
            finally:
                self._ser = None

    def write(self, data: bytes) -> None:
        import serial

        if self._ser is None:
            raise LinkError("serial chưa mở")
        try:
            self._ser.write(data)
            self._ser.flush()
        except (serial.SerialException, OSError) as exc:
            raise LinkError(f"serial write lỗi: {exc}") from exc

    def read(self, timeout: float) -> bytes:
        import serial

        if self._ser is None:
            raise LinkError("serial chưa mở")
        try:
            self._ser.timeout = max(timeout, 0.001)
            first = self._ser.read(1)
            if not first:
                return b""
            waiting = self._ser.in_waiting
            return first + (self._ser.read(waiting) if waiting else b"")
        except (serial.SerialException, OSError) as exc:
            raise LinkError(f"serial read lỗi: {exc}") from exc

    def describe(self) -> str:
        return self.url


def make_link(cfg: LinkConfig) -> ByteLink:
    if cfg.type == "rfcomm":
        return RfcommLink(cfg.mac, cfg.channel, cfg.connect_timeout_s)
    if cfg.type == "serial":
        return SerialLink(cfg.port, cfg.baudrate)
    if cfg.type == "tcp":
        return SerialLink(f"socket://{cfg.host}:{cfg.tcp_port}")
    raise LinkError(f"link.type không hỗ trợ: {cfg.type}")


def sleep_interruptible(seconds: float, stop_check) -> None:
    end = time.monotonic() + seconds
    while not stop_check():
        remaining = end - time.monotonic()
        if remaining <= 0:
            return
        time.sleep(min(0.1, remaining))
