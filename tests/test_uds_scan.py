"""Dò DID BMW (CAN Extended Addressing) — driver ELM, scanner, phân tích ảnh chụp, gợi ý YAML chạy được thật."""

import itertools
import time

import pytest
import yaml
from fake_elm import TEST_VIN, BmwFakeElm, _vin_frames

from obdpi.config import ConfigError, ElmConfig, LinkConfig, PollRequestConfig, load_config
from obdpi.elm.protocol import Elm327, IncompleteResponse, NegativeResponse, parse_response_lines
from obdpi.models import SignalUpdate
from obdpi.transports.elm import ElmTransport
from obdpi.uds_scan import (
    Snapshot,
    UdsScanner,
    UdsSession,
    analyze_snapshots,
    parse_ranges,
    prepare,
    render_report,
    scan_targets,
)

GEAR_CODE = {"P": 0x01, "R": 0x02, "N": 0x03, "D": 0x04}


def bmw_car() -> tuple[dict, dict]:
    """Xe giả: EGS 18 (số + 1 DID bộ đếm + 1 DID dài), DSC 29 (phanh bit 1, phanh tay ĐẢO bit 0), EPS 30 (góc lái)."""
    counter = itertools.count()
    ecus = {
        0x18: {
            0xF186: b"\x01",
            0xD107: lambda st: bytes([0xAA, GEAR_CODE[st["gear"]], 0x00]),
            0xD108: lambda st: bytes([next(counter) & 0xFF, 0x10]),  # bộ đếm: đổi mỗi lần đọc
            0xD1F0: bytes(range(12)),  # 15 byte payload -> nhiều frame
        },
        0x29: {
            0xD200: lambda st: bytes([0x40 | (0x02 if st["brake"] else 0x00), 0x00]),
            0xD201: lambda st: bytes([0x00 if st["park"] else 0x01]),
        },
        0x30: {
            0xD300: lambda st: int(st["steer"] * 10).to_bytes(2, "big", signed=True) + b"\x55",
        },
    }
    state = {"gear": "P", "brake": False, "park": True, "steer": 0.0}
    return ecus, state


def make_bmw(**kw) -> tuple[Elm327, BmwFakeElm, UdsSession]:
    ecus, state = bmw_car()
    fake = BmwFakeElm(ecus, state, **kw)
    fake.open()
    elm = Elm327(fake)
    session = UdsSession()
    prepare(elm, session)
    return elm, fake, session


# --------------------------------------------------------------------------- driver ELM


def test_parse_strips_tester_address_and_skips_response_pending():
    assert parse_response_lines(["618F10462D10701"], 3, ext_addr=True) == {0x618: bytes.fromhex("62D10701")}
    # adapter đã tự bỏ byte địa chỉ: F1 không phải PCI hợp lệ nên vẫn hiểu đúng
    assert parse_response_lines(["6180462D10701"], 3, ext_addr=True) == {0x618: bytes.fromhex("62D10701")}
    assert parse_response_lines(["618F1037F2278", "618F10462D10701"], 3, ext_addr=True) == {
        0x618: bytes.fromhex("62D10701")}
    inc: set[int] = set()
    out = parse_response_lines(["618F1100F62D1F00001"], 3, ext_addr=True, incomplete=inc)
    assert inc == {0x618} and out[0x618].startswith(bytes.fromhex("62D1F0"))


def test_query_with_extended_address_sets_up_cea_and_flow_control():
    elm, fake, _ = make_bmw()
    assert fake.sent[-1] == "0902"  # prepare đã đọc VIN theo OBD chuẩn
    mark = len(fake.sent)
    elm.set_receive_address("618")
    assert elm.query("22D107", header="6F1", ext_addr=0x18) == {0x618: bytes.fromhex("62D107AA0100")}
    setup = fake.sent[mark:]
    for cmd in ("ATCRA618", "ATSH6F1", "ATFCSH6F1", "ATFCSD18300000", "ATFCSM1", "ATCEA18"):
        assert cmd in setup, cmd
    assert setup.index("ATFCSM1") < setup.index("ATCEA18")
    mark = len(fake.sent)
    elm.set_receive_address("618")
    elm.query("22D107", header="6F1", ext_addr=0x18)
    assert fake.sent[mark:] == ["22D107"]  # cùng ECU: không gửi lại lệnh AT nào


def test_multi_frame_falls_back_from_response_count():
    elm, fake, _ = make_bmw()
    elm.set_receive_address("618")
    with pytest.raises(IncompleteResponse):
        elm.query("22D1F0", header="6F1", ext_addr=0x18, response_count=1)
    scanner = UdsScanner(elm)
    assert scanner.read_did(0x18, 0xD1F0) == bytes(range(12))
    assert "18:D1F0" in scanner.multi_frame
    mark = len(fake.sent)
    assert scanner.read_did(0x18, 0xD1F0) == bytes(range(12))
    assert fake.sent[mark:] == ["22D1F0"]  # lần sau đọc đầy đủ ngay, không qua "count = 1"


def test_response_pending_is_reread():
    elm, _, _ = make_bmw(pending={(0x18, 0xD107)})
    assert UdsScanner(elm).read_did(0x18, 0xD107) == bytes([0xAA, 0x01, 0x00])


def test_switching_back_to_obd_turns_extended_addressing_off():
    elm, fake, _ = make_bmw()
    UdsScanner(elm).read_did(0x18, 0xD107)
    mark = len(fake.sent)
    elm.set_receive_address(None)
    resp = elm.query("010C")
    assert resp[0x7E8] == bytes.fromhex("410C1AF8")
    assert {"ATCEA", "ATFCSM0", "ATCRA"} <= set(fake.sent[mark:])
    assert fake.cea is None and fake.cra is None


def test_write_services_refused_with_extended_addressing():
    elm, fake, _ = make_bmw()
    mark = len(fake.sent)
    for req in ("2ED10701", "2F D1 07 03", "1003", "2701", "3101FF00"):
        with pytest.raises(PermissionError):
            elm.query(req, header="6F1", ext_addr=0x18)
    assert fake.sent[mark:] == []  # bị chặn trước khi gửi bất cứ thứ gì


# --------------------------------------------------------------------------- scanner


def test_prepare_reads_vin_and_find_ecus():
    elm, _, session = make_bmw()
    assert session.vin == TEST_VIN and elm.protocol_num == "6"
    found = UdsScanner(elm).find_ecus([0x10, 0x18, 0x29, 0x30, 0x40])
    assert found == {0x18: "ok", 0x29: "NRC 31", 0x30: "NRC 31"}  # 29/30 không có F186 nhưng vẫn trả lời
    session.ecus = found
    assert scan_targets(session) == [0x18, 0x29, 0x30]  # theo thứ tự ưu tiên
    assert scan_targets(session, [0x30]) == [0x30]


def test_scan_dids_keeps_positive_and_counts_nrc():
    elm, _, _ = make_bmw()
    scanner = UdsScanner(elm)
    seen: list[int] = []
    found = scanner.scan_dids(0x18, parse_ranges("D100-D10F,D1F0"), on_found=lambda d, _b: seen.append(d))
    assert set(found) == {0xD107, 0xD108, 0xD1F0} and seen == [0xD107, 0xD108, 0xD1F0]
    assert found[0xD107] == "AA0100"
    assert scanner.nrc[0x31] == 14 and scanner.stats["positive"] == 3


def test_scan_stop_keeps_partial_results():
    from obdpi.uds_scan import ScanStopped

    elm, _, _ = make_bmw()
    calls = itertools.count()
    scanner = UdsScanner(elm, should_stop=lambda: next(calls) > 9)
    found: dict[int, str] = {}
    with pytest.raises(ScanStopped):
        scanner.scan_dids(0x18, [(0xD100, 0xD1FF)], found)
    assert set(found) == {0xD107, 0xD108}


def test_parse_ranges_rejects_bad_input():
    assert parse_ranges("d000-dfff, 4000") == [(0xD000, 0xDFFF), (0x4000, 0x4000)]
    for bad in ("", "E000-D000", "1-10000", "xyz"):
        with pytest.raises(ValueError):
            parse_ranges(bad)


# --------------------------------------------------------------------------- chụp + phân tích


def take_all(scanner: UdsScanner, fake: BmwFakeElm, session: UdsSession) -> None:
    targets = session.targets()
    plan = [
        ("gear_P", {"gear": "P"}), ("gear_R", {"gear": "R"}), ("gear_N", {"gear": "N"}), ("gear_D", {"gear": "D"}),
        ("gear_N", {"gear": "N"}), ("gear_P", {"gear": "P"}), ("gear_D", {"gear": "D"}), ("gear_R", {"gear": "R"}),
        ("brake_on", {"brake": True}), ("brake_off", {"brake": False}),
        ("brake_on", {"brake": True}), ("brake_off", {"brake": False}),
        ("park_on", {"park": True}), ("park_off", {"park": False}),
        ("park_on", {"park": True}), ("park_off", {"park": False}),
        ("steer_left", {"steer": 45.0}), ("steer_center", {"steer": 0.0}), ("steer_right", {"steer": -45.0}),
        ("steer_left", {"steer": 44.0}), ("steer_center", {"steer": 0.3}), ("steer_right", {"steer": -46.0}),
    ]
    base = dict(fake.state)
    for label, change in plan:
        fake.state = {**base, **change}
        session.snapshots.append(scanner.snapshot(targets, label))
    fake.state = base


def scanned_session(**kw) -> tuple[Elm327, BmwFakeElm, UdsSession, UdsScanner]:
    elm, fake, session = make_bmw(**kw)
    scanner = UdsScanner(elm, multi_frame=session.multi_frame)
    session.ecus = scanner.find_ecus([0x18, 0x29, 0x30])
    for ecu, rng in ((0x18, "D100-D10F,D1F0"), (0x29, "D200-D20F"), (0x30, "D300-D30F")):
        scanner.scan_dids(ecu, parse_ranges(rng), session.dids.setdefault(ecu, {}))
    return elm, fake, session, scanner


def test_snapshots_and_analysis_find_each_signal():
    _, fake, session, scanner = scanned_session()
    take_all(scanner, fake, session)
    res = analyze_snapshots(session.snapshots)

    gear = res["gear"][0]
    assert (gear.key, gear.kind, gear.pos) == ("18:D107", "byte", 1)
    brake = res["brake"][0]
    assert (brake.key, brake.kind, brake.pos, brake.bit) == ("29:D200", "bit", 0, 1)
    park = res["park"][0]
    assert (park.key, park.kind, park.bit) == ("29:D201", "bit", 0)
    steer = res["steer"][0]
    assert (steer.key, steer.kind, steer.pos, steer.signed) == ("30:D300", "word", 0, True)
    for cands in res.values():  # DID bộ đếm đổi trong cùng trạng thái -> không bao giờ là ứng viên
        assert all(c.key != "18:D108" for c in cands)

    assert gear.poll_yaml() == ('{ name: gear, header: "6F1", ext_addr: "18", rx: "618", request: "22D107", '
                                'byte: 1, length: 1, map: { 1: "P", 2: "R", 3: "N", 4: "D" } }')
    assert brake.poll_yaml().endswith("byte: 0, length: 1, bit: 1 }")
    assert park.poll_yaml().endswith('map: { 0: "true", 1: "false" } }')  # bit đảo: 0 = đang kéo phanh tay
    assert "signed: true, scale: 1.0" in steer.poll_yaml()  # dương = trái (hợp đồng v1)
    report = render_report(session, res)
    assert "[gear -> gear]" in report and 'ext_addr: "18"' in report


def test_suggested_yaml_drives_the_real_transport():
    """Dòng YAML gợi ý dán vào config phải chạy được ngay qua ElmTransport (cùng xe giả, xen kẽ PID OBD)."""
    _, fake, session, scanner = scanned_session()
    take_all(scanner, fake, session)
    res = analyze_snapshots(session.snapshots)
    lines = [res[d][0].poll_yaml() for d in ("gear", "brake", "park", "steer")]
    polls = [PollRequestConfig(**yaml.safe_load(line)) for line in lines]
    assert polls[0].ext_addr == "18" and polls[0].map == {1: "P", 2: "R", 3: "N", 4: "D"}

    ecus, _ = bmw_car()
    car = BmwFakeElm(ecus, {"gear": "N", "brake": True, "park": True, "steer": 12.5})
    cfg = ElmConfig(mode="poll", link=LinkConfig(type="tcp"), read_vehicle_info=False,
                    poll=[PollRequestConfig(pid="0C"), *polls])
    t = ElmTransport(cfg, link_factory=lambda _c: car)
    events: list = []
    t.start(events.append)
    time.sleep(0.6)
    t.stop()
    updates = {e.name: e.value for e in events if isinstance(e, SignalUpdate)}
    assert updates["gear"] == "N"
    assert updates["brake_on"] is True
    assert updates["parking_brake"] == "true"  # map -> chuỗi; contract.coerce đổi thành bool
    assert updates["steer_deg"] == pytest.approx(125.0)  # raw 125 * scale 1.0: hệ số thật phải đo trên xe
    assert updates["rpm"] == 1726.0  # PID OBD vẫn chạy xen kẽ (CEA đã tắt, CRA đã bỏ)


def test_analysis_needs_two_states_and_ignores_bad_labels():
    snaps = [Snapshot("brake_on", 0, {"29:D200": "42"}), Snapshot("nhan-la", 0, {"29:D200": "40"})]
    assert analyze_snapshots(snaps) == {}
    snaps.append(Snapshot("brake_off", 0, {"29:D200": None}))  # đọc lỗi -> bỏ DID đó
    assert analyze_snapshots(snaps) == {"brake": []}


def test_session_roundtrip(tmp_path):
    _, fake, session, scanner = scanned_session()
    session.snapshots.append(scanner.snapshot(session.targets(), "gear_P"))
    path = tmp_path / "uds_x.json"
    session.save(path)
    loaded = UdsSession.load(path)
    assert loaded.to_dict() == session.to_dict()
    assert loaded.dids[0x18][0xD107] == "AA0100" and "18:D1F0" in loaded.multi_frame
    with pytest.raises(ValueError, match="format"):
        UdsSession.from_dict({"format": "khac"})


def test_scan_saved_as_vehicle_profile(tmp_path, root):
    """Kết quả dò -> hồ sơ xe: ghép được lên hồ sơ adapter thật, tự nhận đúng chiếc xe đã dò theo VIN."""
    from obdpi.cli import main
    from obdpi.vehicles import VehicleLibrary

    _, fake, session, scanner = scanned_session()
    take_all(scanner, fake, session)
    path = tmp_path / "uds_x.json"
    session.save(path)
    vdir = tmp_path / "veh"
    main(["udsscan", "--analyze", str(path), "--save-vehicle", "Xe dò thử", "--vehicles-dir", str(vdir)])
    out = vdir / "xe_do_thu.yaml"
    cfg = load_config(root / "config" / "vgate_icar_pro_2s.yaml", out)
    names = [p.name or p.pid for p in cfg.transport.elm.poll]
    assert {"gear", "brake_on", "parking_brake", "steer_deg", "0C", "0D"} <= set(names)
    assert cfg.transport.elm.protocol == "6" and cfg.vehicle.name == "Xe dò thử"
    assert cfg.vehicle.vin_pattern == "^" + TEST_VIN[:8]
    assert VehicleLibrary(vdir).match(TEST_VIN).id == "xe_do_thu"
    main(["udsscan", "--analyze", str(path), "--save-vehicle", "Xe dò thử", "--vehicles-dir", str(vdir)])
    assert (vdir / "xe_do_thu_2.yaml").is_file()  # không ghi đè hồ sơ đã có


EU_VIN = "WBA8E11050K123456"  # BMW sản xuất ở châu Âu ("0" ở ký tự 10: VIN không ghi năm)


def bmw_with_vin(vin: str, ecus: dict | None = None) -> tuple[BmwFakeElm, Elm327]:
    car = BmwFakeElm(ecus or bmw_car()[0], {"gear": "N", "brake": True, "park": True, "steer": 0.0},
                     responses={"0902": _vin_frames(vin.encode())})
    car.open()
    elm = Elm327(car)
    elm.initialize(protocol="6")
    elm.ensure_protocol()
    return car, elm


def test_bmw_profile_found_by_vin_and_fingerprint(tmp_path, root):
    """BMW: hồ sơ dò ra có vin_pattern + vân tay (câu hỏi 6F1 + địa chỉ ECU). Đúng xe -> thắng hồ sơ BMW chung.
    Cùng mã VIN mà ECU trả "không có" -> bị loại. Chưa có VIN -> không gửi câu 6F1 nào (không phải ECU chuẩn)."""
    from obdpi.uds_scan import render_vehicle_profile
    from obdpi.vehicles import VehicleLibrary, match_score, probes_to_send, run_probes

    _, fake, session, scanner = scanned_session(responses={"0902": _vin_frames(EU_VIN.encode())})
    assert session.vin == EU_VIN
    take_all(scanner, fake, session)
    vdir = tmp_path / "veh"
    vdir.mkdir()
    (vdir / "bmw_fg.yaml").write_text((root / "vehicles" / "bmw_fg.yaml").read_text(encoding="utf-8"), encoding="utf-8")
    profile = render_vehicle_profile(session, analyze_snapshots(session.snapshots), "X3 của tôi")
    (vdir / "x3_cua_toi.yaml").write_text(profile, encoding="utf-8")
    lib = VehicleLibrary(vdir)
    x3, generic = lib.get("x3_cua_toi").vehicle, lib.get("bmw_fg").vehicle
    assert x3.vin_pattern == "^WBA8E110"
    fp = [(p.header, p.ext_addr, p.rx, p.request, p.length) for p in x3.fingerprint]
    assert fp == [("6F1", "18", "618", "22D107", 3), ("6F1", "29", "629", "22D200", 2),
                  ("6F1", "29", "629", "22D201", 1), ("6F1", "30", "630", "22D300", 3)]  # số, phanh, phanh tay, lái

    car, elm = bmw_with_vin(EU_VIN)
    sent = probes_to_send(lib.fingerprinted(), EU_VIN)
    assert {p.header for p in sent} == {"6F1"}  # VIN khớp -> được hỏi kiểu riêng của BMW
    probes = run_probes(elm, sent)
    assert lib.match(EU_VIN, probes).id == "x3_cua_toi"
    assert match_score(x3, EU_VIN, probes) == 7 and match_score(generic, EU_VIN, probes) == 2  # 4+3 vs WMI
    assert car.cea is None and {r[:2] for (_h, _c, r) in car.requests} <= {"01", "09", "22"}

    # cùng 8 ký tự đầu VIN nhưng hộp số không có DID D107 (phần mềm khác) -> vân tay sai -> về hồ sơ BMW chung
    other = "WBA8E11050K999999"
    ecus = bmw_car()[0]
    del ecus[0x18][0xD107]
    _, elm2 = bmw_with_vin(other, ecus)
    assert lib.match(other, run_probes(elm2, probes_to_send(lib.fingerprinted(), other))).id == "bmw_fg"
    # BMW dòng khác: không khớp vin_pattern -> không hỏi vân tay X3
    assert probes_to_send(lib.fingerprinted(), "WBA5R11050K777777") == []
    assert lib.match("WBA5R11050K777777", {}).id == "bmw_fg"
    # không đọc được VIN: câu 6F1 không bao giờ gửi tới xe chưa biết -> không đủ bằng chứng
    assert probes_to_send(lib.fingerprinted(), None) == []
    assert lib.match(None, {}) is None


def test_cli_analyze_writes_report(tmp_path):
    from obdpi.cli import main

    _, fake, session, scanner = scanned_session()
    take_all(scanner, fake, session)
    path = tmp_path / "uds_x.json"
    session.save(path)
    main(["udsscan", "--analyze", str(path)])
    report = (tmp_path / "uds_x_report.txt").read_text(encoding="utf-8")
    assert 'request: "22D107"' in report


# --------------------------------------------------------------------------- config


def test_config_ext_addr_validation(tmp_path):
    def load(line: str):
        p = tmp_path / "c.yaml"
        p.write_text(f"transport:\n  elm:\n    poll:\n      - {line}\n", encoding="utf-8")
        return load_config(p)

    cfg = load('{ name: gear, header: "6F1", ext_addr: "18", rx: "618", request: "22D107", map: { 1: "P" } }')
    assert cfg.transport.elm.poll[0].ext_addr == "18"
    with pytest.raises(ConfigError, match="ext_addr"):
        load('{ name: gear, header: "6F1", ext_addr: "18", request: "22D107" }')  # thiếu rx
    with pytest.raises(ConfigError, match="ext_addr"):
        load('{ pid: "0C", ext_addr: "18" }')
    with pytest.raises(ConfigError, match="ext_addr"):
        load('{ name: gear, header: "6F1", ext_addr: "1G", rx: "618", request: "22D107" }')


def test_negative_response_still_raised_for_scanner_users():
    elm, _, _ = make_bmw()
    with pytest.raises(NegativeResponse) as ei:
        UdsScanner(elm).read_did(0x29, 0xF186)
    assert ei.value.nrc == 0x31
