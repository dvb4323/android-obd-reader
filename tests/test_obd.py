import pytest

from obdpi.models import CanFrame
from obdpi.obd.dtc import DtcDatabase, decode_dtc_pair, decode_dtcs
from obdpi.obd.pids import decode_pid_response, decode_supported_pids, rescale
from obdpi.obd.vin import decode_vin, extract_vin, resolve_model_year


def test_pid_formulas_match_obd_java_api():
    assert decode_pid_response(0x0C, bytes([0x41, 0x0C, 0x1A, 0xF8])) == 1726.0  # RPMCommand
    assert decode_pid_response(0x0D, bytes([0x41, 0x0D, 0x3C])) == 60.0  # SpeedCommand
    assert decode_pid_response(0x05, bytes([0x41, 0x05, 0x82])) == 90  # EngineCoolantTemperatureCommand
    assert decode_pid_response(0x0F, bytes([0x41, 0x0F, 0x46])) == 30  # AirIntakeTemperatureCommand
    assert decode_pid_response(0x11, bytes([0x41, 0x11, 0xFF])) == 100.0  # ThrottlePositionCommand
    assert decode_pid_response(0x42, bytes([0x41, 0x42, 0x30, 0x70])) == 12.4  # ModuleVoltageCommand
    assert decode_pid_response(0x5A, bytes([0x41, 0x5A, 0x40])) == 25.1


def test_pid_mismatch_raises():
    with pytest.raises(ValueError):
        decode_pid_response(0x0C, bytes([0x41, 0x0D, 0x00]))
    with pytest.raises(ValueError):
        decode_pid_response(0x0C, bytes([0x41, 0x0C, 0x1A]))


def test_supported_bitmap():
    pids = decode_supported_pids(0x00, bytes([0x41, 0x00, 0xBE, 0x3E, 0xB8, 0x11]))
    assert {0x01, 0x03, 0x04, 0x05, 0x06, 0x07, 0x0C, 0x0D, 0x20} <= pids
    assert 0x02 not in pids


def test_rescale_pedal_d():
    assert rescale(15.0, [15.0, 80.0]) == 0.0
    assert rescale(80.0, [15.0, 80.0]) == 100.0
    assert rescale(47.5, [15.0, 80.0]) == 50.0
    assert rescale(5.0, [15.0, 80.0]) == 0.0
    assert rescale(42.0, None) == 42.0


def test_dtc_decode():
    assert decode_dtc_pair(0x01, 0x33) == "P0133"
    assert decode_dtc_pair(0x43, 0x00) == "C0300"
    assert decode_dtc_pair(0xC1, 0x00) == "U0100"
    assert decode_dtcs(bytes([0x43, 0x02, 0x01, 0x33, 0x01, 0x00])) == ["P0133", "P0100"]
    assert decode_dtcs(bytes([0x43, 0x00])) == []
    assert decode_dtcs(bytes([0x43, 0x01, 0x33, 0x00, 0x00, 0x00, 0x00]), can=False) == ["P0133"]


def test_dtc_database_from_android_asset():
    db = DtcDatabase()
    assert len(db) == 47
    assert db.describe("P0100").severity == "MEDIUM"
    unknown = db.describe("P9999")
    assert unknown.title == "Unknown code" and unknown.severity == "UNKNOWN"


def test_vin():
    payload = bytes([0x49, 0x02, 0x01]) + b"KNADE1234P1234567"
    assert extract_vin(payload) == "KNADE1234P1234567"
    assert resolve_model_year("KNADE1234P1234567", current_year=2026) == 2023
    assert resolve_model_year("KNADE1234T1234567", current_year=2026) == 2026
    d = decode_vin("KNADE1234P1234567")
    assert d["make"] == "Kia Motors Korea" and d["model_year"] == 2023 and d["serial"] == "234567"


def test_candump_roundtrip():
    f = CanFrame(1732260000.123456, 0x0C0, bytes.fromhex("7CFC0A0000000003"))
    line = f.to_candump()
    assert line == "(1732260000.123456) can0 0C0#7CFC0A0000000003"
    assert CanFrame.from_candump(line) == f
    ext = CanFrame(1.0, 0x18DAF110, b"\x01", extended=True)
    assert CanFrame.from_candump(ext.to_candump()) == ext
    assert CanFrame.from_candump("garbage") is None
    assert CanFrame.from_candump("(1.0) can0 123##0112233") is None
