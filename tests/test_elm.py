import time

import pytest
from fake_elm import TEST_VIN, FakeElm, _vin_frames

from obdpi.config import ConfigError, ElmConfig, LinkConfig, PollRequestConfig
from obdpi.elm.protocol import (
    Elm327,
    LineReader,
    NegativeResponse,
    compute_mask_filter,
    parse_monitor_line,
    parse_response_lines,
)
from obdpi.models import CanFrame, LinkState, LinkStatus, SignalUpdate, VehicleInfo
from obdpi.transports.elm import ElmTransport, PollRequest


def make_elm(**kw) -> tuple[Elm327, FakeElm]:
    fake = FakeElm(**kw)
    fake.open()
    elm = Elm327(fake)
    elm.initialize()
    elm.ensure_protocol()
    return elm, fake


# --------------------------------------------------------------------------- parsing


def test_line_reader_handles_partial_and_prompt():
    r = LineReader()
    assert r.feed(b"7E804410C") == ([], False)
    assert r.feed(b"1AF8\r") == (["7E804410C1AF8"], False)
    assert r.feed(b"\r>") == ([], True)
    assert r.feed(b"OK\r\r>STOP") == (["OK"], True)
    assert r.buf == bytearray(b"STOP")


def test_parse_monitor_line():
    f = parse_monitor_line("0C07CFC0A0000000003", 1.0)
    assert f == CanFrame(1.0, 0x0C0, bytes.fromhex("7CFC0A0000000003"))
    f = parse_monitor_line("18DAF110 03 41 0D 00", 1.0)
    assert f is not None and f.extended and f.arb_id == 0x18DAF110 and f.data == bytes.fromhex("03410D00")
    assert parse_monitor_line("1A0", 1.0) == CanFrame(1.0, 0x1A0, b"")
    for bad in ("BUFFER FULL", "<RX ERROR", "", "0C0112233445566778899"):
        assert parse_monitor_line(bad, 1.0) is None


def test_parse_monitor_line_with_spaces_and_corruption():
    assert parse_monitor_line("0AA 1A 6F 1A 6F 1A 6F 1A 6F", 1.0) == CanFrame(1.0, 0x0AA, bytes.fromhex("1A6F1A6F1A6F1A6F"))
    f = parse_monitor_line("18 DA F1 10 03 41 0D 00", 1.0)
    assert f is not None and f.extended and f.arb_id == 0x18DAF110
    # các dòng hỏng thật bắt được từ ELM327-emulator (ghi xen kẽ nhiều thread) — không được thành frame giả
    for bad in ("02266 10 342F 283 23", "1394 0020 00", "260 0262 01 00", "247 06 00200283 00 3127 00",
                "0B4 002344 000AA 1A 6F 1A 6212127 00", "0250344 00 260 08 FF F1STOPPED", "C4", "TMA"):
        assert parse_monitor_line(bad, 1.0) is None, bad


def test_parse_response_isotp_multiframe():
    lines = _vin_frames(TEST_VIN.encode())
    assert lines[0].startswith("7E81014")  # First Frame, 0x14 = 20 byte
    resp = parse_response_lines(lines)
    assert resp[0x7E8] == bytes([0x49, 0x02, 0x01]) + TEST_VIN.encode()


def test_parse_response_multiple_ecus():
    resp = parse_response_lines(["7E804410C1AF8", "7E904410C1AF0", "SEARCHING..."])
    assert set(resp) == {0x7E8, 0x7E9}


def test_compute_mask_filter():
    filt, mask = compute_mask_filter([0x0C0])
    assert (filt, mask) == (0x0C0, 0x7FF)
    filt, mask = compute_mask_filter([0x1A0, 0x1A8])
    assert mask == 0x7F7 and filt == 0x1A0
    for i in (0x1A0, 0x1A8):
        assert i & mask == filt


# --------------------------------------------------------------------------- driver


def test_initialize_sends_android_init_sequence_with_headers_on():
    elm, fake = make_elm()
    for cmd in ("ATZ", "ATE0", "ATL0", "ATS0", "ATH1", "ATSP0"):
        assert cmd in fake.sent, cmd
    assert "ATH0" not in fake.sent  # bản Android tắt header -> không thấy CAN ID
    assert elm.info["elm"] == "ELM327 v2.3"
    assert elm.protocol_num == "6" and elm.is_can and not elm.extended_ids
    assert elm.st_supported is False


def test_query_pid_and_vehicle_info():
    elm, _ = make_elm()
    assert elm.query("010C")[0x7E8] == bytes([0x41, 0x0C, 0x1A, 0xF8])
    assert elm.read_vin() == TEST_VIN
    assert elm.read_dtcs() == ["P0133", "P0100"]
    assert {0x0C, 0x0D, 0x42, 0x5A} <= elm.read_supported_pids()


def test_query_refuses_write_services():
    elm, fake = make_elm()
    for req in ("04", "2E0101", "2F0101", "3101FF00", "1003", "2701"):
        with pytest.raises(PermissionError):
            elm.query(req)
    assert "04" not in fake.sent


def test_service_21_only_exact_brake_module_reads():
    """Chỉ 2 request tới 7B0 được phép; mọi request 0x21 khác bị chặn TRƯỚC khi gửi bất cứ gì tới xe."""
    elm, fake = make_elm()
    before = list(fake.sent)
    blocked = [("211F", None), ("211F", "7DF"), ("211F", "7E0"), ("211F", "780"), ("2106", "7A0"), ("2101", "7B0"),
               ("211E", "7B0"), ("215A", "7B0"), ("2105", "7B0"), ("211F00", "7B0"), ("21", "7B0"), ("2E1F", "7B0"), ("301F", "7B0")]
    for req, header in blocked:
        with pytest.raises(PermissionError):
            elm.query(req, header=header)
        with pytest.raises(ConfigError):
            PollRequest(PollRequestConfig(request=req, header=header, name="x"))
    with pytest.raises(PermissionError):
        elm.query("211F", header="7B0", ext_addr=0x40)
    assert fake.sent == before
    for reply, req, want in (("7B805611FC02000", "211F", "611fc02000"), ("7B8056106808834", "2106", "6106808834")):
        fake.responses[req] = [reply]
        assert elm.query(req, header="7B0")[0x7B8].hex() == want


def test_negative_response():
    elm, _ = make_elm()
    with pytest.raises(NegativeResponse) as ei:
        elm.query("22F011")
    assert ei.value.nrc == 0x31


def test_monitor_with_single_id_filter_and_stop():
    elm, fake = make_elm()
    elm.start_monitor([0x0C0])
    assert "ATCAF0" in fake.sent and "ATCRA0C0" in fake.sent and fake.sent[-1] == "ATMA"
    frames = []
    for _ in range(5):
        lines, _ = elm.read_monitor(0.01)
        frames += [f for f in (parse_monitor_line(x, 0) for x in lines) if f]
    assert frames and all(isinstance(f, CanFrame) for f in frames)
    elm.stop_monitor()
    assert not elm.monitoring
    elm.enter_query_mode()
    assert "ATCRA" in fake.sent and "ATAR" in fake.sent and "ATCAF1" in fake.sent
    assert elm.query("010D")[0x7E8][2] == 0


def test_monitor_uses_st_filters_when_supported():
    elm, fake = make_elm(st=True)
    assert elm.st_supported
    elm.start_monitor([0x0C0, 0x1A0])
    assert "STFAP 0C0,7FF" in fake.sent and "STFAP 1A0,7FF" in fake.sent
    assert elm.monitor_cmd == "STMA"
    elm.stop_monitor()


def test_monitor_mask_filter_for_multiple_ids_on_plain_elm():
    elm, fake = make_elm()
    elm.start_monitor([0x0C0, 0x1A0, 0x2B0, 0x3C0])
    assert any(c.startswith("ATCF") for c in fake.sent) and any(c.startswith("ATCM") for c in fake.sent)
    elm.stop_monitor()


# --------------------------------------------------------------------------- transport (thread)


def run_transport(t: ElmTransport, seconds: float) -> list:
    events: list = []
    t.start(events.append)
    time.sleep(seconds)
    t.stop()
    return events


def test_transport_poll_mode_end_to_end():
    cfg = ElmConfig(mode="poll", link=LinkConfig(type="tcp"),
                    poll=[PollRequestConfig(pid="0C"), PollRequestConfig(pid="5A", signal="accel_pct"),
                          PollRequestConfig(name="steer_deg", request="22F010", length=2, signed=True, scale=0.1)])
    t = ElmTransport(cfg, link_factory=lambda _c: FakeElm())
    events = run_transport(t, 0.5)
    updates = {e.name: e.value for e in events if isinstance(e, SignalUpdate)}
    assert updates["rpm"] == 1726.0
    assert updates["accel_pct"] == 25.1
    assert updates["steer_deg"] == pytest.approx(-18.0)
    info = next(e for e in events if isinstance(e, VehicleInfo))
    assert info.vin == TEST_VIN and [d["code"] for d in info.dtcs] == ["P0133", "P0100"]
    states = [e.state for e in events if isinstance(e, LinkStatus)]
    assert states[0] == LinkState.CONNECTING and LinkState.UP in states and states[-1] == LinkState.DOWN


def test_transport_monitor_restarts_after_buffer_full():
    cfg = ElmConfig(mode="monitor", link=LinkConfig(type="tcp"), read_vehicle_info=False)
    t = ElmTransport(cfg, monitor_ids=[0x0C0, 0x1A0], link_factory=lambda _c: FakeElm(buffer_full_every=7))
    events = run_transport(t, 0.4)
    frames = [e for e in events if isinstance(e, CanFrame)]
    assert len(frames) > 20
    assert t.stats["buffer_full"] > 0 and t.stats["monitor_restarts"] > 0


def test_transport_hybrid_mode_gets_frames_and_pids():
    cfg = ElmConfig(mode="hybrid", hybrid_monitor_ms=100, link=LinkConfig(type="tcp"), read_vehicle_info=False,
                    poll=[PollRequestConfig(pid="0C")])
    t = ElmTransport(cfg, monitor_ids=[0x0C0], link_factory=lambda _c: FakeElm())
    events = run_transport(t, 1.0)
    assert any(isinstance(e, CanFrame) for e in events)
    assert any(isinstance(e, SignalUpdate) and e.name == "rpm" for e in events)


def test_transport_reconnects_when_adapter_missing():
    cfg = ElmConfig(mode="poll", link=LinkConfig(type="tcp"), reconnect_min_s=0.05, reconnect_max_s=0.1)
    t = ElmTransport(cfg, link_factory=lambda _c: FakeElm(fail_open=True))
    events = run_transport(t, 0.5)
    downs = [e for e in events if isinstance(e, LinkStatus) and e.state == LinkState.DOWN]
    assert len(downs) >= 3 and t.stats["disconnects"] >= 2  # thử lại nhiều lần, không crash
