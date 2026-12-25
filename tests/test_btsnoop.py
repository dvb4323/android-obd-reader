"""btsnoop: HCI snoop log -> lệnh ELM + byte đổi theo thao tác. File log được dựng tay ở mức byte."""

import struct

import pytest

from obdpi.btsnoop import (
    UNIX_EPOCH_US,
    BtsnoopError,
    analyze_file,
    elm_lines,
    exchanges,
    parse_rfcomm,
    poll_yaml,
    read_records,
    rfcomm_chunks,
    summarize,
)
from obdpi.cli import main as cli_main

PHONE_CID, ADAPTER_CID, HANDLE = 0x0040, 0x0041, 0x000B


def _record(ts: float, sent: bool, h4: bytes) -> bytes:
    return struct.pack(">IIIIq", len(h4), len(h4), 0 if sent else 1, 0, int(ts * 1e6) + UNIX_EPOCH_US) + h4


def _acl(pb: int, payload: bytes) -> bytes:
    return bytes([0x02]) + struct.pack("<HH", HANDLE | (pb << 12), len(payload)) + payload


def _l2cap(cid: int, payload: bytes) -> bytes:
    return struct.pack("<HH", len(payload), cid) + payload


def _uih(data: bytes, dlci: int = 2, credit: int | None = None) -> bytes:
    ln = bytes([(len(data) << 1) | 1]) if len(data) < 128 else bytes([(len(data) & 0x7F) << 1, len(data) >> 7])
    head = bytes([(dlci << 2) | 0x03, 0xFF if credit is not None else 0xEF]) + ln
    return head + (bytes([credit]) if credit is not None else b"") + data + b"\x5a"  # byte cuối = FCS (không kiểm)


def build_log(session: list[tuple[float, bool, str]], connect: bool = True, fragment_long: bool = True) -> bytes:
    out = bytearray(b"btsnoop\x00" + struct.pack(">II", 1, 1002))
    if connect:
        req = struct.pack("<BBHHH", 0x02, 1, 4, 0x0003, PHONE_CID)  # Connection Request PSM 3 (RFCOMM)
        rsp = struct.pack("<BBHHHHH", 0x03, 1, 8, ADAPTER_CID, PHONE_CID, 0, 0)
        out += _record(0.0, True, _acl(0b10, _l2cap(0x0001, req)))
        out += _record(0.01, False, _acl(0b10, _l2cap(0x0001, rsp)))
    for i, (ts, sent, text) in enumerate(session):
        frame = _uih(text.encode("ascii"), credit=1 if i % 3 == 0 else None)
        pdu = _l2cap(ADAPTER_CID if sent else PHONE_CID, frame)
        if fragment_long and len(pdu) > 20:  # ACL bị chia 2 mảnh: phải ghép lại theo cờ PB
            out += _record(ts, sent, _acl(0b10, pdu[:9]))
            out += _record(ts, sent, _acl(0b01, pdu[9:]))
        else:
            out += _record(ts, sent, _acl(0b10, pdu))
    out += _record(99.0, True, bytes([0x01, 0x03, 0x0C, 0x00]))  # gói HCI command: phải bị bỏ qua
    return bytes(out)


def toyota_session() -> list[tuple[float, bool, str]]:
    s: list[tuple[float, bool, str]] = []
    t = 1.0

    def ask(cmd: str, *answer: str) -> None:
        nonlocal t
        s.append((t, True, cmd + "\r"))
        s.append((t + 0.02, False, "".join(a + "\r" for a in answer) + "\r>"))
        t += 1.0

    ask("ATZ", "ATZ", "", "ELM327 v2.3")
    ask("ATE0", "ATE0", "OK")
    ask("ATH1", "OK")
    ask("ATSP6", "OK")
    ask("0100", "SEARCHING...", "7E8 06 41 00 98 3B 80 13")
    ask("ATSH7E1", "OK")
    ask("ATCRA7E9", "OK")
    ask("21811", "7E9 05 61 81 03 01 55")  # N, phanh đạp (có số "response count" ở cuối lệnh)
    ask("21811", "7E9056181030155")  # không dấu cách
    ask("21811", "7E9056181040055")  # D, nhả phanh
    ask("21821", "7E9037F2112")  # NRC 12
    ask("ATSH750", "OK")
    ask("ATCEA40", "OK")
    ask("ATCRA758", "OK")
    ask("21A7", "7584010" + "0A61A7000102", "7584021" + "0304800607")  # cửa đóng
    ask("21A7", "7584010" + "0A61A7040102", "7584021" + "0304800607")  # cửa mở
    ask("ATCEA", "OK")
    return s


# --------------------------------------------------------------------------- lớp dưới


def test_parse_rfcomm_handles_credit_and_long_length():
    assert parse_rfcomm(_uih(b"0100\r")) == (2, b"0100\r")
    assert parse_rfcomm(_uih(b"0100\r", credit=5)) == (2, b"0100\r")
    long = b"x" * 200
    assert parse_rfcomm(_uih(long)) == (2, long)
    assert parse_rfcomm(b"\x03\x3f\x01\x1c") is None  # SABM / không phải UIH


def test_reads_records_and_reassembles_fragmented_acl(tmp_path):
    p = tmp_path / "btsnoop_hci.log"
    p.write_bytes(build_log(toyota_session()))
    recs = list(read_records(p))
    assert recs[0].sent and not recs[1].sent and recs[0].ts == pytest.approx(0.0, abs=1e-6)
    chunks = rfcomm_chunks(recs)
    sent = b"".join(c.data for c in chunks if c.sent).decode()
    assert "ATSH750\r" in sent and "21A7\r" in sent
    assert "7584021" in b"".join(c.data for c in chunks if not c.sent).decode()


def test_rejects_non_btsnoop_file(tmp_path):
    p = tmp_path / "x.log"
    p.write_bytes(b"not a snoop log at all")
    with pytest.raises(BtsnoopError):
        list(read_records(p))


# --------------------------------------------------------------------------- hỏi/đáp + tổng hợp


def _stats(log: bytes, tmp_path):
    p = tmp_path / "b.log"
    p.write_bytes(log)
    exs = exchanges(elm_lines(rfcomm_chunks(read_records(p))))
    return {(s.ctx.key(), s.request): s for s in summarize(exs)}


def test_finds_requests_context_and_changed_bytes(tmp_path):
    st = _stats(build_log(toyota_session()), tmp_path)
    gear = st[("7E1 · nhận 7E9", "2181")]
    assert len(gear.samples) == 3 and {e for _t, e, _d in gear.samples} == {"7E9"}
    changed = gear.changed_bytes()
    assert sorted(changed) == [0, 1]
    assert [v for _t, v in changed[0]] == [0x03, 0x04] and [v for _t, v in changed[1]] == [0x01, 0x00]
    assert st[("7E1 · nhận 7E9", "2182")].negatives == {0x12: 1}
    door = st[("750 · ext 40 · nhận 758", "21A7")]
    assert door.samples[0][2] == bytes.fromhex("0001020304800607")
    assert sorted(door.changed_bytes()) == [0]


def test_yaml_stub_has_toyota_addressing(tmp_path):
    st = _stats(build_log(toyota_session()), tmp_path)
    body = "\n".join(poll_yaml(st[("750 · ext 40 · nhận 758", "21A7")]))
    for part in ('header: "750"', 'rx: "758"', 'ext_addr: "40"', 'ext_rx: "40"', 'request: "21A7"', "byte: 0",
                 "bit: 2"):  # cửa: chỉ bit 2 đổi (00 -> 04) -> khung ghi luôn bit
        assert part in body
    gear = "\n".join(poll_yaml(st[("7E1 · nhận 7E9", "2181")]))
    assert 'header: "7E1"' in gear and 'rx: "7E9"' in gear and "ext_addr" not in gear
    assert "byte: 0" in gear and "byte: 1" in gear


def test_headers_off_multiframe_and_guessed_channel(tmp_path):
    s = [(1.0, True, "ATH0\r"), (1.1, False, "OK\r\r>"),
         (2.0, True, "21A7\r"), (2.1, False, "00A\r0: 61 A7 00 01 02 03\r1: 04 80 06 07 00 00 00\r\r>"),
         (3.0, True, "0105\r"), (3.1, False, "41 05 82\r\r>")]
    st = _stats(build_log(s, connect=False), tmp_path)  # log bắt đầu sau khi đã kết nối: không có L2CAP Connect
    assert st[("mặc định", "21A7")].samples[0][2] == bytes.fromhex("0001020304800607")
    assert st[("mặc định", "0105")].samples[0][2] == bytes([0x82])


def test_cli_prints_report_and_yaml(tmp_path, capsys):
    p = tmp_path / "btsnoop_hci.log"
    p.write_bytes(build_log(toyota_session()))
    cli_main(["btsnoop", str(p), "--yaml", "--transcript"])
    out = capsys.readouterr().out
    assert "-> ATSH7E1" in out and "2181: 3 phản hồi dương từ 7E9" in out
    assert "byte 0: 03@" in out and 'ext_rx: "40"' in out
    assert analyze_file(p).count("[") >= 3


def test_cli_explains_missing_rfcomm(tmp_path):
    p = tmp_path / "empty.log"
    p.write_bytes(b"btsnoop\x00" + struct.pack(">II", 1, 1002))
    with pytest.raises(SystemExit, match="RFCOMM"):
        cli_main(["btsnoop", str(p)])
