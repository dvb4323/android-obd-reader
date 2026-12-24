"""Transport ELM327 (Vgate iCar Pro 2S / OBDLink / clone) qua Bluetooth SPP, COM hoặc TCP.

Thay cho vòng `while (isActive) { readSpeed(); readRpm(); ... readDtc(); readDtc(); delay(100) }`
trong BluetoothViewModel.kt. Ba chế độ:

  monitor : nghe CAN thụ động (ATMA/STMA) với filter = các ID trong DBC mapping. Nhanh nhất,
            dùng khi Phase 0 xác nhận cổng OBD có broadcast (Path A).
  poll    : chỉ poll PID/UDS (Path B — xe có gateway). Dùng `fast_response` để mỗi PID ~20-50ms.
  hybrid  : xen kẽ monitor (hybrid_monitor_ms) và 1 vòng poll — khi một số tín hiệu chỉ có qua PID.

Sửa các lỗi của bản Android:
  * kết nối thất bại -> raise + reconnect có backoff (Android đánh dấu isConnected=true dù fail);
  * DTC chỉ đọc 1 lần khi kết nối (Android gọi Mode 03 hai lần mỗi vòng 100ms);
  * chỉ 1 kết nối tới adapter (Android tạo 3 instance ObdJavaApiDataSource);
  * PID lỗi liên tục -> tạm bỏ qua 30s thay vì làm chậm cả vòng.

Khoá điện bật SAU khi gateway chạy: lúc kết nối ECU chưa trả lời nên chưa biết protocol và VIN. Transport hỏi lại đều đặn
(`_probe_ecu`) trên cùng kết nối Bluetooth; ECU trả lời thì đọc lại protocol + VIN rồi mới chốt mode (`_on_ecu_answer`).
"""

from __future__ import annotations

import logging
import time
from typing import Any, Callable

from ..config import ConfigError, ElmConfig, LinkConfig, PollRequestConfig
from ..elm.link import ByteLink, LinkError, make_link, sleep_interruptible
from ..elm.protocol import (
    READ_ONLY_SERVICES,
    is_read_only,
    Elm327,
    ElmError,
    ElmNoData,
    ElmTimeout,
    ElmUnsupported,
    IncompleteResponse,
    NegativeResponse,
    parse_monitor_line,
)
from ..models import LinkState, LinkStatus, SignalUpdate, Sink, VehicleInfo
from ..obd.dtc import DtcDatabase
from ..obd.pids import PIDS, decode_pid_response, rescale
from ..obd.vin import decode_vin
from .base import Transport

log = logging.getLogger(__name__)

_DIAG_RESPONSE_ECUS = (0x7E8, 0x7E9, 0x7EA, 0x7EB)


class PollRequest:
    def __init__(self, cfg: PollRequestConfig):
        self.cfg = cfg
        self.every = cfg.every
        self.failures = 0
        self.disabled_until = 0.0
        self.unsupported = False
        self.multi_frame = False  # phản hồi dài hơn 1 frame -> không dùng "response count = 1" nữa
        self.ext_addr = int(cfg.ext_addr, 16) if cfg.ext_addr else None
        if cfg.pid is not None:
            self.pid: int | None = int(cfg.pid, 16)
            if self.pid not in PIDS:
                raise ConfigError(f"PID {cfg.pid} chưa có trong bảng obd/pids.py (có: {[f'{p:02X}' for p in PIDS]})")
            self.signal = cfg.signal or PIDS[self.pid].signal
            self.request = f"01{self.pid:02X}"
            self.label = f"pid:{self.pid:02X}"
            self.prefix = b""
        else:
            self.pid = None
            self.request = (cfg.request or "").replace(" ", "").upper()
            try:
                raw = bytes.fromhex(self.request)
            except ValueError:
                raise ConfigError(f"request không phải hex: {cfg.request}") from None
            if not raw or not is_read_only(self.request, cfg.header, self.ext_addr):
                raise ConfigError(f"request {self.request}: chỉ cho phép service đọc {sorted(READ_ONLY_SERVICES)}")
            self.signal = cfg.signal or cfg.name or self.request
            default_prefix = bytes([raw[0] + 0x40]) + raw[1:]
            self.prefix = bytes.fromhex(cfg.response_prefix) if cfg.response_prefix else default_prefix
            ext = f":{self.ext_addr:02X}" if self.ext_addr is not None else ""
            self.label = f"uds:{cfg.header or 'default'}{ext}:{self.request}"

    def _query(self, elm: Elm327, fast: bool) -> dict[int, bytes]:
        # Mỗi request tự đặt bộ lọc nhận của mình (driver nhớ giá trị cũ nên poll liên tiếp cùng ECU không tốn lệnh AT).
        c = self.cfg
        elm.set_receive_address(c.rx if self.pid is None else None)
        header = c.header if self.pid is None else None
        count = 1 if fast and not self.multi_frame else None
        try:
            return elm.query(self.request, header=header, response_count=count, ext_addr=self.ext_addr)
        except IncompleteResponse:
            if count is None:
                raise
            # "response count = 1" cắt mất phần sau của phản hồi nhiều frame -> nhớ lại và đọc đầy đủ
            self.multi_frame = True
            elm.drain(0.1)
            return elm.query(self.request, header=header, ext_addr=self.ext_addr)

    def execute(self, elm: Elm327, fast: bool) -> list[SignalUpdate]:
        ts = time.time()
        if self.pid is not None:
            resp = self._query(elm, fast)
            payload = self._pick(resp)
            value: Any = rescale(decode_pid_response(self.pid, payload), self.cfg.calib)
            return [SignalUpdate(self.signal, value, ts, self.label)]

        c = self.cfg
        resp = self._query(elm, fast)
        payload = next((p for p in resp.values() if p.startswith(self.prefix)), None)
        if payload is None:
            raise ElmNoData(f"{self.label}: không có payload bắt đầu bằng {self.prefix.hex()}")
        data = payload[len(self.prefix) :]
        chunk = data[c.byte : c.byte + c.length]
        if len(chunk) < c.length:
            raise ElmNoData(f"{self.label}: payload quá ngắn ({data.hex()})")
        raw = int.from_bytes(chunk, "big", signed=c.signed)
        if c.bit is not None:
            value = bool((raw >> c.bit) & 1)
        elif c.map is not None:
            value = c.map.get(raw, "UNKNOWN")
        else:
            value = raw * c.scale + c.offset
        return [SignalUpdate(self.signal, value, ts, self.label)]

    @staticmethod
    def _pick(resp: dict[int, bytes]) -> bytes:
        for ecu in _DIAG_RESPONSE_ECUS:
            if ecu in resp:
                return resp[ecu]
        return resp[min(resp)]


class ElmTransport(Transport):
    kind = "elm"

    def __init__(
        self,
        cfg: ElmConfig,
        monitor_ids: list[int] | None = None,
        link_factory: Callable[[LinkConfig], ByteLink] = make_link,
    ):
        super().__init__()
        self.cfg = cfg
        try:
            extra = {int(x, 16) for x in cfg.monitor_ids}
        except ValueError:
            raise ConfigError(f"transport.elm.monitor_ids phải là hex: {cfg.monitor_ids}") from None
        self.monitor_ids = sorted(set(monitor_ids or []) | extra)
        # Dựng (và kiểm tra) MỌI request ngay từ đầu, kể cả ở mode monitor: nếu xe không phải CAN, _loop chuyển
        # sang poll — lỗi config lúc đó sẽ làm chết thread giữa chừng thay vì báo ngay khi khởi động.
        self._all_requests = [PollRequest(r) for r in cfg.poll]
        self.requests = self._all_requests if cfg.mode in ("poll", "hybrid") else []
        self._link_factory = link_factory
        self._link: ByteLink | None = None
        self._dtc_db = DtcDatabase()
        self._round = 0
        self._last_restart_warn = -1e9
        self._id_len: int | None = None
        self._last_round_m: float | None = None
        self._ecu_seen = False  # ECU đã trả lời trong lần kết nối này chưa (đã đọc protocol + VIN)
        self._probe_i = 0
        self._probe_wait = 1.0
        self._non_can_logged: str | None = None
        self.round_s: float | None = None  # EMA thời gian 1 chu kỳ poll (hybrid: gồm cả cửa sổ monitor)
        self.stats = {
            "connects": 0,
            "disconnects": 0,
            "frames": 0,
            "monitor_lines": 0,
            "parse_errors": 0,
            "buffer_full": 0,
            "bus_errors": 0,
            "monitor_restarts": 0,
            "poll_ok": 0,
            "poll_fail": 0,
            "mode": cfg.mode,
            "adapter": {},
        }
        if cfg.mode == "monitor" and not self.monitor_ids and not cfg.monitor_all:
            log.warning("Chưa có CAN ID nào trong DBC mapping -> monitor KHÔNG lọc (dễ BUFFER FULL). "
                        "Dùng cho reverse-engineer; khi chạy thật hãy cấu hình decoder.signals.")
        elif cfg.mode == "hybrid" and not self.monitor_ids and not cfg.monitor_all:
            log.info("hybrid: chưa có CAN ID để lọc -> chỉ poll PID (tránh nghe cả bus mỗi chu kỳ gây BUFFER FULL). "
                     "Sau Phase 2, khai báo decoder.signals để bật monitor.")

    @property
    def signal_names(self) -> list[str]:
        return [r.signal for r in self._all_requests]

    def _interrupt(self) -> None:
        link = self._link
        if link is not None:
            try:
                link.close()
            except OSError:
                pass

    # ------------------------------------------------------------------ main loop

    def _run(self, sink: Sink) -> None:
        backoff = self.cfg.reconnect_min_s
        while not self.stopping:
            link = self._link_factory(self.cfg.link)
            self._link = link
            sink(LinkStatus(LinkState.CONNECTING, link.describe()))
            elm: Elm327 | None = None
            try:
                link.open()
                if self.stopping:  # open() xong đúng lúc dừng -> finally đóng ngay, không giữ adapter
                    break
                elm = Elm327(link)
                info = elm.initialize(self.cfg.protocol, self.cfg.timeout_ms, self.cfg.adaptive_timing)
                elm.ensure_protocol()
                self._ecu_seen = bool(elm.ecu_ok)
                self._probe_wait = 1.0
                self._non_can_logged = None
                self._id_len = elm.id_len
                self._last_round_m = None
                self.stats["adapter"] = dict(info)
                self.stats["connects"] += 1
                sink(self._vehicle_info(elm))
                sink(LinkStatus(LinkState.UP, f"{link.describe()} {info.get('elm', '')} {info.get('protocol', '')}".strip()))
                backoff = self.cfg.reconnect_min_s
                self._loop(elm, sink)
            except (LinkError, ElmError, OSError) as exc:
                if self.stopping:
                    break
                self.stats["disconnects"] += 1
                log.warning("Mất kết nối ELM (%s): %s — thử lại sau %.0fs", link.describe(), exc, backoff)
                sink(LinkStatus(LinkState.DOWN, str(exc)))
            finally:
                if elm is not None:
                    elm.close()
                else:
                    link.close()
                self._link = None
            if self.stopping:
                break
            sleep_interruptible(backoff, lambda: self.stopping)
            backoff = min(backoff * 2, self.cfg.reconnect_max_s)
        sink(LinkStatus(LinkState.DOWN, "stopped"))

    def _vehicle_info(self, elm: Elm327) -> VehicleInfo:
        info = VehicleInfo(adapter=dict(elm.info), protocol=elm.info.get("protocol"))
        for req in self._all_requests:  # mỗi lần kết nối lại đánh giá từ đầu (có thể đã đổi xe / lần trước đọc lỗi)
            req.unsupported = False
        if not self.cfg.read_vehicle_info or not self._ecu_seen:
            return info
        try:
            supported = elm.read_supported_pids()
            info.supported_pids = [f"{p:02X}" for p in sorted(supported)]
            for req in self._all_requests:
                # Chỉ kết luận "không hỗ trợ" khi bitmap của dải chứa PID đó đã đọc được thật sự.
                if req.pid is not None and req.pid not in supported and elm.pid_support_known(req.pid):
                    req.unsupported = True
                    log.warning("Xe không hỗ trợ PID %02X (%s) -> bỏ qua", req.pid, req.signal)
            info.vin = elm.read_vin()
            info.vin_decoded = decode_vin(info.vin) if info.vin else None
        except ElmError as exc:
            log.info("Đọc thông tin xe không đầy đủ: %s", exc)
        try:  # riêng biệt: xe từ chối Mode 03 thì vẫn giữ VIN (VIN dùng để chọn hồ sơ xe)
            info.dtcs = [self._dtc_db.describe(c).to_dict() for c in elm.read_dtcs()]
        except ElmError as exc:
            log.info("Không đọc được mã lỗi (DTC): %s", exc)
        return info

    # ------------------------------------------------------------------ chờ ECU (khoá điện chưa bật)

    def _on_ecu_answer(self, elm: Elm327, sink: Sink) -> None:
        """ECU vừa trả lời lần đầu (hoặc trả lời lại sau khi mất): đọc lại những gì lúc kết nối chưa đọc được."""
        self._ecu_seen = True
        self._probe_wait = 1.0
        self._id_len = elm.id_len
        self._last_round_m = None
        self.stats["adapter"] = dict(elm.info)
        for req in self._all_requests:
            req.failures, req.disabled_until = 0, 0.0
        log.info("ECU đã trả lời (protocol %s) -> đọc lại thông tin xe", elm.protocol_num or "?")
        sink(self._vehicle_info(elm))
        sink(LinkStatus(LinkState.UP, f"ECU đã trả lời {elm.info.get('protocol', '')}".strip()))

    def _probe_ecu(self, elm: Elm327, sink: Sink) -> bool:
        """Hỏi thử ECU 1 lần. Có trả lời -> đọc lại protocol + thông tin xe và trả về True."""
        elm.ensure_protocol()
        self._id_len = elm.id_len
        ok = bool(elm.ecu_ok)
        if not ok and elm.protocol_num and self.requests and not self.stopping:
            # Có ECU không trả lời 0100 nhưng trả lời request khác -> thử lần lượt từng request.
            req = self.requests[self._probe_i % len(self.requests)]
            self._probe_i += 1
            try:
                for u in req.execute(elm, self.cfg.fast_response):
                    sink(u)
                ok = True
            except NegativeResponse:
                ok = True
            except (ElmError, ValueError):
                pass
        if ok:
            self._on_ecu_answer(elm, sink)
        return ok

    def _loop(self, elm: Elm327, sink: Sink) -> None:
        window = self.cfg.hybrid_monitor_ms / 1000.0
        while not self.stopping:
            mode = self._pick_mode(elm)  # tính lại mỗi vòng: protocol có thể chỉ biết được sau khi bật khoá điện
            can_monitor = self._ecu_seen or elm.protocol_num is not None
            if mode == "monitor" and can_monitor:
                self._monitor(elm, sink, window_s=None)  # chỉ thoát khi dừng, hoặc tới lúc hỏi thử ECU
                if self.stopping:
                    return
                self._handle_lines(elm.enter_query_mode(), sink)
                if not self._probe_ecu(elm, sink):
                    self._probe_wait = min(self._probe_wait * 2, 60.0)
                continue
            if mode == "hybrid" and can_monitor:
                self._monitor(elm, sink, window_s=window)
                self._handle_lines(elm.enter_query_mode(), sink)
            if self.stopping:
                return
            if self._ecu_seen:
                self._poll_round(elm, sink)
            elif not self._probe_ecu(elm, sink):
                sink(LinkStatus(LinkState.NO_DATA, "ECU không trả lời (chưa bật khoá điện?)"))
                sleep_interruptible(0.5, lambda: self.stopping)

    def _pick_mode(self, elm: Elm327) -> str:
        mode = self.cfg.mode
        if mode in ("monitor", "hybrid") and not elm.is_can:
            if self._ecu_seen and self._non_can_logged != elm.protocol_num:
                self._non_can_logged = elm.protocol_num
                log.error("Protocol %s không phải CAN -> không thể monitor, chuyển sang poll", elm.protocol_num)
            mode = "poll"
        elif mode == "hybrid" and not self.monitor_ids and not self.cfg.monitor_all:
            mode = "poll"
        self.requests = [] if mode == "monitor" else self._all_requests
        self.stats["active_mode"] = mode
        return mode

    # ------------------------------------------------------------------ monitor

    def _monitor(self, elm: Elm327, sink: Sink, window_s: float | None) -> None:
        ids = None if (self.cfg.monitor_all or not self.monitor_ids) else self.monitor_ids
        start = time.monotonic()  # tính cả thời gian khởi động monitor vào cửa sổ hybrid
        elm.start_monitor(ids, self.cfg.use_st_filters)
        last_frame = time.monotonic()
        no_data = False
        restarts: list[float] = []
        # Mode monitor mà chưa đọc được VIN: bus có frame (khoá điện vừa bật) thì ngắt ngắn để hỏi ECU, thưa dần nếu im.
        want_probe = window_s is None and not self._ecu_seen and self.cfg.read_vehicle_info
        first_frame: float | None = None
        while not self.stopping:
            now_m = time.monotonic()
            lines, prompt = elm.read_monitor(0.05)
            got = self._handle_lines(lines, sink)
            if got:
                last_frame = time.monotonic()
                first_frame = first_frame or last_frame
                if no_data:
                    no_data = False
                    sink(LinkStatus(LinkState.UP, "bus hoạt động trở lại"))
            elif not no_data and time.monotonic() - last_frame > self.cfg.no_data_timeout_s:
                no_data = True
                sink(LinkStatus(LinkState.NO_DATA, "không có frame CAN (xe tắt máy? filter sai? gateway?)"))
            if prompt:
                self.stats["monitor_restarts"] += 1
                restarts = [t for t in restarts if now_m - t < 10] + [now_m]
                if len(restarts) >= 5 and now_m - self._last_restart_warn > 30:
                    self._last_restart_warn = now_m
                    log.warning("Monitor bị dừng liên tục (%d lần, buffer_full=%d) -> giảm số ID hoặc dùng adapter STN",
                                self.stats["monitor_restarts"], self.stats["buffer_full"])
                if window_s is not None and time.monotonic() - start >= window_s:
                    break
                if sum(1 for t in restarts if now_m - t < 1.0) >= 5:  # chống "restart storm" dồn lệnh vào adapter
                    self.stats["restart_backoffs"] = self.stats.get("restart_backoffs", 0) + 1
                    sleep_interruptible(0.2, lambda: self.stopping)
                    elm.drain(0.05)
                elm.restart_monitor()
            if want_probe and first_frame is not None and time.monotonic() - first_frame >= self._probe_wait:
                break
            if window_s is not None and time.monotonic() - start >= window_s:
                break
        self._handle_lines(elm.stop_monitor(), sink)  # frame nhận trước prompt cũng là dữ liệu thật

    def _handle_lines(self, lines: list[str], sink: Sink) -> bool:
        ts = time.time()
        got = False
        for line in lines:
            self.stats["monitor_lines"] += 1
            frame = parse_monitor_line(line, ts, self._id_len)
            if frame is not None:
                self.stats["frames"] += 1
                got = True
                sink(frame)
            else:
                self._classify(line)
        return got

    def _classify(self, line: str) -> None:
        u = line.upper()
        if "BUFFER FULL" in u:
            self.stats["buffer_full"] += 1
        elif "ERROR" in u:
            self.stats["bus_errors"] += 1
        elif u not in ("STOPPED", "OK", "?"):
            self.stats["parse_errors"] += 1
            log.debug("Dòng monitor không hiểu: %r", line)

    # ------------------------------------------------------------------ poll

    def _track_round_time(self) -> None:
        now = time.monotonic()
        if self._last_round_m is not None:
            dt = now - self._last_round_m
            if 0 < dt < 30:
                self.round_s = dt if self.round_s is None else 0.2 * dt + 0.8 * self.round_s
                self.stats["round_ms"] = round(self.round_s * 1000)
        self._last_round_m = now

    def _poll_round(self, elm: Elm327, sink: Sink) -> None:
        self._round += 1
        self._track_round_time()
        any_ok = False
        alive = False  # ECU có phản hồi gì đó trong vòng này (kể cả từ chối)
        failed: list[tuple[PollRequest, Exception]] = []
        attempted = 0
        for req in self.requests:
            if self.stopping:
                return
            if req.unsupported or self._round % req.every or req.disabled_until > time.monotonic():
                continue
            attempted += 1
            try:
                updates = req.execute(elm, self.cfg.fast_response)
                if self.round_s is not None:
                    # PID `every: 20` chỉ được đọc lại sau ~20 chu kỳ -> không được coi là "cũ" sau poll_stale_s.
                    hint = req.every * self.round_s * 1.5 + 0.5
                    for u in updates:
                        u.max_age = hint
            except (ElmNoData, NegativeResponse, ElmUnsupported, ValueError) as exc:
                self.stats["poll_fail"] += 1
                failed.append((req, exc))
                alive = alive or not isinstance(exc, ElmNoData)
                continue
            except ElmTimeout as exc:
                # ECU tắt và ELM dò lại protocol lâu hơn thời gian chờ -> hỏi thử lại từ đầu, chưa cần ngắt Bluetooth.
                # Adapter chết thật thì lệnh kế tiếp báo lỗi và _run kết nối lại.
                self.stats["poll_fail"] += 1
                self._ecu_seen = False
                log.warning("%s hết giờ chờ (%s) -> hỏi lại ECU", req.label, exc)
                sink(LinkStatus(LinkState.NO_DATA, "ECU không trả lời (xe tắt máy?)"))
                return
            req.failures = 0
            any_ok = alive = True
            self.stats["poll_ok"] += 1
            for u in updates:
                sink(u)
        if alive:  # cả ECU im lặng (tắt máy, đang đề) KHÔNG phải lỗi của từng PID -> đừng bỏ qua PID nào
            for req, exc in failed:
                req.failures += 1
                if req.failures >= 5:
                    req.disabled_until = time.monotonic() + 30
                    req.failures = 0
                    log.warning("%s lỗi liên tục (%s) -> tạm bỏ qua 30s", req.label, exc)
        if attempted and not any_ok:
            sink(LinkStatus(LinkState.NO_DATA, "ECU không trả lời (xe tắt máy?)"))
            sleep_interruptible(0.5, lambda: self.stopping)
        elif any_ok:
            sink(LinkStatus(LinkState.UP, "poll"))
        elif not attempted:
            sleep_interruptible(0.05, lambda: self.stopping)
