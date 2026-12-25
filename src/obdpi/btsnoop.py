"""Đọc Bluetooth HCI snoop log (btsnoop) -> các lệnh ELM327 mà một app khác gửi tới adapter và phản hồi của xe.

Mục đích: HỌC CÁCH HỎI xe của chính mình. Ví dụ chạy Car Scanner (hồ sơ Toyota) trên điện thoại, bật "Bluetooth HCI
snoop log" trong Developer options, làm từng thao tác (về N, đạp phanh, mở cửa...), rồi xem app đó gửi câu hỏi nào
(`ATSH7E1`, `2181`...) và byte nào trong phản hồi đổi theo thao tác. Chỉ quan sát lưu lượng giữa điện thoại và adapter
của mình — không chép code hay dữ liệu của app nào. Quy trình: docs/REVERSE_ENGINEERING.md, mục "HCI snoop".

Lớp dữ liệu: btsnoop (datalink 1001/1002) -> HCI ACL (ghép mảnh theo cờ PB) -> L2CAP (kênh RFCOMM nhận ra từ
Connection Request PSM 3, hoặc đoán theo cấu trúc frame nếu log bắt đầu sau khi đã kết nối) -> RFCOMM UIH (bỏ byte
credit) -> luồng ký tự ELM (lệnh kết thúc bằng \\r, phản hồi kết thúc bằng dấu nhắc '>').

Lưu ý riêng tư: log có VIN (phản hồi 0902) -> để trong logs/ (đã nằm trong .gitignore).
"""

from __future__ import annotations

import re
import struct
from collections import defaultdict
from dataclasses import dataclass, field
from pathlib import Path
from typing import Iterable, Iterator

from .elm.protocol import HEX_RE, TESTER_ADDRESS, parse_response_lines

BTSNOOP_MAGIC = b"btsnoop\x00"
DATALINK_H1 = 1001  # HCI không đóng gói: loại gói nằm trong cờ
DATALINK_H4 = 1002  # HCI UART (H4): byte đầu = loại gói
UNIX_EPOCH_US = 0x00DCDDB30F2F8000  # btsnoop đếm µs từ năm 0; đây là 1970-01-01
H4_ACL = 0x02
L2CAP_SIGNALING = 0x0001
PSM_RFCOMM = 0x0003
RFCOMM_UIH = 0xEF


class BtsnoopError(ValueError):
    pass


@dataclass
class Record:
    ts: float  # giây Unix
    sent: bool  # True = điện thoại gửi đi (host -> controller), False = nhận về
    data: bytes  # gói HCI (đã bỏ byte loại H4)
    acl: bool


def read_records(path: Path | str) -> Iterator[Record]:
    raw = Path(path).read_bytes()
    if raw[:8] != BTSNOOP_MAGIC:
        raise BtsnoopError(f"{path}: không phải file btsnoop (thiếu chữ ký 'btsnoop')")
    version, datalink = struct.unpack_from(">II", raw, 8)
    if datalink not in (DATALINK_H1, DATALINK_H4):
        raise BtsnoopError(f"{path}: datalink {datalink} chưa hỗ trợ (cần 1001 hoặc 1002)")
    pos = 16
    while pos + 24 <= len(raw):
        _orig, incl, flags, _drops, ts_us = struct.unpack_from(">IIIIq", raw, pos)
        pos += 24
        data = raw[pos : pos + incl]
        pos += incl
        if len(data) < incl:
            break  # file bị cắt giữa chừng (bugreport đang ghi) -> bỏ bản ghi cuối
        sent = not (flags & 0x01)
        if datalink == DATALINK_H4:
            if not data:
                continue
            acl, data = data[0] == H4_ACL, data[1:]
        else:
            acl = not (flags & 0x02)
        yield Record((ts_us - UNIX_EPOCH_US) / 1e6, sent, data, acl)


# --------------------------------------------------------------------------- ACL -> L2CAP -> RFCOMM


def parse_rfcomm(pdu: bytes) -> tuple[int, bytes] | None:
    """Một frame RFCOMM -> (DLCI, dữ liệu) nếu là UIH mang dữ liệu; None nếu không phải / hỏng."""
    if len(pdu) < 4 or not pdu[0] & 0x01:
        return None
    dlci = pdu[0] >> 2
    ctrl = pdu[1]
    if ctrl & 0xEF != RFCOMM_UIH:
        return None
    if pdu[2] & 0x01:
        length, hdr = pdu[2] >> 1, 3
    else:
        if len(pdu) < 5:
            return None
        length, hdr = (pdu[2] >> 1) | (pdu[3] << 7), 4
    if ctrl & 0x10 and dlci:  # UIH có cờ P/F trên kênh dữ liệu = có 1 byte credit (credit-based flow control)
        hdr += 1
    if hdr + length + 1 != len(pdu):  # +1 byte FCS
        return None
    return dlci, pdu[hdr : hdr + length]


@dataclass
class Chunk:
    ts: float
    sent: bool
    data: bytes


def rfcomm_chunks(records: Iterable[Record]) -> list[Chunk]:
    """Ghép ACL -> L2CAP, nhận ra kênh RFCOMM, trả về dữ liệu SPP theo thứ tự thời gian."""
    partial: dict[tuple[int, bool], tuple[float, bytearray, int]] = {}
    pdus: list[tuple[float, bool, int, int, bytes]] = []  # (ts, sent, handle, cid, payload)
    for rec in records:
        if not rec.acl or len(rec.data) < 4:
            continue
        hf, length = struct.unpack_from("<HH", rec.data, 0)
        handle, pb = hf & 0x0FFF, (hf >> 12) & 0x3
        body = rec.data[4 : 4 + length]
        key = (handle, rec.sent)
        if pb == 0b01:  # mảnh tiếp theo
            if key not in partial:
                continue
            ts, buf, need = partial[key]
            buf += body
        else:  # mảnh đầu (00 / 10) hoặc PDU hoàn chỉnh (11)
            if len(body) < 4:
                continue
            ts, buf, need = rec.ts, bytearray(body), struct.unpack_from("<H", body, 0)[0] + 4
        if len(buf) >= need:
            partial.pop(key, None)
            l2len, cid = struct.unpack_from("<HH", buf, 0)
            pdus.append((ts, rec.sent, handle, cid, bytes(buf[4 : 4 + l2len])))
        else:
            partial[key] = (ts, buf, need)

    # Kênh RFCOMM: Connection Request PSM 3 (source CID) + Connection Response (destination CID)
    rfcomm: dict[int, set[int]] = defaultdict(set)
    asked: dict[tuple[int, int], int] = {}  # (handle, source CID của bên hỏi) -> PSM
    for _ts, _sent, handle, cid, payload in pdus:
        if cid != L2CAP_SIGNALING:
            continue
        pos = 0
        while pos + 4 <= len(payload):
            code, _ident, ln = struct.unpack_from("<BBH", payload, pos)
            body = payload[pos + 4 : pos + 4 + ln]
            pos += 4 + ln
            if code == 0x02 and len(body) >= 4:  # Connection Request: PSM, Source CID
                psm, scid = struct.unpack_from("<HH", body, 0)
                asked[(handle, scid)] = psm
                if psm == PSM_RFCOMM:
                    rfcomm[handle].add(scid)
            elif code == 0x03 and len(body) >= 6:  # Connection Response: Dest CID, Source CID, Result
                dcid, scid, result = struct.unpack_from("<HHH", body, 0)
                if result == 0 and asked.get((handle, scid)) == PSM_RFCOMM:
                    rfcomm[handle].add(dcid)
    guess = not rfcomm  # log bắt đầu sau khi đã kết nối -> đoán theo cấu trúc frame trên mọi kênh động

    chunks: list[Chunk] = []
    for ts, sent, handle, cid, payload in pdus:
        if cid < 0x0040 or (not guess and cid not in rfcomm.get(handle, ())):
            continue
        frame = parse_rfcomm(payload)
        if frame is None or frame[0] == 0 or not frame[1]:
            continue
        chunks.append(Chunk(ts, sent, frame[1]))
    return chunks


# --------------------------------------------------------------------------- luồng ELM -> các lượt hỏi/đáp


@dataclass
class ElmLine:
    ts: float
    sent: bool
    text: str  # "" + prompt=True = dấu nhắc '>'
    prompt: bool = False


def elm_lines(chunks: Iterable[Chunk]) -> list[ElmLine]:
    out: list[ElmLine] = []
    bufs: dict[bool, tuple[float, str]] = {}
    for c in chunks:
        ts0, buf = bufs.get(c.sent, (c.ts, ""))
        if not buf:
            ts0 = c.ts
        buf += c.data.decode("latin-1")
        while True:
            seps = [i for i in (buf.find("\r"), buf.find("\n"), -1 if c.sent else buf.find(">")) if i >= 0]
            if not seps:
                break
            i = min(seps)
            text = buf[:i].strip()
            if text:
                out.append(ElmLine(ts0, c.sent, text))
            if not c.sent and buf[i] == ">":
                out.append(ElmLine(c.ts, False, "", prompt=True))
            buf = buf[i + 1 :]
            ts0 = c.ts
        bufs[c.sent] = (ts0, buf)
    return out


@dataclass
class Context:
    header: str | None = None  # ATSH
    rx: str | None = None  # ATCRA
    cea: int | None = None  # ATCEA
    headers_on: bool | None = None  # ATH1/ATH0; None = log bắt đầu giữa chừng -> đoán theo dòng phản hồi

    def key(self) -> str:
        parts = [self.header or "mặc định"]
        if self.cea is not None:
            parts.append(f"ext {self.cea:02X}")
        if self.rx:
            parts.append(f"nhận {self.rx}")
        return " · ".join(parts)


@dataclass
class Exchange:
    ts: float
    command: str  # đã chuẩn hoá (chữ hoa, bỏ dấu cách)
    ctx: Context
    lines: list[str] = field(default_factory=list)

    @property
    def request(self) -> str | None:
        """Lệnh hex (không phải AT/ST) -> request đã bỏ số "response count" ở cuối."""
        c = self.command
        if c.startswith(("AT", "ST", "VT")) or not HEX_RE.fullmatch(c):
            return None
        return c[:-1] if len(c) % 2 else c


def _apply_at(ctx: Context, cmd: str) -> Context:
    c = Context(ctx.header, ctx.rx, ctx.cea, ctx.headers_on)
    if cmd in ("ATZ", "ATD", "ATWS"):
        return Context(headers_on=False)  # mặc định của ELM: ATH0
    if cmd.startswith("ATSH"):
        c.header = cmd[4:] or None
    elif cmd == "ATCRA" or cmd == "ATAR":
        c.rx = None
    elif cmd.startswith("ATCRA"):
        c.rx = cmd[5:]
    elif cmd == "ATCEA":
        c.cea = None
    elif cmd.startswith("ATCEA") and HEX_RE.fullmatch(cmd[5:]):
        c.cea = int(cmd[5:], 16)
    elif cmd in ("ATH0", "ATH1"):
        c.headers_on = cmd == "ATH1"
    return c


def exchanges(lines: Iterable[ElmLine]) -> list[Exchange]:
    out: list[Exchange] = []
    ctx = Context()
    cur: Exchange | None = None
    for ln in lines:
        if ln.sent:
            cmd = ln.text.upper().replace(" ", "")
            if cmd.startswith("AT"):
                ctx = _apply_at(ctx, cmd)
            cur = Exchange(ln.ts, cmd, ctx)
            out.append(cur)
        elif ln.prompt:
            cur = None
        elif cur is not None:
            t = ln.text.strip()
            if t.upper().replace(" ", "") != cur.command:  # bỏ dòng echo (ATE1)
                cur.lines.append(t)
    return out


_MF_LINE = re.compile(r"^([0-9A-F]):\s*(.*)$")


def _looks_headered(line: str) -> bool:
    """Dòng có CAN ID ở đầu: "7E9 05 61 ..." hoặc "7E9056181..." (11-bit -> độ dài lẻ)."""
    tokens = line.upper().split()
    if len(tokens) > 1:
        return len(tokens[0]) in (3, 8) and all(HEX_RE.fullmatch(t) for t in tokens)
    return bool(tokens) and HEX_RE.fullmatch(tokens[0]) is not None and len(tokens[0]) % 2 == 1 and len(tokens[0]) > 3
_SKIP = ("SEARCHING", "OK", "?", "STOPPED", "BUS INIT")


def decode_response(ex: Exchange) -> dict[str, bytes]:
    """Phản hồi -> {ECU: payload đã bỏ PCI}. ECU = CAN ID khi app bật header (ATH1), "?" khi không."""
    req = ex.request
    if req is None:
        return {}
    sid = int(req[:2], 16)
    lines = [x for x in ex.lines if not x.upper().startswith(_SKIP)]
    if not lines:
        return {}
    headered = ex.ctx.headers_on
    if headered is None:
        headered = not any(_MF_LINE.match(x.upper()) for x in lines) and any(_looks_headered(x) for x in lines)
    if headered:
        cands = [ex.ctx.cea, TESTER_ADDRESS] if ex.ctx.cea is not None else [TESTER_ADDRESS]
        best: dict[int, bytes] = {}
        for ext_rx in cands:
            resp = parse_response_lines(lines, ext_addr=ex.ctx.cea is not None, ext_rx=ext_rx)
            if any(p and p[0] in (sid + 0x40, 0x7F) for p in resp.values()):
                return {f"{k:X}": v for k, v in resp.items()}
            best = best or resp
        return {f"{k:X}": v for k, v in best.items()}
    # Không header (ATH0): "61 81 03 01 55" hoặc nhiều frame "00A" / "0: 61 A7 ..." / "1: ..."
    data = ""
    total: int | None = None
    for x in lines:
        u = x.upper().replace(" ", "")
        m = _MF_LINE.match(x.upper())
        if m:
            data += m.group(2).replace(" ", "")
        elif HEX_RE.fullmatch(u) and len(u) == 3 and total is None and not data:
            total = int(u, 16)
        elif HEX_RE.fullmatch(u) and len(u) % 2 == 0:
            data += u
    if not data:
        return {}
    payload = bytes.fromhex(data)
    return {"?": payload[:total] if total else payload}


# --------------------------------------------------------------------------- tổng hợp


@dataclass
class RequestStats:
    ctx: Context
    request: str
    samples: list[tuple[float, str, bytes]] = field(default_factory=list)  # (ts, ECU, dữ liệu sau prefix) dương
    negatives: dict[int, int] = field(default_factory=dict)  # NRC -> số lần
    no_answer: int = 0

    @property
    def prefix_len(self) -> int:
        return len(self.request) // 2  # 61 + LID / 62 + DID hi lo / 41 + PID: dài bằng request

    def changed_bytes(self) -> dict[int, list[tuple[float, int]]]:
        """byte -> các lần giá trị đổi (ts, giá trị mới), chỉ những byte có từ 2 giá trị trở lên."""
        out: dict[int, list[tuple[float, int]]] = {}
        width = max((len(d) for _t, _e, d in self.samples), default=0)
        for i in range(width):
            seq: list[tuple[float, int]] = []
            for ts, _e, d in self.samples:
                if i < len(d) and (not seq or seq[-1][1] != d[i]):
                    seq.append((ts, d[i]))
            if len({v for _t, v in seq}) > 1:
                out[i] = seq
        return out


def changed_bits(seq: list[tuple[float, int]]) -> list[int]:
    """Các bit có đổi giữa những giá trị đã thấy của một byte (1 bit = tín hiệu đúng/sai: phanh, cửa...)."""
    diff = 0
    for _t, v in seq:
        diff |= v ^ seq[0][1]
    return [b for b in range(8) if diff >> b & 1]


def summarize(exs: Iterable[Exchange]) -> list[RequestStats]:
    groups: dict[tuple[str, str], RequestStats] = {}
    for ex in exs:
        req = ex.request
        if req is None:
            continue
        st = groups.setdefault((ex.ctx.key(), req), RequestStats(ex.ctx, req))
        resp = decode_response(ex)
        sid = int(req[:2], 16)
        prefix = bytes([sid + 0x40]) + bytes.fromhex(req[2:])
        pos = next(((e, p) for e, p in resp.items() if p.startswith(prefix)), None)
        if pos is not None:
            st.samples.append((ex.ts, pos[0], pos[1][len(prefix) :]))
            continue
        neg = next((p for p in resp.values() if len(p) >= 3 and p[0] == 0x7F), None)
        if neg is not None:
            st.negatives[neg[2]] = st.negatives.get(neg[2], 0) + 1
        else:
            st.no_answer += 1
    return list(groups.values())


def _rx_for(st: RequestStats) -> str | None:
    ecus = {e for _t, e, _d in st.samples if e != "?"}
    if len(ecus) == 1:
        return next(iter(ecus))
    if st.ctx.rx:
        return st.ctx.rx
    h = st.ctx.header
    if h and len(h) == 3 and st.ctx.cea is None:
        return f"{int(h, 16) + 8:03X}"
    return None


def poll_yaml(st: RequestStats) -> list[str]:
    """Khung dòng poll cho các byte có đổi -> dán vào vehicles/<xe>.yaml rồi đặt tên tín hiệu thật."""
    out: list[str] = []
    rx = _rx_for(st)
    fields = []
    if st.ctx.header:
        fields.append(f'header: "{st.ctx.header}"')
    if rx:
        fields.append(f'rx: "{rx}"')
    if st.ctx.cea is not None:
        fields.append(f'ext_addr: "{st.ctx.cea:02X}"')
        # Toyota thân xe trả về chính địa chỉ ECU ở byte đầu; BMW trả về F1 (mặc định, không cần ghi)
        if rx and rx.upper() not in (f"{0x600 + st.ctx.cea:03X}",):
            fields.append(f'ext_rx: "{st.ctx.cea:02X}"')
    base = ", ".join(fields)
    tag = "_".join(x.lower() for x in (st.ctx.header or "def", f"{st.ctx.cea:02x}" if st.ctx.cea is not None else "",
                                       st.request) if x)
    for i, seq in st.changed_bytes().items():
        vals = " -> ".join(f"{v:02X}" for _t, v in seq[:8]) + (" ..." if len(seq) > 8 else "")
        bits = changed_bits(seq)
        one = f", bit: {bits[0]}" if len(bits) == 1 else ""
        out.append(f"      # {st.ctx.key()} {st.request}: byte {i} đổi {vals} — đặt tên + kiểm tra bit/map")
        out.append(f'      - {{ name: "todo_{tag}_b{i}{"_bit" + str(bits[0]) if one else ""}", '
                   f'{base + ", " if base else ""}request: "{st.request}", byte: {i}{one} }}')
    return out


def render_report(stats: list[RequestStats], lines: list[ElmLine], t0: float | None, transcript: bool,
                  with_yaml: bool) -> str:
    import datetime as dt

    def rel(ts: float) -> str:
        return f"{ts - t0:8.2f}s" if t0 is not None else f"{ts:.2f}"

    def clock(ts: float) -> str:
        return dt.datetime.fromtimestamp(ts).strftime("%H:%M:%S")

    out: list[str] = []
    if transcript:
        out.append("== Bản ghi lệnh (-> gửi tới adapter, <- adapter trả lời) ==")
        for ln in lines:
            if not ln.prompt:
                out.append(f"{rel(ln.ts)} {clock(ln.ts)} {'->' if ln.sent else '<-'} {ln.text}")
        out.append("")
    reqs = [s for s in stats if s.samples or s.negatives]
    out.append(f"== Các câu hỏi chẩn đoán ({len(reqs)} câu có phản hồi) ==")
    out.append("Byte đánh số sau tiền tố phản hồi (61 <LID> / 62 <DID> / 41 <PID>) = trường `byte` của dòng poll.")
    for st in sorted(reqs, key=lambda s: (s.ctx.key(), s.request)):
        ecus = sorted({e for _t, e, _d in st.samples})
        n = len(st.samples)
        head = f"[{st.ctx.key()}] {st.request}: {n} phản hồi dương"
        if ecus and ecus != ["?"]:
            head += f" từ {', '.join(ecus)}"
        if st.negatives:
            head += " · âm " + ", ".join(f"NRC {k:02X}×{v}" for k, v in sorted(st.negatives.items()))
        if st.no_answer:
            head += f" · không trả lời {st.no_answer}"
        out.append(head)
        if st.samples:
            out.append(f"    mẫu: {st.samples[-1][2].hex(' ').upper()}")
            changed = st.changed_bytes()
            if not changed:
                out.append("    không byte nào đổi trong phiên")
            for i, seq in changed.items():
                steps = ", ".join(f"{v:02X}@{rel(t).strip()}({clock(t)})" for t, v in seq[:8])
                bits = changed_bits(seq)
                out.append(f"    byte {i}: {steps}{' ...' if len(seq) > 8 else ''}  [bit đổi: "
                           f"{' '.join(map(str, bits))}]")
    if with_yaml:
        out.append("")
        out.append("== Khung dòng poll (dán vào transport.elm.poll của vehicles/<xe>.yaml, sửa name/bit/map) ==")
        for st in reqs:
            out.extend(poll_yaml(st))
    return "\n".join(out)


def analyze_file(path: Path | str, transcript: bool = False, with_yaml: bool = False) -> str:
    chunks = rfcomm_chunks(read_records(path))
    if not chunks:
        raise BtsnoopError(f"{path}: không thấy dữ liệu RFCOMM (SPP). Log có được bật TRƯỚC khi app kết nối adapter "
                           "không? Thử tắt/bật Bluetooth sau khi bật HCI snoop log rồi ghi lại.")
    lines = elm_lines(chunks)
    exs = exchanges(lines)
    t0 = lines[0].ts if lines else None
    head = (f"File {Path(path).name}: {len(chunks)} gói SPP, {sum(1 for x in lines if x.sent)} lệnh, "
            f"{sum(1 for e in exs if e.request)} câu hỏi tới xe")
    return head + "\n\n" + render_report(summarize(exs), lines, t0, transcript, with_yaml)
