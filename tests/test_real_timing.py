"""Các lỗi chỉ lộ ra khi adapter có độ trễ thật và khoá điện bật SAU khi gateway chạy (bản Kotlin: RealTimingTest.kt)."""

from __future__ import annotations

import csv
import time
from pathlib import Path
from typing import Any, Callable

import pytest
from fake_elm import TEST_VIN
from latency_elm import Car, LatencyElm

from obdpi.app import App
from obdpi.config import ElmConfig, LinkConfig, PollRequestConfig, load_config
from obdpi.elm.protocol import Elm327, ElmTimeout
from obdpi.models import CanFrame, LinkState, LinkStatus, SignalUpdate, VehicleInfo
from obdpi.transports.elm import ElmTransport

FRAMES = {0x0C0: (0.02, "7CFC0A0000000003")}
PIDS = [PollRequestConfig(pid=p) for p in ("0C", "0D", "11", "05")]


def wait_for(cond: Callable[[], Any], timeout: float, what: str) -> Any:
    end = time.monotonic() + timeout
    while time.monotonic() < end:
        v = cond()
        if v:
            return v
        time.sleep(0.02)
    raise AssertionError(f"Hết giờ chờ {what}")


def vins(events: list) -> list[str]:
    return [e.vin for e in events if isinstance(e, VehicleInfo) and e.vin]


# --------------------------------------------------------------------------- khoá điện bật sau khi gateway chạy


@pytest.mark.parametrize(("mode", "protocol"), [("poll", "0"), ("poll", "6"), ("hybrid", "0"), ("hybrid", "6"), ("monitor", "6")])
def test_ignition_turned_on_after_start(mode: str, protocol: str):
    car = Car(ignition=False, frames=FRAMES)
    cfg = ElmConfig(mode=mode, protocol=protocol, hybrid_monitor_ms=200, no_data_timeout_s=0.5,
                    link=LinkConfig(type="tcp"), poll=PIDS)
    t = ElmTransport(cfg, monitor_ids=[] if mode == "poll" else [0x0C0], link_factory=lambda _c: LatencyElm(car))
    events: list = []
    t.start(events.append)
    try:
        # đủ lâu để cách cũ kịp "tạm bỏ qua 30 s" mọi PID
        wait_for(lambda: any(isinstance(e, LinkStatus) and e.state == LinkState.NO_DATA for e in events), 4, "NO_DATA")
        time.sleep(4.0 if (mode, protocol) == ("poll", "6") else 0.5)
        assert not vins(events)
        n = len(events)
        car.ignition = True
        wait_for(lambda: vins(events[n:]), 8, "VIN sau khi bật khoá điện")
        n = len(events)
        if mode != "monitor":
            wait_for(lambda: any(isinstance(e, SignalUpdate) and e.name == "rpm" and e.value == 1726.0
                                 for e in events[n:]), 5, "rpm")
        if mode != "poll":
            wait_for(lambda: any(isinstance(e, CanFrame) for e in events[n:]), 5, "frame CAN")
        assert t.stats["active_mode"] == mode
        assert [e for e in events if isinstance(e, LinkStatus)][-1].state == LinkState.UP
        assert car.opens == 1  # không phải ngắt Bluetooth để phục hồi
    finally:
        t.stop()


@pytest.mark.parametrize("search_s", [0.4, 2.5])  # 2.5 s: lâu hơn thời gian chờ 2 s của một request
def test_ignition_cycled_while_running(search_s: float):
    car = Car()
    t = ElmTransport(ElmConfig(mode="poll", link=LinkConfig(type="tcp"), poll=PIDS),
                     link_factory=lambda _c: LatencyElm(car, search_s=search_s))
    events: list = []

    def rpm_since(n: int) -> bool:
        return any(isinstance(e, SignalUpdate) and e.name == "rpm" and e.value == 1726.0 for e in events[n:])

    t.start(events.append)
    try:
        wait_for(lambda: rpm_since(0), 5, "rpm lần 1")
        car.ignition = False
        time.sleep(4.0)
        n = len(events)
        car.ignition = True
        wait_for(lambda: rpm_since(n), 5, "rpm sau khi bật lại khoá điện")  # không bị "tạm bỏ qua 30 s"
        assert vins(events)[-1] == TEST_VIN and car.opens == 1
    finally:
        t.stop()


def test_search_longer_than_protocol_timeout_keeps_replies_in_step():
    car = Car(ignition=False)
    fake = LatencyElm(car, search_s=1.0)
    fake.open()
    elm = Elm327(fake)
    elm.initialize()
    elm.ensure_protocol(timeout=0.3)  # hết giờ khi ELM còn đang SEARCHING
    assert elm.protocol_num in (None, "0")  # không lấy nhầm "STOPPED" làm protocol
    car.ignition = True
    elm.ensure_protocol()
    assert elm.protocol_num == "6"
    assert elm.query("010D")[0x7E8][1] == 0x0D
    assert elm.query("010C")[0x7E8][1] == 0x0C


def test_late_reply_is_not_taken_for_the_next_request():
    car = Car()
    fake = LatencyElm(car)
    fake.open()
    elm = Elm327(fake)
    elm.initialize()
    elm.ensure_protocol()
    fake.obd_s = 0.4
    with pytest.raises(ElmTimeout):
        elm.query("010C", timeout=0.1)
    fake.obd_s = 0.02
    for pid in (0x0D, 0x05, 0x0C):
        assert elm.query(f"01{pid:02X}")[0x7E8][1] == pid


# --------------------------------------------------------------------------- VIN


@pytest.mark.parametrize("dtc_reply", [["7E8037F0311"], ["?"], ["7E8024300"]])
def test_vin_kept_when_trouble_codes_unavailable(dtc_reply: list[str]):
    car = Car(responses={"03": dtc_reply})
    t = ElmTransport(ElmConfig(mode="poll", link=LinkConfig(type="tcp"), poll=PIDS), link_factory=lambda _c: LatencyElm(car))
    events: list = []
    t.start(events.append)
    try:
        info = wait_for(lambda: next((e for e in events if isinstance(e, VehicleInfo)), None), 5, "thông tin xe")
        assert info.vin == TEST_VIN and "0C" in info.supported_pids and info.dtcs == []
    finally:
        t.stop()


# --------------------------------------------------------------------------- CSV tín hiệu


def test_csv_marks_stale_values_and_keeps_extra_signals(root: Path, tmp_path: Path):
    cfg = load_config(root / "config" / "vgate_icar_pro_2s.yaml")
    cfg.logging.dir, cfg.logging.min_free_mb, cfg.logging.csv_hz = str(tmp_path), 0, 20
    cfg.state.poll_stale_s = 0.5
    car = Car()
    app = App(cfg, ElmTransport(cfg.transport.elm, link_factory=lambda _c: LatencyElm(car)))
    path = next(tmp_path.glob("*_signals.csv"))

    def run(seconds: float) -> None:
        end = time.monotonic() + seconds
        while time.monotonic() < end:
            while events:
                app.pipeline.handle(events.pop(0))
            app._write_csv(app.state.snapshot())
            time.sleep(0.02)

    def rows() -> list[dict[str, str]]:
        with path.open(encoding="utf-8", newline="") as fh:
            return list(csv.DictReader(fh))

    events: list = []
    app.transport.start(events.append)
    try:
        run(4.0)
        live = [r for r in rows() if r["rpm"]]  # đọc khi CHƯA đóng file: app chết lúc này vẫn còn dữ liệu
        assert live and time.time() - float(live[-1]["ts"]) < 2.0
        assert live[-1]["rpm"] == "1726.0" and live[-1]["stale"] == ""
        assert (live[-1]["coolant_c"], live[-1]["battery_v"], live[-1]["throttle_pct"]) == ("90.0", "12.4", "20.0")
        car.ignition = False
        run(3.0)
    finally:
        app.transport.stop()
        app.csv.close()
    last = rows()[-1]
    assert last["rpm"] == "1726.0" and {"rpm", "speed_kph", "accel_pct"} <= set(last["stale"].split("|"))
    assert "gear" not in last["stale"].split("|")  # chưa từng có dữ liệu: ô trống, không phải "cũ"
