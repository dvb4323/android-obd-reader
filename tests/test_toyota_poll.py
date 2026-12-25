"""Đường poll chẩn đoán kiểu Toyota: service 0x21, ECU thân xe 750/758, gộp request, PID dự phòng."""

import time

import pytest
from fake_elm import FakeElm, ToyotaFakeElm, _bitmap, _single

from obdpi.config import ConfigError, ElmConfig, LinkConfig, PollRequestConfig, load_config
from obdpi.elm.protocol import READ_ONLY_SERVICES, Elm327, parse_response_lines
from obdpi.models import SignalUpdate
from obdpi.transports.elm import ElmTransport

# Dữ liệu GIẢ (không phải bản đồ thật của Vios): 7E1 "21 81" byte 0 = cần số, byte 1 bit 0 = công tắc phanh;
# thân xe 40 "21 A7" (nhiều frame) byte 0 bit 2 = cửa lái mở, byte 5 bit 7 = dây an toàn đã cài.
GEAR_CODE = {"P": 0x01, "R": 0x02, "N": 0x03, "D": 0x04}


def toyota_fake(state=None, **kw) -> ToyotaFakeElm:
    return ToyotaFakeElm(
        std={"7E1": {"2181": lambda s: bytes([GEAR_CODE[s["gear"]], 0x01 if s["brake"] else 0x00, 0x55])}},
        body={0x40: {"21A7": lambda s: bytes([0x04 if s["door"] else 0, 1, 2, 3, 4, 0x80 if s["belt"] else 0, 6, 7])}},
        state=state or {"gear": "N", "brake": True, "door": False, "belt": True},
        **kw,
    )


def make_elm(fake: FakeElm) -> Elm327:
    fake.open()
    elm = Elm327(fake)
    elm.initialize()
    elm.ensure_protocol()
    return elm


def asked(fake: FakeElm, req: str) -> bool:
    """Lệnh fast_response có thêm số "response count" ở cuối (015A1) -> so theo tiền tố."""
    return any(c.replace(" ", "").startswith(req) for c in fake.sent)


def run_transport(t: ElmTransport, seconds: float) -> list:
    events: list = []
    t.start(events.append)
    time.sleep(seconds)
    t.stop()
    return events


TOYOTA_POLL = [
    PollRequestConfig(pid="0C"),
    PollRequestConfig(name="gear", header="7E1", rx="7E9", request="2181", byte=0,
                      map={1: "P", 2: "R", 3: "N", 4: "D"}),
    PollRequestConfig(name="brake_on", header="7E1", rx="7E9", request="2181", byte=1, bit=0),
    PollRequestConfig(name="door_open", header="750", rx="758", ext_addr="40", ext_rx="40", request="21A7",
                      byte=0, bit=2),
    PollRequestConfig(name="seatbelt_on", header="750", rx="758", ext_addr="40", ext_rx="40", request="21A7",
                      byte=5, bit=7),
]


# --------------------------------------------------------------------------- an toàn: chỉ đọc


def test_service_21_is_read_only_and_writes_stay_blocked():
    assert 0x21 in READ_ONLY_SERVICES
    for sid in (0x04, 0x10, 0x11, 0x14, 0x27, 0x28, 0x2E, 0x2F, 0x31, 0x34, 0x3B, 0x3D, 0x3E, 0x85):
        assert sid not in READ_ONLY_SERVICES
    elm = make_elm(toyota_fake())
    for req in ("04", "1003", "1101", "14FFFFFF", "2701", "2E0101", "3B0101", "3101FF00", "3E00"):
        with pytest.raises(PermissionError):
            elm.query(req, header="7E1")
    elm.set_receive_address("7E9")
    assert elm.query("2181", header="7E1") == {0x7E9: bytes.fromhex("6181030155")}


def test_config_rejects_write_request_even_with_toyota_addressing():
    with pytest.raises(ConfigError):
        ElmTransport(ElmConfig(mode="poll", poll=[PollRequestConfig(name="x", header="750", rx="758", ext_addr="40",
                                                                    ext_rx="40", request="3B0101")]))


# --------------------------------------------------------------------------- extended addressing kiểu Toyota


def test_parse_strips_toyota_ecu_address_byte():
    # 758 40 04 61 A7 01 02 : byte đầu là địa chỉ ECU (40), KHÔNG phải F1 như BMW
    assert parse_response_lines(["75840046" + "1A70102"], 3, ext_addr=True, ext_rx=0x40) == {
        0x758: bytes.fromhex("61A70102")}
    # mặc định vẫn kiểu BMW: chỉ bỏ F1
    assert parse_response_lines(["618F10462D10701"], 3, ext_addr=True) == {0x618: bytes.fromhex("62D10701")}


def test_body_ecu_multi_frame_needs_flow_control_and_ext_address():
    fake = toyota_fake()
    elm = make_elm(fake)
    elm.set_receive_address("758")
    resp = elm.query("21A7", header="750", ext_addr=0x40, ext_rx=0x40)
    assert resp == {0x758: bytes.fromhex("61A7000102030480" "0607")}
    assert any(c.startswith("ATFCSH750") for c in fake.sent) and "ATCEA40" in fake.sent
    # câu hỏi chuẩn sau đó: tắt CEA, về OBD chuẩn
    elm.set_receive_address(None)
    assert elm.query("010C")[0x7E8][:2] == bytes([0x41, 0x0C])
    assert fake.cea is None


def test_config_ext_rx_needs_ext_addr(tmp_path):
    p = tmp_path / "c.yaml"
    p.write_text("transport:\n  elm:\n    poll:\n      - { name: x, header: '750', rx: '758', ext_rx: '40', "
                 "request: '21A7' }\n", encoding="utf-8")
    with pytest.raises(ConfigError, match="ext_rx"):
        load_config(p)
    p.write_text("transport:\n  elm:\n    poll:\n      - { name: x, header: '750', rx: '758', ext_addr: '40', "
                 "ext_rx: '40', request: '21A7' }\n", encoding="utf-8")
    assert load_config(p).transport.elm.poll[0].ext_rx == "40"


# --------------------------------------------------------------------------- transport: gộp request + giải mã


def test_transport_reads_toyota_signals_and_asks_each_request_once_per_round():
    fake = toyota_fake()
    cfg = ElmConfig(mode="poll", link=LinkConfig(type="tcp"), read_vehicle_info=False, poll=TOYOTA_POLL)
    t = ElmTransport(cfg, link_factory=lambda _c: fake)
    events = run_transport(t, 0.6)
    got = {e.name: e.value for e in events if isinstance(e, SignalUpdate)}
    assert got["gear"] == "N" and got["brake_on"] is True
    assert got["door_open"] is False and got["seatbelt_on"] is True
    # 4 dòng poll chẩn đoán nhưng chỉ 2 câu hỏi khác nhau -> số lần hỏi 2181 = số lần hỏi 21A7 = số vòng 010C
    asked = [r for (_h, _cea, r) in fake.requests]
    rounds = asked.count("010C")
    assert rounds >= 2
    assert abs(asked.count("2181") - rounds) <= 1 and abs(asked.count("21A7") - rounds) <= 1


def test_transport_follows_state_changes():
    fake = toyota_fake()
    cfg = ElmConfig(mode="poll", link=LinkConfig(type="tcp"), read_vehicle_info=False, poll=TOYOTA_POLL)
    t = ElmTransport(cfg, link_factory=lambda _c: fake)
    events: list = []
    t.start(events.append)
    time.sleep(0.3)
    fake.state = {"gear": "D", "brake": False, "door": True, "belt": False}
    time.sleep(0.3)
    t.stop()
    last: dict = {}
    for e in events:
        if isinstance(e, SignalUpdate):
            last[e.name] = e.value
    assert last == {"rpm": 1726.0, "gear": "D", "brake_on": False, "door_open": True, "seatbelt_on": False}


def test_failed_shared_request_counts_once_and_other_requests_still_run():
    fake = toyota_fake()
    del fake.std["7E1"]["2181"]  # ECU trả 7F 21 31 cho 2181
    cfg = ElmConfig(mode="poll", link=LinkConfig(type="tcp"), read_vehicle_info=False, poll=TOYOTA_POLL)
    t = ElmTransport(cfg, link_factory=lambda _c: fake)
    events = run_transport(t, 0.4)
    names = {e.name for e in events if isinstance(e, SignalUpdate)}
    assert "door_open" in names and "gear" not in names and "brake_on" not in names
    asked = [r for (_h, _cea, r) in fake.requests]
    assert asked.count("2181") <= asked.count("010C") + 1  # lỗi cũng được nhớ trong vòng: không hỏi lại cho brake_on


# --------------------------------------------------------------------------- PID dự phòng (ga)


ACCEL_FALLBACK = [PollRequestConfig(pid="0C"), PollRequestConfig(pid="5A", signal="accel_pct"),
                  PollRequestConfig(pid="49", signal="accel_pct", calib=[15.0, 80.0])]


def test_accel_uses_5a_when_supported_and_skips_fallback():
    fake = FakeElm(responses={"0140": [_bitmap(0x40, (0x42, 0x49, 0x5A))],  # xe có cả 5A và 49
                              "0149": [_single("7E8", 0x41, 0x49, 0x80)]})
    t = ElmTransport(ElmConfig(mode="poll", link=LinkConfig(type="tcp"), poll=ACCEL_FALLBACK),
                     link_factory=lambda _c: fake)
    events = run_transport(t, 0.5)
    vals = [e.value for e in events if isinstance(e, SignalUpdate) and e.name == "accel_pct"]
    assert vals and all(v == 25.1 for v in vals)
    assert not asked(fake, "0149") and [r.shadowed for r in t.requests] == [False, False, True]


def test_accel_falls_back_to_49_when_car_has_no_5a():
    # Xe kiểu Toyota: dải 0x40 có 49 nhưng không có 5A
    fake = FakeElm(responses={"0140": [_bitmap(0x40, (0x42, 0x49))],
                              "0149": [_single("7E8", 0x41, 0x49, 0x60)]})  # 0x60 = 37.6 % thô
    t = ElmTransport(ElmConfig(mode="poll", link=LinkConfig(type="tcp"), poll=ACCEL_FALLBACK),
                     link_factory=lambda _c: fake)
    events = run_transport(t, 0.5)
    vals = [e.value for e in events if isinstance(e, SignalUpdate) and e.name == "accel_pct"]
    assert vals and vals[-1] == pytest.approx((37.647 - 15.0) / 65.0 * 100, abs=0.1)
    assert not asked(fake, "015A")
    assert [(r.unsupported, r.shadowed) for r in t.requests] == [(False, False), (True, False), (False, False)]


def test_accel_runs_only_first_entry_when_bitmap_unknown():
    fake = FakeElm(responses={"0149": [_single("7E8", 0x41, 0x49, 0x60)]})
    t = ElmTransport(ElmConfig(mode="poll", link=LinkConfig(type="tcp"), read_vehicle_info=False, poll=ACCEL_FALLBACK),
                     link_factory=lambda _c: fake)
    run_transport(t, 0.4)
    assert asked(fake, "015A") and not asked(fake, "0149")
