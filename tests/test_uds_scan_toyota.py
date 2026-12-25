"""Dò dữ liệu chẩn đoán Toyota (scheme toyota): ECU 7xx + thân xe 750+xx, LID 0x21, phân tích, hồ sơ xe chạy được."""

import json
import time

import pytest
import yaml
from fake_elm import TEST_VIN, ToyotaFakeElm

from obdpi.config import ElmConfig, LinkConfig, PollRequestConfig, load_config
from obdpi.elm.protocol import Elm327
from obdpi.models import SignalUpdate
from obdpi.transports.elm import ElmTransport
from obdpi.vehicles import VehicleLibrary, probes_to_send, run_probes
from obdpi.uds_scan import (
    BMW,
    TOYOTA,
    UdsScanner,
    UdsSession,
    analyze_snapshots,
    prepare,
    render_report,
    render_vehicle_profile,
    scan_targets,
    toyota_body,
)

GEAR_CODE = {"P": 0x01, "R": 0x02, "N": 0x03, "D": 0x04}
BODY = toyota_body(0x40)


def toyota_car() -> ToyotaFakeElm:
    """Xe giả kiểu Vios: 7E1 2181 (byte 0 số, byte 2 bộ đếm), 7B0 2103 (bit 3 phanh), 7C0 2120 (bit 0 phanh tay),
    thân xe 750+40 21A7 (nhiều frame: byte 0 bit 2 cửa, byte 5 bit 7 dây an toàn). Mọi ECU có trả lời 2101."""
    counter = iter(range(10_000))
    return ToyotaFakeElm(
        std={
            "7E1": {"2101": b"\x00\x11",
                    "2181": lambda s: bytes([GEAR_CODE[s["gear"]], 0x20, next(counter) & 0xFF])},
            "7B0": {"2101": b"\x00", "2103": lambda s: bytes([0x80 | (0x08 if s["brake"] else 0), 0x00])},
            "7C0": {"2101": b"\x01", "2120": lambda s: bytes([0x10 | (0x01 if s["park"] else 0)])},
        },
        body={0x40: {"2101": b"\x02",
                     "21A7": lambda s: bytes([0x04 if s["door"] else 0, 1, 2, 3, 4, 0x80 if s["belt"] else 0, 6, 7])}},
        state={"gear": "P", "brake": False, "park": True, "door": False, "belt": True},
    )


def make_toyota() -> tuple[Elm327, ToyotaFakeElm, UdsSession, UdsScanner]:
    fake = toyota_car()
    fake.open()
    elm = Elm327(fake)
    session = UdsSession(scheme="toyota")
    prepare(elm, session)
    return elm, fake, session, UdsScanner(elm, multi_frame=session.multi_frame, scheme=TOYOTA)


def scanned() -> tuple[Elm327, ToyotaFakeElm, UdsSession, UdsScanner]:
    elm, fake, session, scanner = make_toyota()
    session.ecus = scanner.find_ecus()
    for ecu in scan_targets(session):
        scanner.scan_dids(ecu, TOYOTA.presets["chuan"], session.dids.setdefault(ecu, {}))
    return elm, fake, session, scanner


def take_all(scanner: UdsScanner, fake: ToyotaFakeElm, session: UdsSession) -> None:
    plan = [
        ("gear_P", {"gear": "P"}), ("gear_R", {"gear": "R"}), ("gear_N", {"gear": "N"}), ("gear_D", {"gear": "D"}),
        ("gear_N", {"gear": "N"}), ("gear_P", {"gear": "P"}), ("gear_D", {"gear": "D"}), ("gear_R", {"gear": "R"}),
        ("brake_on", {"brake": True}), ("brake_off", {"brake": False}),
        ("brake_on", {"brake": True}), ("brake_off", {"brake": False}),
        ("park_on", {"park": True}), ("park_off", {"park": False}),
        ("park_on", {"park": True}), ("park_off", {"park": False}),
        ("door_open", {"door": True}), ("door_closed", {"door": False}),
        ("door_open", {"door": True}), ("door_closed", {"door": False}),
        ("belt_on", {"belt": True}), ("belt_off", {"belt": False}),
        ("belt_on", {"belt": True}), ("belt_off", {"belt": False}),
    ]
    base = dict(fake.state)
    for label, change in plan:
        fake.state = {**base, **change}
        session.snapshots.append(scanner.snapshot(session.targets(), label))
    fake.state = base


# --------------------------------------------------------------------------- scheme


def test_toyota_scheme_labels_addresses_and_ranges():
    assert TOYOTA.ecu_label(0x7E1) == "7E1" and TOYOTA.ecu_label(BODY) == "750+40"
    assert TOYOTA.parse_ecu("750+40") == BODY and TOYOTA.parse_ecu("7e1") == 0x7E1
    a = TOYOTA.address(BODY)
    assert (a.header, a.rx, a.ext_addr, a.ext_rx) == ("750", "758", 0x40, 0x40)
    a = TOYOTA.address(0x7E1)
    assert (a.header, a.rx, a.ext_addr, a.ext_rx) == ("7E1", "7E9", None, None)
    assert TOYOTA.request(0x2181) == "2181" and TOYOTA.request(0x22F186) == "22F186"
    assert TOYOTA.prefix(0x2181) == bytes([0x61, 0x81]) and TOYOTA.prefix(0x22F186) == bytes([0x62, 0xF1, 0x86])
    assert TOYOTA.parse_ranges("2101-21ff, 220100-2201FF") == [(0x2101, 0x21FF), (0x220100, 0x2201FF)]
    for bad in ("2E0101-2E01FF", "2101-2201", "21FF-2101", "7DF", "", "2201-22FF"):
        with pytest.raises(ValueError):
            TOYOTA.parse_ranges(bad)
    for bad in ("7DF", "6F1", "800", "751+40", "750+100"):
        with pytest.raises(ValueError):
            TOYOTA.parse_ecu(bad)
    # chỉ quét CAN ID chẩn đoán đã biết + thân xe sau 750: không gửi frame trùng ID message thật
    assert all(e > 0xFFF or e in (0x7E0, 0x7E1, 0x7E2, 0x7B0, 0x7A1, 0x7C0, 0x7C4, 0x780, 0x791, 0x7D2)
               for e in TOYOTA.default_ecus)


def test_toyota_scan_only_sends_read_services():
    _elm, fake, _session, _scanner = scanned()
    sids = {r[:2] for (_h, _cea, r) in fake.requests}
    assert sids <= {"01", "09", "21", "22"}, sids


# --------------------------------------------------------------------------- dò + phân tích


def test_find_ecus_and_scan_lids():
    _elm, fake, session, scanner = scanned()
    assert set(session.ecus) == {0x7E1, 0x7B0, 0x7C0, BODY}
    assert scan_targets(session) == [0x7E1, 0x7C0, 0x7B0, BODY]  # thứ tự ưu tiên của scheme Toyota
    assert set(session.dids[0x7E1]) == {0x2101, 0x2181}
    assert session.dids[BODY][0x21A7] == "0001020304800607"  # phản hồi nhiều frame qua 750/758 ghép đúng
    assert ("750", 0x40, "21A7") in fake.requests


def test_snapshots_find_each_toyota_signal_and_ignore_counter():
    _elm, fake, session, scanner = scanned()
    take_all(scanner, fake, session)
    res = analyze_snapshots(session.snapshots, scheme=TOYOTA)
    gear, brake, park = res["gear"][0], res["brake"][0], res["park"][0]
    door, belt = res["door"][0], res["belt"][0]
    assert (gear.key, gear.kind, gear.pos) == ("7E1:2181", "byte", 0)
    assert (brake.key, brake.kind, brake.pos, brake.bit) == ("7B0:2103", "bit", 0, 3)
    assert (park.key, park.kind, park.bit) == ("7C0:2120", "bit", 0)
    assert (door.key, door.kind, door.pos, door.bit) == ("750+40:21A7", "bit", 0, 2)
    assert (belt.key, belt.kind, belt.pos, belt.bit) == ("750+40:21A7", "bit", 5, 7)
    for cands in res.values():  # byte 2 của 2181 là bộ đếm -> không bao giờ là ứng viên
        assert not any(c.key == "7E1:2181" and c.pos == 2 for c in cands)
    assert gear.poll_yaml() == ('{ name: gear, header: "7E1", rx: "7E9", request: "2181", byte: 0, length: 1, '
                                'map: { 1: "P", 2: "R", 3: "N", 4: "D" } }')
    assert door.poll_yaml() == ('{ name: door_open, header: "750", ext_addr: "40", ext_rx: "40", rx: "758", '
                                'request: "21A7", byte: 0, length: 1, bit: 2 }')
    report = render_report(session, res)
    assert report.startswith(TOYOTA.report_title) and "ECU 7E1 hộp số" in report


def test_suggested_profile_merges_and_drives_the_real_transport(root, tmp_path):
    """Hồ sơ xe sinh từ phiên dò Toyota ghép được lên hồ sơ adapter thật và chạy qua ElmTransport với xe giả."""
    _elm, fake, session, scanner = scanned()
    take_all(scanner, fake, session)
    session.vin = TEST_VIN
    res = analyze_snapshots(session.snapshots, scheme=TOYOTA)
    text = render_vehicle_profile(session, res, "Vios dò thử")
    out = tmp_path / "vios_do_thu.yaml"
    out.write_text(text, encoding="utf-8")
    cfg = load_config(root / "config" / "vgate_icar_pro_2s.yaml", out)
    names = {p.name for p in cfg.transport.elm.poll if p.name}
    assert {"gear", "brake_on", "parking_brake", "door_open", "seatbelt_on"} <= names
    assert "Toyota" in text and cfg.transport.elm.mode == "poll"

    car = toyota_car()
    car.state = {"gear": "N", "brake": True, "park": True, "door": True, "belt": False}
    polls = [p for p in cfg.transport.elm.poll if p.name] + [PollRequestConfig(pid="0C")]
    t = ElmTransport(ElmConfig(mode="poll", link=LinkConfig(type="tcp"), read_vehicle_info=False, poll=polls),
                     link_factory=lambda _c: car)
    events: list = []
    t.start(events.append)
    time.sleep(0.6)
    t.stop()
    got = {e.name: e.value for e in events if isinstance(e, SignalUpdate)}
    assert got["gear"] == "N" and got["brake_on"] is True and got["parking_brake"] is True
    assert got["door_open"] is True and got["seatbelt_on"] is False

    # vân tay: hồ sơ tự nhận lại đúng xe kể cả khi xe không trả lời VIN (chỉ hỏi ECU chuẩn 7E1, không hỏi 750)
    assert "fingerprint:" in text and '{ header: "7E1", rx: "7E9", request: "2181", length: 3 }' in text
    lib = VehicleLibrary(tmp_path)
    again = toyota_car()
    again.open()
    elm = Elm327(again)
    elm.initialize(protocol="6")
    elm.ensure_protocol()
    probes = run_probes(elm, probes_to_send(lib.fingerprinted(), None))
    assert lib.match(None, probes).id == "vios_do_thu"
    assert all(h != "750" for (h, _c, _r) in again.requests)
    other = ToyotaFakeElm(std={"7E1": {"2101": b"\x00"}})  # xe khác: 7E1 không có 2181 -> NRC 31
    other.open()
    elm2 = Elm327(other)
    elm2.initialize(protocol="6")
    assert lib.match(None, run_probes(elm2, probes_to_send(lib.fingerprinted(), None))) is None


def test_session_roundtrip_keeps_scheme_and_v1_files_still_load(tmp_path):
    _elm, fake, session, scanner = scanned()
    session.snapshots.append(scanner.snapshot(session.targets(), "gear_P"))
    path = tmp_path / "uds_t.json"
    session.save(path)
    raw = json.loads(path.read_text(encoding="utf-8"))
    assert raw["scheme"] == "toyota" and raw["version"] == 2 and "750+40" in raw["dids"]
    assert raw["dids"]["7E1"]["2181"]
    loaded = UdsSession.load(path)
    assert loaded.to_dict() == session.to_dict() and loaded.sch is TOYOTA
    # file BMW v1 (chưa có "scheme") vẫn đọc được như cũ
    v1 = {"format": "obdpi-uds-scan", "version": 1, "ecus": {"18": "ok"}, "dids": {"18": {"D107": "AA0100"}},
          "snapshots": [{"label": "gear_P", "ts": 1, "values": {"18:D107": "AA0100"}}]}
    old = UdsSession.from_dict(v1)
    assert old.sch is BMW and old.dids == {0x18: {0xD107: "AA0100"}}


def test_cli_toyota_rejects_bad_ecu(capsys):
    from obdpi.cli import main

    with pytest.raises(SystemExit, match="ECU Toyota"):
        main(["udsscan", "--scheme", "toyota", "--tcp", "127.0.0.1:1", "--ecus", "6F1"])


def test_profile_yaml_is_valid_yaml():
    _elm, fake, session, scanner = scanned()
    take_all(scanner, fake, session)
    text = render_vehicle_profile(session, analyze_snapshots(session.snapshots, scheme=TOYOTA), "x")
    data = yaml.safe_load(text)
    assert data["transport"]["elm"]["protocol"] == "6"
