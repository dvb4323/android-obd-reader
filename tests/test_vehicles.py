"""Hồ sơ xe (vehicles/*.yaml): ghép lên hồ sơ adapter, giới hạn phạm vi an toàn, tự nhận theo VIN, tạo từ dò DID."""

from pathlib import Path

import pytest

from obdpi.app import App, profile_info
from obdpi.config import ConfigError, load_config
from obdpi.vehicles import VehicleLibrary, match_score, read_profile, slugify, unique_path

BASE = "config/vgate_icar_pro_2s.yaml"


def write(d: Path, name: str, text: str) -> Path:
    d.mkdir(parents=True, exist_ok=True)
    p = d / name
    p.write_text(text, encoding="utf-8")
    return p


def test_shipped_vehicles_load_on_every_elm_profile(root):
    lib = VehicleLibrary(root / "vehicles")
    profiles = lib.profiles()
    assert profiles and all(p.vehicle is not None for p in profiles), [p.error for p in profiles]
    for base in ("vgate_icar_pro_2s.yaml", "re_capture.yaml"):
        assert all(err is None for err in lib.check(root / "config" / base).values())


def test_overlay_replaces_vehicle_parts_and_keeps_adapter_parts(root):
    cfg = load_config(root / BASE, root / "vehicles" / "bmw_fg.yaml")
    base = load_config(root / BASE)
    assert cfg.vehicle_id == "bmw_fg" and cfg.vehicle.make == "BMW"
    assert cfg.transport.elm.protocol == "6" and cfg.transport.elm.mode == "poll"
    assert [p.pid for p in cfg.transport.elm.poll][:2] == ["0C", "0D"]
    # phần của adapter giữ nguyên: Bluetooth, WebSocket, interlock, log
    assert cfg.transport.elm.link == base.transport.elm.link
    assert cfg.interlock == base.interlock and cfg.publisher == base.publisher and cfg.logging == base.logging
    assert cfg.transport.elm.read_vehicle_info is True  # mặc định của adapter vẫn còn (ghép, không thay cả khối)
    assert load_config(root / BASE).vehicle_id == ""


def test_vehicle_cannot_touch_safety_or_adapter(tmp_path, root):
    for body, msg in (
        ("interlock:\n  allowed_gears: [N, D]\n", "không được có \\['interlock'\\]"),
        ("state:\n  stale_s: 60\n", "không được có \\['state'\\]"),
        ("publisher:\n  port: 1\n", "không được có"),
        ("transport:\n  elm:\n    link: { type: tcp }\n", "link thuộc về adapter"),
        ("transport:\n  type: simulator\n", "chỉ được có 'elm'"),
    ):
        p = write(tmp_path, "x.yaml", "vehicle: { name: X }\n" + body)
        with pytest.raises(ConfigError, match=msg):
            load_config(root / BASE, p)
    with pytest.raises(ConfigError, match="vehicle.name"):
        load_config(root / BASE, write(tmp_path, "y.yaml", "transport:\n  elm: { protocol: '6' }\n"))
    with pytest.raises(ConfigError, match="key không hợp lệ"):  # key lạ trong phần được phép vẫn bị bắt
        load_config(root / BASE, write(tmp_path, "z.yaml", "vehicle: { name: X }\ntransport:\n  elm: { protcol: '6' }\n"))
    with pytest.raises(ConfigError, match="xe giả lập"):
        load_config(root / "config/mock.yaml", root / "vehicles" / "bmw_fg.yaml")


def test_decoder_is_replaced_whole_and_dbc_resolves_from_vehicle_dir(tmp_path, root):
    vdir = tmp_path / "vehicles"
    write(tmp_path / "dbc", "car.dbc", (root / "dbc" / "sim_vehicle.dbc").read_text(encoding="utf-8"))
    p = write(vdir, "car.yaml", (
        "vehicle: { name: Car }\n"
        "decoder:\n  dbc: ../dbc/car.dbc\n  signals:\n    gear: { message: TRANSMISSION, signal: GEAR_LEVER }\n"))
    cfg = load_config(root / "config" / "re_capture.yaml", p)
    assert cfg.resolve_path(cfg.decoder.dbc) == (tmp_path / "dbc" / "car.dbc").resolve()
    assert list(cfg.decoder.signals) == ["gear"]
    App(cfg)  # decoder đọc được DBC theo đường dẫn tương đối của file xe


def test_vehicle_rules_validated(tmp_path, root):
    for body, msg in (("wmi: [WBAX]", "wmi"), ("wmi: [WIO]", "wmi"), ("years: [2020, 2010]", "years"),
                      ("vin_pattern: '^WB[A'", "vin_pattern")):
        with pytest.raises(ConfigError, match=msg):
            load_config(root / BASE, write(tmp_path, "v.yaml", f"vehicle: {{ name: X, {body} }}\n"))


VIN_X3 = "WBAWY3105L0123456"  # WBA..., ký tự 10 "L" = năm model 2020


def test_match_score_rules():
    from obdpi.config import VehicleConfig

    assert match_score(VehicleConfig(name="a", wmi=["WBA"]), VIN_X3) == 2
    assert match_score(VehicleConfig(name="a", wmi=["WBA"], years=[2018, 2025]), VIN_X3) == 3
    assert match_score(VehicleConfig(name="a", wmi=["WBA"], years=[2008, 2015]), VIN_X3) == 0
    assert match_score(VehicleConfig(name="a", vin_pattern="^WBAWY31"), VIN_X3) == 4
    # có vin_pattern thì không rơi về wmi: hồ sơ dò riêng một chiếc không nhận nhầm BMW khác
    assert match_score(VehicleConfig(name="a", wmi=["WBA"], vin_pattern="^WBAXX"), VIN_X3) == 0
    assert match_score(VehicleConfig(name="a"), VIN_X3) == 0  # không có luật -> chỉ chọn tay
    assert match_score(VehicleConfig(name="a", years=[2014, 2023]), VIN_X3) == 0  # chỉ có years cũng vậy
    assert match_score(VehicleConfig(name="a", wmi=["WBA"]), None) == 0
    assert match_score(VehicleConfig(name="a", wmi=["WBA"]), "WBA123") == 0


EU_VIN = "WBA8E11050K123456"  # BMW sản xuất ở châu Âu: "0" ở ký tự 10 = VIN không ghi năm model


def test_bmw_profile_covers_bmw_wmis_and_vins_without_year(root):
    """bmw_fg nhận mọi WMI xe con BMW của data/wmi.json (Đức, Thái Lan, Malaysia, Mexico...). VIN châu Âu không ghi
    năm thì `years` không kiểm được: không cộng điểm, KHÔNG loại (trước đây BMW nhập từ Đức rơi về OBD chung)."""
    import json

    wmi = json.loads((root / "src/obdpi/data/wmi.json").read_text(encoding="utf-8"))
    lib = VehicleLibrary(root / "vehicles")
    v = lib.get("bmw_fg").vehicle
    assert sorted(v.wmi) == sorted(k for k, make in wmi.items() if make.startswith("BMW"))
    for vin in (EU_VIN, "MMF8E11050K123456", "PM18E11050K123456", "3MW5R1C05L8B12345"):  # Đức, Thái, Malaysia, Mexico
        assert lib.match(vin).id == "bmw_fg", vin
    assert match_score(v, EU_VIN) == 2  # không ghi năm: không +1, không loại
    assert match_score(v, VIN_X3) == 3  # "L" = 2020, trong khoảng
    assert match_score(v, "WBAWY31051L123456") == 0  # "1" = 2001, ngoài khoảng 2008–2035


def test_library_match_prefers_specific_profile(tmp_path, root):
    vdir = tmp_path / "vehicles"
    write(vdir, "bmw_fg.yaml", (root / "vehicles" / "bmw_fg.yaml").read_text(encoding="utf-8"))
    lib = VehicleLibrary(vdir)
    assert lib.match(VIN_X3).id == "bmw_fg"
    assert lib.match("KNADE1234P1234567") is None
    write(vdir, "x3_cua_toi.yaml", "vehicle: { name: X3 của tôi, vin_pattern: '^WBAWY310' }\n")
    write(vdir, "hong.yaml", "vehicle: [1, 2]\n")  # file lỗi: liệt kê được, không bao giờ được chọn
    assert lib.match(VIN_X3).id == "x3_cua_toi"
    assert lib.match("WBA5R1105M0999999").id == "bmw_fg"  # BMW khác vẫn về hồ sơ chung
    bad = lib.get("hong")
    assert bad is not None and bad.vehicle is None and "vehicle.name" in bad.error
    assert lib.resolve("generic") is None and lib.resolve(None) is None
    assert lib.resolve("x3_cua_toi") == vdir / "x3_cua_toi.yaml"
    with pytest.raises(ConfigError, match="Không có hồ sơ xe 'khong_co'"):
        lib.resolve("khong_co")


def test_profile_info_and_state_exposes_profile(root):
    cfg = load_config(root / BASE, root / "vehicles" / "bmw_fg.yaml")
    assert profile_info(cfg) == {"id": "bmw_fg", "name": "BMW (D-CAN, đời ~2008+)"}
    assert profile_info(load_config(root / BASE))["id"] == "generic"
    app = App(load_config(root / "config" / "mock.yaml"))
    assert app.state.vehicle_info["profile"]["id"] == "simulator"
    assert app.status()["vehicle_profile"]["id"] == "simulator"


def test_slug_and_unique_path(tmp_path):
    assert slugify("BMW X3 của tôi (Đỏ)") == "bmw_x3_cua_toi_do"
    assert slugify("***") == "xe"
    assert unique_path(tmp_path, "a").name == "a.yaml"
    (tmp_path / "a.yaml").write_text("x", encoding="utf-8")
    assert unique_path(tmp_path, "a").name == "a_2.yaml"


def test_cli_vehicles_lists_and_matches(capsys, root):
    from obdpi.cli import main

    main(["vehicles", "--vin", VIN_X3, "--check"])
    out = capsys.readouterr().out
    assert "bmw_fg" in out and "=> chọn: bmw_fg" in out and "tất cả hợp lệ" in out


# Toyota Vios: frame mẫu dựng theo bản đồ trong dbc/toyota_vios.dbc (cùng vector với VehicleTest.kt).
VIOS_FRAMES = [
    (0x3BC, "0020000000000000", {"gear": "P"}),
    (0x3BC, "0010000000000000", {"gear": "R"}),
    (0x3BC, "0008000000000000", {"gear": "N"}),
    (0x3BC, "0000000000000000", {"gear": "D"}),
    (0x3BC, "0002000000000000", {"gear": "UNKNOWN"}),  # mã lạ -> UNKNOWN -> interlock chặn
    (0x620, "0000000000200050", {"door_open": True, "seatbelt_on": False, "parking_brake": True}),
    (0x620, "0000000000000000", {"door_open": False, "seatbelt_on": True, "parking_brake": False}),
    (0x025, "001E000000000000", {"steer_deg": 45.0}),  # dương = trái
    (0x025, "0FE2000000000000", {"steer_deg": -45.0}),
    (0x224, "2000000000000000", {"brake_on": True}),
    (0x224, "0000000000000000", {"brake_on": False}),
    (0x2C1, "000000000000C800", {"accel_pct": 100.0}),
    (0x614, "0000001000000000", {"turn_signal": "LEFT"}),
    (0x614, "0000002000000000", {"turn_signal": "RIGHT"}),
    (0x614, "0000003000000000", {"turn_signal": "OFF"}),
    (0x0B4, "0000000000 0BB800".replace(" ", ""), {"speed_can_kph": 30.0}),
    (0x1C4, "0400000000000000", {"rpm_can": 800.0}),
]


def test_toyota_vios_profile_decodes_reference_frames(root):
    from obdpi.decoder import CanDecoder
    from obdpi.models import CanFrame

    cfg = load_config(root / BASE, root / "vehicles" / "toyota_vios.yaml")
    assert cfg.transport.elm.mode == "hybrid" and cfg.interlock == load_config(root / BASE).interlock
    dec = CanDecoder(cfg.resolve_path(cfg.decoder.dbc), cfg.decoder.signals)
    assert dec.wanted_ids == [0x025, 0x0B4, 0x1C4, 0x224, 0x2C1, 0x3BC, 0x614, 0x620]
    for arb, hexs, want in VIOS_FRAMES:
        got = {u.name: u.value for u in dec.decode(CanFrame(1.0, arb, bytes.fromhex(hexs)))}
        assert {k: got.get(k) for k in want} == want, (hex(arb), hexs, got)
    assert {p.pid: p.signal for p in cfg.transport.elm.poll}["5A"] == "accel_pid_pct"  # không đè accel_pct từ CAN
    assert read_profile(root / "vehicles" / "toyota_vios.yaml").describe().endswith("[chỉ chọn tay]")  # chưa có vin_pattern
