"""Giao thức ELM327 (AT command set v1.x–v2.3) + STN extensions (nếu adapter hỗ trợ).

Port + mở rộng từ `ObdJavaApiDataSource.initElm()` của app Android:

    Android (obd-java-api)                   ->  ở đây
    EchoOffCommand          (AT E0)          ->  ATE0
    LineFeedOffCommand      (AT L0)          ->  ATL0
    HeadersOffCommand       (AT H0)          ->  ATH1   (BẮT BUỘC bật header để thấy CAN ID)
    TimeoutCommand(125)     (AT ST 7D)       ->  ATSTxx (cấu hình được)
    SelectProtocolCommand(AUTO) (AT SP 0)    ->  ATSPx  (nên chốt "6" sau Phase 0)
    + ATZ, ATS0 (bỏ dấu cách -> giảm ~30% băng thông), ATD0, ATCAF1, ATATx, ATI, AT@1, ATRV, STI

Hai chế độ:
  * Query (CAF1): gửi request OBD/UDS, gom phản hồi ISO-TP nhiều frame theo từng ECU.
  * Monitor (CAF0 + ATMA/STMA): nghe thụ động bus CAN, có filter để không tràn buffer.

CAN Extended Addressing (BMW F/G qua D-CAN, có từ ELM327 v1.4): tester gửi ở ID 6F1, byte dữ liệu ĐẦU TIÊN
là địa chỉ ECU (ví dụ 0x18 = hộp số), ECU trả lời ở ID 0x600 + địa chỉ với byte đầu = địa chỉ tester F1.
`query(..., ext_addr=0x18)` bật ATCEA và tự định nghĩa flow control (ATFCSH/ATFCSD/ATFCSM1) vì flow control
mặc định của ELM không kèm byte địa chỉ — theo mục "Using CAN Extended Addresses" trong datasheet ELM327.

AN TOÀN: query() chỉ cho phép các service ĐỌC (whitelist). Clear DTC (0x04), session (0x10),
security (0x27), write DID (0x2E), IO control (0x2F), routine (0x31)... đều bị từ chối.
"""

from __future__ import annotations

import logging
import re
import time
from typing import Iterable

from ..models import CanFrame
from ..obd.dtc import decode_dtcs
from ..obd.pids import decode_supported_pids
from ..obd.vin import extract_vin
from .link import ByteLink

log = logging.getLogger(__name__)

HEX_RE = re.compile(r"^[0-9A-F]+$")
READ_ONLY_SERVICES = frozenset({0x01, 0x02, 0x03, 0x06, 0x07, 0x09, 0x0A, 0x19, 0x22})
# Service 0x21 (đọc theo Local ID, Toyota đời cũ) vẫn bị CHẶN, trừ đúng các cặp (header, request) đã thấy xe thật trả lời
# bình thường. Thêm cặp mới = quyết định an toàn: phải có bằng chứng từ xe thật, không mở cả service.
READ_ONLY_EXACT = frozenset({("7B0", "211F"), ("7B0", "2106")})
ERROR_MARKERS = (
    "NO DATA",
    "UNABLE TO CONNECT",
    "CAN ERROR",
    "BUS ERROR",
    "BUS INIT",
    "BUS BUSY",
    "DATA ERROR",
    "RX ERROR",
    "FB ERROR",
    "BUFFER FULL",
    "STOPPED",
    "LV RESET",
    "ACT ALERT",
    "ERR",
)
CAN_PROTOCOLS = frozenset("6789ABC")
EXTENDED_PROTOCOLS = frozenset("79A")
STANDARD_PROTOCOLS = frozenset("68")  # 11-bit chắc chắn; B/C (user CAN) có thể là cả hai -> không ép độ rộng
TESTER_ADDRESS = 0xF1  # địa chỉ máy chẩn đoán mặc định của ELM (AT TA) — ECU trả lời về địa chỉ này


class ElmError(Exception):
    pass


class ElmTimeout(ElmError):
    pass


class ElmNoData(ElmError):
    pass


class IncompleteResponse(ElmNoData):
    """Phản hồi ISO-TP nhiều frame bị cắt (ví dụ đặt response count = 1, hoặc rơi frame qua Bluetooth)."""


class ElmUnsupported(ElmError):
    """Adapter trả về '?' — lệnh không được hỗ trợ."""


class NegativeResponse(ElmError):
    def __init__(self, service: int, nrc: int):
        super().__init__(f"Negative response service=0x{service:02X} NRC=0x{nrc:02X}")
        self.service = service
        self.nrc = nrc


# --------------------------------------------------------------------------- parsing helpers


class LineReader:
    """Gom byte thành dòng; nhận biết prompt '>' (ELM sẵn sàng nhận lệnh mới)."""

    _SPLIT = re.compile(rb"[\r\n]+")

    def __init__(self) -> None:
        self.buf = bytearray()

    def clear(self) -> None:
        self.buf.clear()

    def feed(self, data: bytes) -> tuple[list[str], bool]:
        if data:
            self.buf += data.replace(b"\x00", b"")
        p = self.buf.find(b">")
        if p >= 0:
            head = bytes(self.buf[:p])
            del self.buf[: p + 1]
            parts = self._SPLIT.split(head)
            prompt = True
        else:
            parts = self._SPLIT.split(bytes(self.buf))
            self.buf = bytearray(parts[-1])
            parts = parts[:-1]
            prompt = False
        lines = [x.decode("ascii", "replace").strip() for x in parts]
        return [x for x in lines if x], prompt


def _norm(line: str) -> str:
    return line.replace(" ", "").upper()


def is_read_only(request: str, header: str | None = None, ext_addr: int | None = None) -> bool:
    """Request có được phép gửi không: service đọc, hoặc đúng một cặp trong READ_ONLY_EXACT (địa chỉ thường)."""
    req = _norm(request)
    if int(req[:2], 16) in READ_ONLY_SERVICES:
        return True
    return ext_addr is None and ((header or "").upper(), req) in READ_ONLY_EXACT


def split_header_data(line: str, id_len: int | None = None) -> tuple[int, bytes, bool] | None:
    """Tách 1 dòng (ATH1) thành (CAN ID, data, extended). Trả None nếu dòng hỏng.

    * Không dấu cách (ATS0): <ID 3 hoặc 8 hex><data>. ID 11-bit + 2n ký tự -> độ dài lẻ; 29-bit -> chẵn.
    * Có dấu cách (adapter bỏ qua ATS0): KIỂM TRA CẤU TRÚC token — "7E8 03 41 0D 00", "18DAF110 03 ..."
      hoặc "18 DA F1 10 03 ...". Dòng bị trộn/hỏng qua Bluetooth (ví dụ "02266 10 342F 283 23") bị loại
      thay vì thành frame giả.
    * `id_len` (3 hoặc 8) = độ rộng ID đã biết theo protocol (ATDPN). Khi biết, dòng không khớp bị loại — nếu
      không, dòng 11-bit bị rơi 1 ký tự qua Bluetooth (độ dài lẻ -> chẵn) sẽ bị đọc nhầm thành frame 29-bit giả.
    """
    s = line.strip().upper()
    if not s:
        return None
    tokens = s.split()
    if len(tokens) > 1:
        if not all(HEX_RE.fullmatch(t) for t in tokens):
            return None
        head, rest = tokens[0], tokens[1:]
        if len(head) in (3, 8) and all(len(t) == 2 for t in rest):
            ident, data_tokens, extended = head, rest, len(head) == 8
        elif len(tokens) >= 4 and all(len(t) == 2 for t in tokens):
            ident, data_tokens, extended = "".join(tokens[:4]), tokens[4:], True
        else:
            return None
        if id_len is not None and len(ident) != id_len:
            return None
        data_hex = "".join(data_tokens)
    else:
        if not HEX_RE.fullmatch(s):
            return None
        if id_len is not None:
            if (len(s) - id_len) % 2:
                return None
            hl = id_len
        else:
            hl = 3 if len(s) % 2 == 1 else 8
        if len(s) < hl:
            return None
        ident, data_hex, extended = s[:hl], s[hl:], hl == 8
    if len(data_hex) > 16:
        return None
    return int(ident, 16), bytes.fromhex(data_hex), extended


def parse_monitor_line(line: str, ts: float, id_len: int | None = None) -> CanFrame | None:
    """Dòng monitor (ATH1 ATCAF0 ATD0) -> CanFrame, hoặc None nếu là thông báo/dòng hỏng."""
    parsed = split_header_data(line, id_len)
    if parsed is None:
        return None
    arb_id, data, extended = parsed
    return CanFrame(ts, arb_id, data, extended=extended)


def _reassemble_isotp_ex(chunks: list[bytes]) -> tuple[bytes, bool]:
    """Ghép ISO-TP -> (payload, đủ_dữ_liệu). Thiếu Consecutive Frame thì đủ_dữ_liệu = False."""
    first = chunks[0]
    if not first:
        return b"", True
    pci_type, low = first[0] >> 4, first[0] & 0xF
    if pci_type == 0 and 1 <= low <= len(first) - 1:
        return first[1 : 1 + low], True
    if pci_type == 1 and len(first) >= 2:
        total = (low << 8) | first[1]
        buf = bytearray(first[2:])
        for c in chunks[1:]:
            if c and c[0] >> 4 == 2:
                buf += c[1:]
        return bytes(buf[:total]), len(buf) >= total
    return b"".join(chunks), True  # adapter không hiển thị PCI


def _reassemble_isotp(chunks: list[bytes]) -> bytes:
    return _reassemble_isotp_ex(chunks)[0]


def _is_response_pending(frame: bytes) -> bool:
    """Single Frame '03 7F <service> 78' = NRC responsePending."""
    return len(frame) >= 4 and frame[0] == 0x03 and frame[1] == 0x7F and frame[3] == 0x78


def parse_response_lines(
    lines: Iterable[str],
    id_len: int | None = None,
    ext_addr: bool = False,
    incomplete: set[int] | None = None,
) -> dict[int, bytes]:
    """Phản hồi query với ATH1 ATS0 ATCAF1 -> {ecu_id: payload (đã bỏ PCI, đã ghép multi-frame)}.

    * `ext_addr`: CAN Extended Addressing — byte đầu mỗi frame là địa chỉ tester (F1), bỏ đi trước khi ghép
      ISO-TP. F1 không thể là byte PCI hợp lệ (loại F không tồn tại) nên adapter nào đã tự bỏ byte địa chỉ thì
      frame vẫn được giữ nguyên.
    * `incomplete`: nếu truyền vào, thêm ID của ECU có phản hồi nhiều frame bị thiếu Consecutive Frame.
    * ECU trả "7F xx 78" (đang xử lý, chờ) rồi mới gửi phản hồi thật: bỏ các frame 0x78 đứng trước.
    """
    frames: dict[int, list[bytes]] = {}
    for line in lines:
        parsed = split_header_data(line, id_len)
        if parsed is None or not parsed[1]:
            continue
        data = parsed[1]
        if ext_addr and data[0] == TESTER_ADDRESS:
            if len(data) < 2:
                continue
            data = data[1:]
        frames.setdefault(parsed[0], []).append(data)
    out: dict[int, bytes] = {}
    for ecu, chunks in frames.items():
        while len(chunks) > 1 and _is_response_pending(chunks[0]):
            chunks = chunks[1:]
        payload, complete = _reassemble_isotp_ex(chunks)
        out[ecu] = payload
        if not complete and incomplete is not None:
            incomplete.add(ecu)
    return out


def compute_mask_filter(ids: list[int], extended: bool = False) -> tuple[int, int]:
    """Filter/mask kiểu ELM (ATCF/ATCM) bao trùm mọi ID: mask = các bit mà mọi ID đều giống nhau."""
    full = 0x1FFFFFFF if extended else 0x7FF
    base = ids[0]
    diff = 0
    for i in ids[1:]:
        diff |= i ^ base
    mask = full & ~diff
    return base & mask, mask


# --------------------------------------------------------------------------- driver


class Elm327:
    def __init__(self, link: ByteLink):
        self.link = link
        self.reader = LineReader()
        self.info: dict[str, str] = {}
        self.st_supported = False
        self.st_monitor_ok: bool | None = None  # None = chưa thử; False = STFAP/STMA không chạy -> dùng filter ELM
        self.protocol_num: str | None = None  # None = chưa biết (khoá điện chưa bật, ELM chưa dò được)
        self.ecu_ok: bool | None = None  # lần ensure_protocol gần nhất có ECU trả lời không (None = chưa thử)
        self._out_of_step = False  # vừa hết giờ chờ: câu trả lời cũ có thể còn tới -> phải đồng bộ lại trước lệnh sau
        self.monitoring = False
        self.monitor_cmd = "ATMA"
        self._header: str | None = None
        self._caf = True
        self._cea: int | None = None  # địa chỉ ECU đang bật CAN Extended Addressing (None = tắt)
        self._fc_header: str | None = None
        self._rx: str | None = None  # ATCRA đang đặt cho query (None = ELM tự lọc)
        self._elm_filters = False
        self._st_filters = False
        self._st_clear_cmd: str | None = None
        self._pending: list[str] = []
        self._pending_prompt = False
        # Kết quả đọc bitmap PID: dải nào đọc ĐƯỢC (0x00, 0x20, ...) và chuỗi bitmap có kết thúc hợp lệ không.
        # Chỉ được kết luận "xe không hỗ trợ PID" trong dải đã đọc được — lỗi Bluetooth giữa chừng không tính.
        self.pid_ranges_read: set[int] = set()
        self.pid_bitmap_complete = False

    # ------------------------------------------------------------------ low level

    def drain(self, max_s: float = 0.3) -> None:
        self.reader.clear()
        end = time.monotonic() + max_s
        while time.monotonic() < end:
            if not self.link.read(0.02):
                break
        self.reader.clear()

    def send_raw(self, text: str) -> None:
        self.link.write(text.encode("ascii") + b"\r")

    def read_until_prompt(self, timeout: float) -> list[str]:
        lines: list[str] = []
        end = time.monotonic() + timeout
        while True:
            remaining = end - time.monotonic()
            if remaining <= 0:
                self._out_of_step = True
                raise ElmTimeout(f"Không nhận được prompt '>' sau {timeout:.1f}s (đã nhận: {lines})")
            new, prompt = self.reader.feed(self.link.read(min(remaining, 0.05)))
            lines.extend(new)
            if prompt:
                return lines

    def _resync(self) -> None:
        """Sau khi hết giờ chờ: bỏ câu trả lời tới muộn, để lệnh sau không nhận nhầm nó (lệch 1 lệnh mãi mãi).

        Gửi dấu cách: ELM đang bận (SEARCHING...) thì dừng và về prompt, đang rảnh thì bỏ qua dấu cách.
        Không gửi CR vì CR trống = lặp lại lệnh trước. Adapter im hẳn -> ElmTimeout (transport sẽ kết nối lại).
        """
        if not self._out_of_step:
            return
        self.reader.clear()
        self.link.write(b" ")
        try:
            self.read_until_prompt(1.0)
        except ElmTimeout:  # prompt bị rơi mất trên Bluetooth mà ELM đang rảnh -> hỏi 1 lệnh vô hại
            self.send_raw("ATI")
            self.read_until_prompt(1.0)
            time.sleep(0.2)
        self.drain(0.1)
        self._out_of_step = False

    def command(self, cmd: str, timeout: float = 2.0) -> list[str]:
        if self.monitoring:
            raise ElmError("Đang ở chế độ monitor — gọi stop_monitor() trước")
        self._resync()
        self.send_raw(cmd)
        lines = self.read_until_prompt(timeout)
        echo = _norm(cmd)
        return [x for x in lines if _norm(x) != echo and not x.upper().startswith("SEARCHING")]

    def at(self, cmd: str, timeout: float = 2.0) -> list[str]:
        lines = self.command("AT" + cmd, timeout)
        if lines and lines[-1].strip() == "?":
            raise ElmUnsupported("AT" + cmd)
        return lines

    def at_ok(self, cmd: str, timeout: float = 2.0) -> bool:
        try:
            lines = self.at(cmd, timeout)
        except ElmUnsupported:
            log.debug("AT%s không được hỗ trợ", cmd)
            return False
        return any("OK" in x.upper() for x in lines)

    # ------------------------------------------------------------------ init

    def initialize(self, protocol: str = "0", timeout_ms: int = 200, adaptive: int = 1) -> dict[str, str]:
        self.drain()
        try:
            reset = self.command("ATZ", timeout=5.0)
        except ElmTimeout:
            self.drain(1.0)
            self._out_of_step = False  # ATZ khởi động lại adapter, không cần đồng bộ
            reset = self.command("ATZ", timeout=5.0)
        time.sleep(0.2)
        self.drain()
        self.info["reset"] = " ".join(reset)
        for c in ("E0", "L0", "S0", "H1", "D0", "CAF1"):
            if not self.at_ok(c):
                log.warning("Adapter không xác nhận AT%s", c)
        self._caf = True
        st = max(1, min(255, round(timeout_ms / 4)))
        self.at_ok(f"ST{st:02X}")
        self.at_ok(f"AT{adaptive}")
        self.at_ok(f"SP{protocol}")
        self.info["elm"] = " ".join(self.at("I"))
        for key, cmd in (("device", "@1"), ("voltage", "RV")):
            try:
                self.info[key] = " ".join(self.at(cmd))
            except ElmUnsupported:
                pass
        try:
            lines = self.command("STI", timeout=1.0)
            if lines and lines[-1].strip() != "?":
                self.st_supported = True
                self.info["stn"] = " ".join(lines)
        except ElmTimeout:
            self.drain()
        self._header = None
        self._cea = self._fc_header = self._rx = None  # ATZ đã đưa mọi thiết lập về mặc định
        self._elm_filters = False
        log.info("ELM init xong: %s", self.info)
        return self.info

    def ensure_protocol(self, timeout: float = 10.0) -> str | None:
        """Gửi 0100 để ELM dò/khóa protocol, rồi đọc ATDPN (ví dụ 'A6' = auto, CAN 11-bit 500k).

        `ecu_ok` cho biết ECU có trả lời không. Khoá điện chưa bật thì gọi lại sau: protocol "0" = CHƯA BIẾT.
        """
        level = logging.DEBUG if self.ecu_ok is False else logging.WARNING  # gọi lại nhiều lần khi chờ khoá điện
        try:
            self.query("0100", timeout=timeout)
            self.ecu_ok = True
        except (NegativeResponse, IncompleteResponse):
            self.ecu_ok = True
        except ElmError as exc:
            self.ecu_ok = False
            log.log(level, "0100 thất bại khi dò protocol: %s", exc)
        try:
            lines = self.at("DPN")
            num = _norm(lines[-1]) if lines else ""
            # "A6" = tự dò, đang dùng protocol 6. Protocol A (J1939) báo "A" hoặc "AA" -> chỉ bỏ tiền tố "A" khi dài 2.
            if len(num) == 2 and num[0] == "A":
                num = num[1:]
            self.protocol_num = num if len(num) == 1 and num in "123456789ABC" else None
            self.info["protocol"] = " ".join(self.at("DP"))
            self.info["protocol_num"] = self.protocol_num or ""
        except ElmUnsupported:
            pass
        return self.protocol_num

    @property
    def is_can(self) -> bool:
        return self.protocol_num in CAN_PROTOCOLS if self.protocol_num else True

    @property
    def extended_ids(self) -> bool:
        return bool(self.protocol_num and self.protocol_num in EXTENDED_PROTOCOLS)

    @property
    def id_len(self) -> int | None:
        """Số ký tự hex của CAN ID theo protocol đã chốt (3 / 8), None nếu chưa biết."""
        if not self.protocol_num:
            return None
        if self.protocol_num in EXTENDED_PROTOCOLS:
            return 8
        return 3 if self.protocol_num in STANDARD_PROTOCOLS else None

    # ------------------------------------------------------------------ query

    def _default_header(self) -> str:
        return "18DB33F1" if self.extended_ids else "7DF"

    def set_header(self, header: str | None) -> None:
        h = (header or self._default_header()).upper()
        if h == self._header:
            return
        if self._header is None and header is None:
            self._header = h  # sau ATZ header đã là mặc định
            return
        if not self.at_ok(f"SH{h}"):
            raise ElmError(f"ATSH{h} thất bại")
        self._header = h

    def set_receive_address(self, rx: str | None) -> None:
        """ATCRA <rx> cho request tuỳ biến (ECU trả lời ở ID không theo quy ước +8); None = về tự động.

        Nhớ giá trị đang đặt -> gọi lại với cùng rx không gửi lệnh AT nữa (poll nhiều DID của cùng ECU).
        """
        if rx:
            rx = rx.upper()
            if rx == self._rx:
                return
            self.at_ok(f"CRA{rx}")
            self._rx = rx
            self._elm_filters = True
        elif self._elm_filters:
            self.at_ok("CRA")
            self.at_ok("AR")
            self._elm_filters = False
            self._rx = None

    def set_extended_address(self, target: int | None, fc_header: str | None = None) -> None:
        """Bật/tắt CAN Extended Addressing cho các query tiếp theo.

        target = địa chỉ ECU (byte đầu mọi frame gửi đi, ví dụ 0x18); None = tắt (về OBD chuẩn).
        Flow control phải tự định nghĩa: ID = header tester (fc_header, ví dụ 6F1), dữ liệu = <ECU> 30 00 00 —
        thiếu bước này thì ECU chỉ gửi First Frame của phản hồi dài rồi dừng.
        """
        if target is None:
            if self._cea is not None:
                self.at_ok("CEA")
                self.at_ok("FCSM0")
                self._cea = self._fc_header = None
            return
        if not 0 <= target <= 0xFF:
            raise ValueError(f"Địa chỉ ECU phải trong 00..FF: {target}")
        fc = (fc_header or self._header or self._default_header()).upper()
        if target == self._cea and fc == self._fc_header:
            return
        if not (self.at_ok(f"FCSH{fc}") and self.at_ok(f"FCSD{target:02X}300000") and self.at_ok("FCSM1")):
            raise ElmUnsupported("Adapter không nhận lệnh flow control tuỳ biến (AT FC SH/SD/SM)")
        if not self.at_ok(f"CEA{target:02X}"):
            raise ElmUnsupported("Adapter không hỗ trợ AT CEA (CAN extended addressing, cần ELM327 v1.4 trở lên)")
        self._cea, self._fc_header = target, fc

    def set_caf(self, on: bool) -> None:
        if on != self._caf:
            self.at_ok("CAF1" if on else "CAF0")
            self._caf = on

    def query(
        self,
        request: str,
        header: str | None = None,
        timeout: float = 2.0,
        response_count: int | None = None,
        ext_addr: int | None = None,
    ) -> dict[int, bytes]:
        """Gửi 1 request ĐỌC. `ext_addr` = địa chỉ ECU khi dùng CAN Extended Addressing (BMW), None = OBD chuẩn."""
        req = _norm(request)
        if not req or len(req) % 2 or not HEX_RE.fullmatch(req):
            raise ValueError(f"Request không hợp lệ: {request!r}")
        service = int(req[:2], 16)
        if not is_read_only(req, header, ext_addr):
            raise PermissionError(f"Từ chối service 0x{service:02X}: obdpi chỉ cho phép đọc (read-only)")
        self.set_caf(True)
        self.set_header(header)
        self.set_extended_address(ext_addr, fc_header=header)
        cmd = req + (f"{response_count:X}" if response_count else "")
        lines = self.command(cmd, timeout)
        return self._parse_or_raise(lines, req, service)

    def _parse_or_raise(self, lines: list[str], req: str, service: int) -> dict[int, bytes]:
        if not lines:
            raise ElmNoData(f"{req}: không có phản hồi")
        if lines[-1].strip() == "?":
            raise ElmUnsupported(req)
        incomplete: set[int] = set()
        responses = parse_response_lines(lines, self.id_len, ext_addr=self._cea is not None, incomplete=incomplete)
        if not responses:
            raise ElmNoData(f"{req}: {' | '.join(lines)}")
        positives = {ecu: p for ecu, p in responses.items() if p and p[0] == service + 0x40}
        if positives:
            complete = {ecu: p for ecu, p in positives.items() if ecu not in incomplete}
            if not complete:
                raise IncompleteResponse(f"{req}: phản hồi nhiều frame bị thiếu ({' | '.join(lines)})")
            return complete
        neg = next((p for p in responses.values() if len(p) >= 3 and p[0] == 0x7F), None)
        if neg is not None:
            raise NegativeResponse(neg[1], neg[2])
        raise ElmNoData(f"{req}: phản hồi không khớp {' | '.join(lines)}")

    def read_supported_pids(self) -> set[int]:
        """Đọc chuỗi bitmap 0100, 0120, ... Ghi lại dải nào đọc được vào `pid_ranges_read`."""
        supported: set[int] = set()
        self.pid_ranges_read = set()
        self.pid_bitmap_complete = False
        for base in range(0x00, 0xE0, 0x20):
            if base and base not in supported:
                self.pid_bitmap_complete = True  # ECU báo không còn dải tiếp theo -> các PID sau chắc chắn không có
                break
            try:
                resp = self.query(f"01{base:02X}")
            except ElmError as exc:
                log.info("Không đọc được bitmap PID %02X: %s", base, exc)
                break
            ok = False
            for payload in resp.values():
                try:
                    supported |= decode_supported_pids(base, payload)
                    ok = True
                except ValueError:
                    pass
            if not ok:
                break
            self.pid_ranges_read.add(base)
        else:
            self.pid_bitmap_complete = True
        return supported

    def pid_support_known(self, pid: int) -> bool:
        """True nếu bitmap đã cho biết chắc PID này có/không được hỗ trợ."""
        if not self.pid_ranges_read:
            return False
        base = ((pid - 1) // 0x20) * 0x20 if pid else 0
        return base in self.pid_ranges_read or (self.pid_bitmap_complete and base > max(self.pid_ranges_read))

    def read_vin(self) -> str | None:
        try:
            resp = self.query("0902", timeout=4.0)
        except ElmError as exc:
            log.info("Không đọc được VIN: %s", exc)
            return None
        for payload in resp.values():
            vin = extract_vin(payload)
            if vin:
                return vin
        return None

    def read_dtcs(self) -> list[str]:
        try:
            resp = self.query("03", timeout=4.0)
        except ElmNoData:
            return []
        codes: list[str] = []
        for payload in resp.values():
            for c in decode_dtcs(payload, can=self.is_can):
                if c not in codes:
                    codes.append(c)
        return codes

    # ------------------------------------------------------------------ monitor

    def _clear_filters(self) -> None:
        if self._st_filters and self._st_clear_cmd:
            self.command(self._st_clear_cmd, 1.0)
            self._st_filters = False
        if self._elm_filters:
            self.at_ok("CRA")
            self.at_ok("AR")
            self._elm_filters = False
        self._rx = None

    def _set_st_filters(self, ids: list[int]) -> bool:
        width = 8 if self.extended_ids else 3
        mask = "1FFFFFFF" if self.extended_ids else "7FF"
        for clear_cmd in ("STFCP", "STFPC"):
            lines = self.command(clear_cmd, 1.0)
            if lines and lines[-1].strip() != "?":
                self._st_clear_cmd = clear_cmd
                break
        else:
            return False
        for add_cmd in ("STFAP", "STFPA"):
            ok = True
            for i in ids:
                lines = self.command(f"{add_cmd} {i:0{width}X},{mask}", 1.0)
                if not lines or lines[-1].strip() == "?":
                    ok = False
                    break
            if ok:
                self._st_filters = True
                return True
        self.command(self._st_clear_cmd, 1.0)
        return False

    def start_monitor(self, ids: list[int] | None = None, use_st: str = "auto") -> None:
        """Bắt đầu nghe bus. ids=None -> không lọc (bắt mọi frame, dễ BUFFER FULL trên bus 500k)."""
        self._resync()
        self.set_extended_address(None)  # CEA còn bật thì ELM chỉ cho qua frame có byte đầu = F1
        self.set_caf(False)
        self._clear_filters()
        cmd = "ATMA"
        if ids:
            ids = sorted(set(ids))
            st_used = False
            if self.st_supported and self.st_monitor_ok is not False and use_st in ("auto", "true"):
                st_used = self._set_st_filters(ids)
                if not st_used:
                    self.st_monitor_ok = False  # nhớ lại, không thử STFAP mỗi chu kỳ hybrid nữa
            if st_used:
                cmd = "STMA"
            elif len(ids) == 1:
                w = 8 if self.extended_ids else 3
                self.at_ok(f"CRA{ids[0]:0{w}X}")
                self._elm_filters = True
            else:
                filt, mask = compute_mask_filter(ids, self.extended_ids)
                w = 8 if self.extended_ids else 3
                self.at_ok(f"CF{filt:0{w}X}")
                self.at_ok(f"CM{mask:0{w}X}")
                self._elm_filters = True
                passing = 2 ** bin(mask ^ (0x1FFFFFFF if self.extended_ids else 0x7FF)).count("1")
                if passing > 32:
                    log.warning(
                        "Filter ELM lỏng: mask %X cho qua tới %d ID. Nên dùng adapter STN hoặc giảm số ID.", mask, passing
                    )
        self.monitor_cmd = cmd
        self._start_monitor_cmd(cmd)
        if self._pending_prompt and self._pending and self._pending[-1].strip() == "?":
            self._pending, self._pending_prompt = [], False
            self.monitoring = False
            if cmd == "STMA":
                log.info("STMA không được hỗ trợ, quay về ATMA + filter ELM (ghi nhớ cho các lần sau)")
                self.st_monitor_ok = False
                self.start_monitor(ids, use_st="false")
                return
            raise ElmUnsupported("ATMA (adapter không hỗ trợ monitor)")

    def _start_monitor_cmd(self, cmd: str) -> None:
        self.send_raw(cmd)
        self.monitoring = True
        self._pending, self._pending_prompt = [], False
        end = time.monotonic() + 0.1  # đủ để bắt "?" nếu adapter không hỗ trợ lệnh monitor
        while time.monotonic() < end:
            lines, prompt = self.reader.feed(self.link.read(0.03))
            self._pending.extend(lines)
            if prompt:
                self._pending_prompt = True
                self.monitoring = False
                break

    def restart_monitor(self) -> None:
        """Monitor bị dừng (BUFFER FULL...) -> chạy lại đúng lệnh cũ, filter vẫn giữ nguyên."""
        self._start_monitor_cmd(self.monitor_cmd)

    def read_monitor(self, timeout: float) -> tuple[list[str], bool]:
        """Trả về (các dòng, prompt_seen). prompt_seen=True nghĩa là adapter đã thoát monitor."""
        if self._pending or self._pending_prompt:
            lines, prompt = self._pending, self._pending_prompt
            self._pending, self._pending_prompt = [], False
            return lines, prompt
        lines, prompt = self.reader.feed(self.link.read(timeout))
        if prompt:
            self.monitoring = False
        return lines, prompt

    def stop_monitor(self, timeout: float = 1.0) -> list[str]:
        """Dừng monitor (gửi 1 ký tự bất kỳ) và TRẢ VỀ các dòng còn lại (frame nhận trước prompt — đừng bỏ).

        Không gửi CR khi adapter đã ở prompt vì CR trống = lặp lại lệnh trước (sẽ chạy ATMA lần nữa).
        """
        lines, self._pending = self._pending, []
        self._pending_prompt = False
        if not self.monitoring:
            return lines
        self.link.write(b"\r")
        try:
            lines += self.read_until_prompt(timeout)
        except ElmTimeout:
            self.drain()
        self.monitoring = False
        return lines

    def enter_query_mode(self) -> list[str]:
        """Chuyển từ monitor sang query. Trả về các dòng monitor còn sót (frame thật — đừng bỏ)."""
        lines = self.stop_monitor()
        self.drain(0.05)  # một số adapter còn xả vài byte sau prompt -> dọn trước khi gửi lệnh
        self._clear_filters()
        self.set_caf(True)
        return lines

    def close(self) -> None:
        try:
            if self.monitoring:
                self.stop_monitor(0.5)
        except Exception:  # noqa: BLE001 — đóng kết nối, bỏ qua lỗi
            pass
        self.link.close()
