"""Hồi quy cho các lỗi tìm được khi code review (2026-11-26). Mỗi test ứng với 1 finding."""

from __future__ import annotations

import asyncio
import importlib.util
import math
import subprocess
import sys
import time
from pathlib import Path

import pytest
from fake_elm import FakeElm

from obdpi.app import App, Pipeline
from obdpi.config import ConfigError, ElmConfig, LinkConfig, PollRequestConfig, StateConfig, load_config
from obdpi.decoder import CanDecoder
from obdpi.elm.protocol import Elm327, parse_monitor_line, split_header_data
from obdpi.interlock import SafetyInterlock
from obdpi.models import CanFrame, LinkState, LinkStatus, SignalUpdate
from obdpi.publisher import WsPublisher
from obdpi.state import VehicleStateStore
from obdpi.transports.base import Transport
from obdpi.transports.elm import ElmTransport
from obdpi.transports.replay import ReplayTransport
from obdpi.transports.simulator import SimulatorTransport

ROOT = Path(__file__).resolve().parents[1]


def write(tmp_path: Path, text: str, name: str = "c.yaml") -> Path:
    p = tmp_path / name
    p.write_text(text, encoding="utf-8")
    return p


def run_transport(t: Transport, seconds: float) -> list:
    events: list = []
    t.start(events.append)
    time.sleep(seconds)
    t.stop()
    return events


# --------------------------------------------------------------------------- main.py / cli


def test_main_reports_missing_library_before_starting(monkeypatch):
    spec = importlib.util.spec_from_file_location("obdpi_main_entry", ROOT / "main.py")
    mod = importlib.util.module_from_spec(spec)
    spec.loader.exec_module(mod)
    real = importlib.util.find_spec
    monkeypatch.setattr(mod.importlib.util, "find_spec", lambda name, *a: None if name == "serial" else real(name, *a))
    with pytest.raises(SystemExit) as ei:
        mod.main(["run", "-c", "config/vgate_icar_pro_2s.yaml"])
    assert "'serial'" in str(ei.value) and "pip install" in str(ei.value)


def test_port_zero_is_respected(mock_config_path):
    from obdpi.cli import _apply_port

    cfg = load_config(mock_config_path)
    _apply_port(cfg, None)
    assert cfg.publisher.port == 8765
    _apply_port(cfg, 0)
    assert cfg.publisher.port == 0


@pytest.mark.parametrize("args", [["replay", "khong_co.log"], ["mock", "-c", "tests/__bad__.yaml"]])
def test_bad_inputs_give_clean_error_not_traceback(args, tmp_path):
    bad = ROOT / "tests" / "__bad__.yaml"
    bad.write_text("publisher: [1, 2\n", encoding="utf-8")  # YAML sai cú pháp
    try:
        r = subprocess.run([sys.executable, str(ROOT / "main.py"), *args], cwd=ROOT, capture_output=True,
                           encoding="utf-8", errors="replace", timeout=60)
    finally:
        bad.unlink()
    assert r.returncode != 0
    assert "Lỗi config" in r.stderr and "Traceback" not in r.stderr, r.stderr


# --------------------------------------------------------------------------- config validation


@pytest.mark.parametrize("text, match", [
    ("transport:\n  elm:\n    monitor_ids: ['ZZ']\n", "không phải số hex"),
    ("transport:\n  elm:\n    poll:\n      - { pid: '99' }\n", "chưa có trong obd/pids.py"),
    ("transport:\n  elm:\n    poll:\n      - { pid: '49', calib: [15.0] }\n", "calib"),
    ("transport:\n  elm:\n    poll:\n      - { name: x, request: '22F01' }\n", "chẵn"),
    ("transport:\n  elm:\n    poll:\n      - { name: x, request: '22F010', header: '7E' }\n", "header"),
    ("interlock:\n  gear_fallback: operator\n", "key không hợp lệ"),  # đã bỏ: xe số tự động có cần số trên CAN
    ("interlock:\n  allowed_gears: ['X']\n", "allowed_gears"),
    ("publisher: [1, 2\n", "YAML sai cú pháp"),
])
def test_config_rejects_bad_values_with_clear_message(tmp_path, text, match):
    with pytest.raises(ConfigError, match=match):
        load_config(write(tmp_path, text))


def test_missing_replay_file_is_config_error(tmp_path):
    with pytest.raises(ConfigError, match="Không tìm thấy file replay"):
        ReplayTransport(tmp_path / "nope.log")


def test_bad_dbc_is_config_error(tmp_path):
    bad = write(tmp_path, "BO_ khong phai dbc", "x.dbc")
    with pytest.raises(ConfigError, match="DBC"):
        CanDecoder(bad, {})


# --------------------------------------------------------------------------- ELM parsing


def test_corrupted_11bit_line_is_not_turned_into_fake_29bit_frame():
    line = "1A0123456789"  # dòng 11-bit bị rơi 1 ký tự qua Bluetooth -> độ dài chẵn
    assert split_header_data(line)[2] is True  # không biết protocol: heuristic cũ đoán 29-bit
    assert split_header_data(line, id_len=3) is None  # biết protocol 6 (11-bit): loại bỏ
    assert parse_monitor_line("0C07CFC0A0000000003", 1.0, id_len=3).arb_id == 0x0C0
    assert parse_monitor_line("18 DA F1 10 03 41 0D 00", 1.0, id_len=3) is None
    assert parse_monitor_line("18DAF1100341", 1.0, id_len=8).arb_id == 0x18DAF110


@pytest.mark.parametrize("dpn, num, ext, width", [("A6", "6", False, 3), ("6", "6", False, 3),
                                                  ("AA", "A", True, 8), ("A", "A", True, 8), ("A9", "9", True, 8)])
def test_atdpn_parsing_keeps_protocol_a(dpn, num, ext, width):
    fake = FakeElm(dpn=dpn)
    fake.open()
    elm = Elm327(fake)
    elm.initialize()
    elm.ensure_protocol()
    assert (elm.protocol_num, elm.extended_ids, elm.id_len) == (num, ext, width)


def test_failed_pid_bitmap_read_does_not_disable_real_pids():
    # 0100 báo có dải 0x20, nhưng 0120 lỗi (Bluetooth chập chờn) -> KHÔNG được kết luận xe thiếu 0x5A
    cfg = ElmConfig(mode="poll", link=LinkConfig(type="tcp"),
                    poll=[PollRequestConfig(pid="0C"), PollRequestConfig(pid="5A", signal="accel_pct")])
    t = ElmTransport(cfg, link_factory=lambda _c: FakeElm(responses={"0120": ["NO DATA"]}))
    events = run_transport(t, 0.5)
    assert any(isinstance(e, SignalUpdate) and e.name == "accel_pct" for e in events)
    assert not any(r.unsupported for r in t.requests)


def test_pid_outside_a_fully_read_bitmap_is_disabled():
    cfg = ElmConfig(mode="poll", link=LinkConfig(type="tcp"), poll=[PollRequestConfig(pid="0C"), PollRequestConfig(pid="49")])
    t = ElmTransport(cfg, link_factory=lambda _c: FakeElm())  # bitmap đọc đủ, 0x49 không có
    run_transport(t, 0.3)
    assert [r.unsupported for r in t.requests] == [False, True]


def test_hybrid_without_ids_polls_instead_of_sniffing_whole_bus():
    fake = FakeElm()
    cfg = ElmConfig(mode="hybrid", link=LinkConfig(type="tcp"), read_vehicle_info=False, poll=[PollRequestConfig(pid="0C")])
    t = ElmTransport(cfg, link_factory=lambda _c: fake)
    events = run_transport(t, 0.4)
    assert "ATMA" not in fake.sent and t.stats["active_mode"] == "poll"
    assert any(isinstance(e, SignalUpdate) and e.name == "rpm" for e in events)


def test_slow_poll_signals_get_age_hint_and_stay_valid():
    cfg = ElmConfig(mode="poll", link=LinkConfig(type="tcp"), read_vehicle_info=False,
                    poll=[PollRequestConfig(pid="0C"), PollRequestConfig(pid="05", every=5)])
    events = run_transport(ElmTransport(cfg, link_factory=lambda _c: FakeElm()), 0.8)
    hints = {e.name: e.max_age for e in events if isinstance(e, SignalUpdate) and e.max_age}
    assert hints["coolant_c"] > hints["rpm"]
    store = VehicleStateStore(StateConfig(poll_stale_s=0.05), SafetyInterlock(load_config(None).interlock), "t")
    store.apply(SignalUpdate("coolant_c", 88, time.time(), "pid:05", max_age=0.5))
    time.sleep(0.1)
    assert store.value("coolant_c") == (88.0, True)  # quá poll_stale_s nhưng chưa quá max_age


# --------------------------------------------------------------------------- transport crash -> exit code


class _CrashingTransport(Transport):
    kind = "crash"

    def _run(self, sink):
        sink(LinkStatus(LinkState.UP, "x"))
        time.sleep(0.1)
        raise RuntimeError("bug giả lập")  # RuntimeError KHÔNG được coi là "shutdown bình thường"


def test_transport_crash_stops_app_with_nonzero_exit(mock_config_path):
    cfg = load_config(mock_config_path)
    cfg.publisher.host, cfg.publisher.port = "127.0.0.1", 0
    app = App(cfg, transport=_CrashingTransport())

    async def main():
        await asyncio.wait_for(app.run(), timeout=10)

    asyncio.run(main())
    assert app.exit_code == 1 and "bug giả lập" in app.transport.fatal_error


def test_elm_config_error_in_monitor_mode_is_raised_at_startup():
    with pytest.raises(ConfigError):
        ElmTransport(ElmConfig(mode="monitor", poll=[PollRequestConfig(pid="FF")]))


# --------------------------------------------------------------------------- logging / publisher không làm chết luồng dữ liệu


class _FullDiskLogger:
    session = "x"
    current_path = None

    def write(self, frame):
        raise OSError(28, "No space left on device")

    def close(self):
        pass


def test_disk_full_disables_logging_but_keeps_decoding(decoder):
    state = VehicleStateStore(StateConfig(), SafetyInterlock(load_config(None).interlock), "t")
    pipe = Pipeline(state, decoder, _FullDiskLogger())
    pipe.handle(CanFrame(time.time(), 0x0C0, bytes.fromhex("7CFC0A0000000003")))
    assert state.value("steer_deg") == (-90.0, True)
    assert pipe.logger is None and "No space" in pipe.log_error
    pipe.handle(CanFrame(time.time(), 0x0C0, bytes.fromhex("8403000000000000")))
    assert state.value("steer_deg")[0] == 90.0


def test_command_exception_becomes_error_reply_not_disconnect():
    store = VehicleStateStore(StateConfig(), SafetyInterlock(load_config(None).interlock), "t")

    def boom(_msg):
        raise OSError("disk full")

    pub = WsPublisher(load_config(None).publisher, store, boom)
    reply = pub.handle_command('{"cmd": "mark", "id": 7}')
    assert reply["ok"] is False and "internal_error" in reply["error"] and reply["id"] == 7


# --------------------------------------------------------------------------- replay


def test_replay_of_unparseable_file_stops_instead_of_spinning(tmp_path):
    f = write(tmp_path, "can0  123   [2]  11 22\nrác\n", "x.log")  # candump không timestamp: không đọc được
    t = ReplayTransport(f, speed=1.0, loop=True)
    events = run_transport(t, 0.3)
    assert t.stats["loops"] == 0 and t.stats["skipped_lines"] == 2
    downs = [e for e in events if isinstance(e, LinkStatus) and e.state == LinkState.DOWN]
    assert downs and "không có frame hợp lệ" in downs[0].detail


def test_replay_single_frame_file_does_not_flood(tmp_path):
    f = write(tmp_path, "(1700000000.000000) can0 0C0#7CFC0A0000000003\n", "one.log")
    t = ReplayTransport(f, speed=1.0, loop=True)
    events = run_transport(t, 1.2)
    frames = [e for e in events if isinstance(e, CanFrame)]
    assert 1 <= len(frames) <= 4  # trước đây ~15 000 frame/s


def test_candump_ta_format_is_understood():
    f = CanFrame.from_candump("(1700000000.123456)  can0  1A0   [3]  4B 01 00")
    assert f == CanFrame(1700000000.123456, 0x1A0, bytes.fromhex("4B0100"))
    assert CanFrame.from_candump("(1.0)  can0  18DAF110   [2]  02 10").extended
    assert CanFrame.from_candump("(1.0)  can0  1A0   [2]  remote request") is None
    assert CanFrame.from_candump("(1.0) can0 1A0#4B01").data == b"\x4b\x01"


# --------------------------------------------------------------------------- simulator


def test_sim_set_rejects_out_of_range_and_parses_bools_strictly(mock_config_path, sim_dbc):
    sim = SimulatorTransport(load_config(mock_config_path).transport.simulator, sim_dbc)
    for bad in ({"speed_kph": 1000}, {"speed_kph": math.inf}, {"steer_deg": "trái"}, {"brake_on": "maybe"},
                {"gear": "X"}, {"turn_signal": "UP"}):
        with pytest.raises(ValueError):
            sim.control({"cmd": "sim_set", **bad})
    assert sim.control({"cmd": "sim_set", "brake_on": "false", "seatbelt_on": 1})["overrides"] == {
        "brake_on": False, "seatbelt_on": True}
    with pytest.raises(ValueError):  # lỗi ở 1 key -> không áp dụng key nào
        sim.control({"cmd": "sim_set", "gear": "D", "speed_kph": -1})
    assert "gear" not in sim.control({"cmd": "sim_set"})["overrides"]
    s = sim._values(0, 0.01)
    s["speed_kph"] = 9999  # phòng thủ lớp 2: encode không bao giờ làm chết thread
    assert sim._encode("ENGINE", s).arb_id == 0x3C0


@pytest.fixture
def decoder(mock_config_path):
    cfg = load_config(mock_config_path)
    return CanDecoder(cfg.resolve_path(cfg.decoder.dbc), cfg.decoder.signals)


# --------------------------------------------------------------------------- Bluetooth RFCOMM: Vgate chỉ nhận 1 kết nối


class _FakeBtSocket:
    """Socket AF_BLUETOOTH giả: connect() treo tới khi bị đóng (hang=True) hoặc thành công ngay."""

    hang = True
    made: list[_FakeBtSocket] = []
    connected_at: list[float] = []

    def __init__(self, *_args):
        import threading

        self.closed = False
        self._wake = threading.Event()
        _FakeBtSocket.made.append(self)

    def settimeout(self, _t):
        pass

    def connect(self, _addr):
        if _FakeBtSocket.hang:
            self._wake.wait(5)
        if self.closed:
            raise OSError("socket đã đóng")
        _FakeBtSocket.connected_at.append(time.monotonic())

    def shutdown(self, _how):
        self._wake.set()

    def close(self):
        self.closed = True
        self._wake.set()


@pytest.fixture
def fake_bt(monkeypatch):
    import socket

    from obdpi.elm import link as link_mod

    monkeypatch.setattr(socket, "AF_BLUETOOTH", 31, raising=False)
    monkeypatch.setattr(socket, "BTPROTO_RFCOMM", 3, raising=False)
    monkeypatch.setattr(socket, "socket", _FakeBtSocket)
    monkeypatch.setattr(link_mod, "_rfcomm_last_closed", {})
    _FakeBtSocket.made, _FakeBtSocket.connected_at, _FakeBtSocket.hang = [], [], True
    return link_mod


def test_rfcomm_close_aborts_hanging_connect(fake_bt):
    """Dừng gateway lúc đang kết nối: close() phải cắt connect() dở và KHÔNG thử kênh tiếp theo (không giữ Vgate)."""
    import threading

    link = fake_bt.RfcommLink("AA:BB:CC:DD:EE:FF", channel="auto")
    errors: list[Exception] = []
    t = threading.Thread(target=lambda: _capture(link.open, errors))
    t.start()
    deadline = time.monotonic() + 2
    while not _FakeBtSocket.made and time.monotonic() < deadline:
        time.sleep(0.01)
    started = time.monotonic()
    link.close()
    t.join(2)
    assert not t.is_alive() and time.monotonic() - started < 1.0
    assert len(errors) == 1 and "đã đóng" in str(errors[0])
    assert len(_FakeBtSocket.made) == 1 and _FakeBtSocket.made[0].closed  # kênh 2..5 không được thử
    assert not _FakeBtSocket.connected_at


def test_rfcomm_reopen_waits_for_adapter_to_release(fake_bt, monkeypatch):
    monkeypatch.setattr(fake_bt, "RFCOMM_SETTLE_S", 0.3)
    _FakeBtSocket.hang = False
    first = fake_bt.RfcommLink("aa:bb:cc:dd:ee:ff")
    first.open()
    first.close()
    closed_at = time.monotonic()
    second = fake_bt.RfcommLink("AA:BB:CC:DD:EE:FF")  # cùng adapter, khác chữ hoa/thường
    second.open()
    assert _FakeBtSocket.connected_at[-1] - closed_at >= 0.25
    other = fake_bt.RfcommLink("11:22:33:44:55:66")  # adapter khác: không phải chờ
    t0 = time.monotonic()
    other.open()
    assert time.monotonic() - t0 < 0.2


def _capture(fn, errors: list[Exception]) -> None:
    try:
        fn()
    except Exception as exc:  # noqa: BLE001 - test ghi lại lỗi của thread
        errors.append(exc)
