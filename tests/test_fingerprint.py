"""Tự nhận xe = VIN + vân tay (vehicle.fingerprint): luật chấm điểm, câu hỏi nào được gửi, hỏi xe giả, hồ sơ từ phiên dò.

Bản Kotlin: android/core/src/test/.../FingerprintTest.kt (cùng các ca)."""

import pytest
from fake_elm import TEST_VIN, ToyotaFakeElm, _vin_frames

from obdpi.config import ConfigError, FingerprintProbeConfig as P, VehicleConfig, validate_vehicle
from obdpi.elm.protocol import Elm327
from obdpi.obd.vin import decode_vin
from obdpi.uds_scan import BMW, TOYOTA, scheme_for_vin
from obdpi.vehicles import (
    NEGATIVE,
    VehicleLibrary,
    fingerprint_verdict,
    identify,
    is_standard_probe,
    match_score,
    probe_key,
    probes_to_send,
    run_probes,
)

TOYOTA_VIN = "RL4B29F30K5012345"  # RL4 = Toyota Motor Vietnam, ký tự 10 'K' = 2019
BMW_VIN = "WBAWY310500C12345"

GEAR = P(header="7E1", request="2181", length=3)
BODY = P(header="750", ext_addr="40", ext_rx="40", rx="758", request="21A7", length=8)
BMW_EGS = P(header="6F1", ext_addr="18", rx="618", request="22D107", length=3)


def vios(**kw) -> VehicleConfig:
    return VehicleConfig(name="Vios", fingerprint=[GEAR, BODY], **kw)


def ok(*probes: P, length: int | None = None) -> dict[str, str]:
    return {probe_key(p): "00" * (length or p.length or 1) for p in probes}


# --------------------------------------------------------------------------- hãng theo VIN


def test_wmi_table_and_scheme_for_vin():
    assert decode_vin(TOYOTA_VIN)["make"] == "Toyota (Việt Nam)"
    assert decode_vin(BMW_VIN)["make"].startswith("BMW")
    assert decode_vin(TEST_VIN)["make"] == "Kia Motors Korea"  # bảng Kia gốc giữ nguyên
    assert scheme_for_vin(TOYOTA_VIN) is TOYOTA
    assert scheme_for_vin("JTHBK1GG0D2012345") is TOYOTA  # Lexus
    assert scheme_for_vin(BMW_VIN) is BMW and scheme_for_vin("WMWXR310X0TL12345") is BMW  # MINI
    assert scheme_for_vin(TEST_VIN) is None  # Kia: chưa có cách dò -> chọn tay
    assert scheme_for_vin(None) is None and scheme_for_vin("RL4") is None


# --------------------------------------------------------------------------- cấu hình


def test_fingerprint_config_validated():
    validate_vehicle(vios())
    bad = [
        P(header="7E1", request="2E0101"),  # ghi -> từ chối
        P(header="7E1", request="1101"),  # reset ECU -> từ chối
        P(header="7E1", request="218"),  # hex lẻ
        P(header="750", ext_addr="40", request="21A7"),  # có ext_addr mà thiếu rx
        P(header="7E1", ext_rx="40", request="2181"),  # ext_rx không có ext_addr
        P(header="18DA10F1", request="22F186"),  # 29-bit thiếu rx
        P(header="7E1", request="2181", length=-1),
    ]
    for p in bad:
        with pytest.raises(ConfigError, match="fingerprint"):
            validate_vehicle(VehicleConfig(name="x", fingerprint=[p]))
    with pytest.raises(ConfigError, match="tối đa 8"):
        validate_vehicle(VehicleConfig(name="x", fingerprint=[GEAR] * 9))


# --------------------------------------------------------------------------- câu hỏi nào được gửi


def test_only_standard_probes_go_to_an_unknown_car():
    assert is_standard_probe(GEAR) and is_standard_probe(P(header="7E0", request="2101"))
    assert not is_standard_probe(BODY) and not is_standard_probe(BMW_EGS)
    assert not is_standard_probe(P(header="7B0", request="2103"))  # ABS Toyota: không phải ID chuẩn ISO 15765-4
    assert not is_standard_probe(P(header="7DF", request="0100"))  # broadcast
    no_rules, bmw = vios(), VehicleConfig(name="BMW", wmi=["WBA"], fingerprint=[BMW_EGS])
    toyota_vn = vios(wmi=["RL4"], years=[2014, 2023])
    # không có VIN: chỉ ECU chuẩn, không bao giờ 6F1 / 750
    assert probes_to_send([no_rules, bmw, toyota_vn], None) == [GEAR]
    # VIN Toyota: hồ sơ khớp VIN được hỏi cả thân xe 750; hồ sơ BMW không hỏi gì
    assert probes_to_send([bmw, toyota_vn], TOYOTA_VIN) == [GEAR, BODY]
    # VIN BMW: chỉ hồ sơ BMW; hồ sơ không có luật VIN vẫn chỉ được ECU chuẩn
    assert probes_to_send([no_rules, bmw, toyota_vn], BMW_VIN) == [GEAR, BMW_EGS]
    # ngoài khoảng năm -> VIN nói không phải xe này -> không hỏi
    assert probes_to_send([vios(wmi=["RL4"], years=[2020, 2023])], TOYOTA_VIN) == []
    # nhiều hồ sơ cùng câu hỏi -> gửi một lần; tối đa 32 câu
    assert probes_to_send([no_rules, no_rules], None) == [GEAR]
    many = [VehicleConfig(name=f"x{i}", fingerprint=[P(header="7E0", request=f"21{i:02X}")]) for i in range(40)]
    assert len(probes_to_send(many, None)) == 32


# --------------------------------------------------------------------------- chấm điểm


def test_match_score_with_fingerprint():
    v = vios()
    assert match_score(v, None) == 0 and match_score(v, None, {}) == 0  # chưa hỏi / không ai trả lời
    assert match_score(v, None, ok(GEAR)) == 3  # không VIN: ECU chuẩn đúng là đủ
    assert match_score(v, TOYOTA_VIN, ok(GEAR, BODY)) == 3
    assert match_score(v, None, {probe_key(GEAR): NEGATIVE}) == 0  # ECU trả lời "không có" -> không phải xe này
    assert match_score(v, None, ok(GEAR, length=5)) == 0  # sai độ dài phản hồi -> đời / dòng xe khác
    # có luật VIN: VIN khớp + vân tay đúng = 2 + 3 (+1 năm); VIN khác -> 0 dù vân tay đúng (VIN mạnh hơn)
    t = vios(wmi=["RL4"], years=[2014, 2023])
    assert match_score(t, TOYOTA_VIN, ok(GEAR, BODY)) == 6
    assert match_score(t, TOYOTA_VIN, ok(GEAR)) == 3  # thân xe chưa trả lời -> chưa kết luận, chỉ còn VIN
    assert match_score(t, TOYOTA_VIN, {**ok(GEAR), probe_key(BODY): NEGATIVE}) == 0  # vân tay sai thắng VIN
    assert match_score(t, BMW_VIN, ok(GEAR, BODY)) == 0
    assert match_score(t, None, ok(GEAR)) == 3  # không đọc được VIN: dựa vào câu hỏi ECU chuẩn
    assert fingerprint_verdict(VehicleConfig(name="x"), None, ok(GEAR)) is None
    # hồ sơ không có vân tay: y như trước
    assert match_score(VehicleConfig(name="a", wmi=["RL4"]), TOYOTA_VIN, ok(GEAR)) == 2


def test_library_prefers_profile_whose_fingerprint_answers(tmp_path):
    d = tmp_path / "vehicles"
    d.mkdir()
    (d / "a_toyota_hang.yaml").write_text('vehicle: { name: "Toyota (cả hãng)", wmi: ["RL4"] }\n', encoding="utf-8")
    (d / "b_vios.yaml").write_text(
        'vehicle:\n  name: "Vios của tôi"\n  fingerprint:\n    - { header: "7E1", request: "2181", length: 3 }\n',
        encoding="utf-8",
    )
    lib = VehicleLibrary(d)
    assert [v.name for v in lib.fingerprinted()] == ["Vios của tôi"]
    assert lib.match(TOYOTA_VIN).id == "a_toyota_hang"  # chưa hỏi vân tay: chỉ VIN
    assert lib.match(TOYOTA_VIN, ok(GEAR)).id == "b_vios"  # vân tay đúng (3) thắng WMI (2)
    assert lib.match(None, ok(GEAR)).id == "b_vios"  # không đọc được VIN
    assert lib.match(None, {probe_key(GEAR): NEGATIVE}) is None
    assert "vân tay 1 câu hỏi" in lib.get("b_vios").describe()


# --------------------------------------------------------------------------- hỏi xe giả


def vios_car(vin: str | None = TOYOTA_VIN) -> ToyotaFakeElm:
    responses = {"0902": _vin_frames(vin.encode())} if vin else {"0902": ["NO DATA"]}
    return ToyotaFakeElm(
        std={"7E1": {"2181": lambda s: bytes([0x03, 0x20, 0x00]), "2101": b"\x00"}},
        body={0x40: {"21A7": lambda s: bytes(8)}},
        responses=responses,
    )


def test_run_probes_against_the_car():
    fake = vios_car()
    fake.open()
    elm = Elm327(fake)
    elm.initialize(protocol="6")
    elm.ensure_protocol()
    wrong_len = P(header="7E1", request="2101", length=4)  # trả 1 byte
    unsupported = P(header="7E1", request="21FF")  # NRC 31
    absent = P(header="7E3", request="2101")  # không có ECU 7E3 -> không kết luận
    res = run_probes(elm, [GEAR, BODY, wrong_len, unsupported, absent])
    assert res[probe_key(GEAR)] == "032000" and res[probe_key(BODY)] == "00" * 8
    assert res[probe_key(unsupported)] == NEGATIVE and probe_key(absent) not in res
    assert match_score(vios(), TOYOTA_VIN, res) == 3
    assert match_score(VehicleConfig(name="x", fingerprint=[GEAR, wrong_len]), None, res) == 0
    # sau khi hỏi: ELM về OBD chuẩn (CEA tắt, bỏ bộ lọc) -> PID vẫn đọc được
    assert fake.cea is None and elm.query("010C")
    assert {r[:2] for (_h, _c, r) in fake.requests} <= {"01", "09", "21", "22"}


@pytest.mark.parametrize("vin", [TOYOTA_VIN, None])
def test_identify_reads_vin_and_fingerprint(monkeypatch, tmp_path, root, vin):
    """`run --vehicle auto` (Python): đọc VIN + vân tay rồi chọn hồ sơ — kể cả khi xe không trả lời VIN."""
    import obdpi.elm.link as link_mod
    from obdpi.config import load_config

    car = vios_car(vin)
    monkeypatch.setattr(link_mod, "make_link", lambda _cfg: car)
    d = tmp_path / "vehicles"
    d.mkdir()
    (d / "vios_cua_toi.yaml").write_text(
        'vehicle:\n  name: "Vios của tôi"\n  vin_pattern: "^RL4B29F3"\n  fingerprint:\n'
        '    - { header: "7E1", rx: "7E9", request: "2181", length: 3 }\n'
        '    - { header: "750", ext_addr: "40", ext_rx: "40", rx: "758", request: "21A7", length: 8 }\n',
        encoding="utf-8",
    )
    lib = VehicleLibrary(d)
    got_vin, probes = identify(load_config(root / "config" / "vgate_icar_pro_2s.yaml"), lib)
    assert got_vin == vin
    assert lib.match(got_vin, probes).id == "vios_cua_toi"
    sent_body = any(h == "750" for (h, _c, _r) in car.requests)
    assert sent_body == (vin is not None)  # không VIN: KHÔNG hỏi gateway thân xe 750
