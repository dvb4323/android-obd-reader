"""Tích hợp: simulator -> candump log -> replay -> decode -> state; WebSocket + client SDK."""

import asyncio
import threading
import time

import pytest

from obdpi.analyze import run_analyze
from obdpi.app import App, Pipeline
from obdpi.client import VehicleClient
from obdpi.config import load_config
from obdpi.decoder import CanDecoder
from obdpi.interlock import SafetyInterlock
from obdpi.logger import CandumpLogger
from obdpi.models import CanFrame
from obdpi.state import VehicleStateStore
from obdpi.transports.replay import ReplayTransport
from obdpi.transports.simulator import SimulatorTransport, demo_scenario


def test_simulator_log_replay_roundtrip(tmp_path, mock_config_path):
    cfg = load_config(mock_config_path)
    dbc = cfg.resolve_path(cfg.decoder.dbc)

    # 1) simulator -> file candump
    logger = CandumpLogger(tmp_path, label="sim")
    sim = SimulatorTransport(cfg.transport.simulator, dbc)
    sim.start(lambda ev: logger.write(ev) if isinstance(ev, CanFrame) else None)
    time.sleep(0.5)
    sim.stop()
    logger.close()
    assert logger.frames > 50 and logger.current_path.exists()

    # 2) replay nhanh nhất có thể -> pipeline -> state
    decoder = CanDecoder(dbc, cfg.decoder.signals)
    state = VehicleStateStore(cfg.state, SafetyInterlock(cfg.interlock), "replay")
    pipe = Pipeline(state, decoder, None)
    replay = ReplayTransport(logger.current_path, speed=0, loop=False)
    replay.start(pipe.handle)  # chạy thẳng (không qua event loop) — đủ cho test
    time.sleep(0.5)
    replay.stop()
    snap = state.snapshot()
    assert snap["gear"] == "P" and snap["parking_brake"] is True  # số tự động: 2,5 s đầu kịch bản ở P
    assert snap["rpm"] == pytest.approx(780, abs=50)
    assert decoder.decode_errors == 0

    # 3) analyze tìm thấy 4 message + noise
    report = run_analyze(logger.current_path)
    for arb in ("C0", "1A0", "2B0", "3C0"):
        assert arb in report


def test_demo_scenario_hits_interlock_case():
    assert demo_scenario(37)["gear"] == "D"
    assert demo_scenario(2)["gear"] == "P" and demo_scenario(3)["gear"] == "N"
    assert abs(demo_scenario(7.5)["steer_deg"]) > 400


class RunningApp:
    def __init__(self, app: App):
        self.app = app
        self.loop: asyncio.AbstractEventLoop | None = None
        self.ready = threading.Event()
        self.thread = threading.Thread(target=self._run, daemon=True)

    def _run(self):
        async def main():
            self.loop = asyncio.get_running_loop()
            stop = asyncio.Event()
            self.stop_event = stop
            task = asyncio.create_task(self.app.run(stop))
            while self.app.publisher._server is None:
                await asyncio.sleep(0.01)
            self.ready.set()
            await task

        asyncio.run(main())

    def __enter__(self):
        self.thread.start()
        assert self.ready.wait(5)
        return self

    def __exit__(self, *exc):
        self.loop.call_soon_threadsafe(self.stop_event.set)
        self.thread.join(10)


def wait_for(pred, timeout=5.0):
    end = time.monotonic() + timeout
    while time.monotonic() < end:
        v = pred()
        if v:
            return v
        time.sleep(0.02)
    raise AssertionError("hết thời gian chờ")


def test_websocket_contract_with_client_sdk(mock_config_path):
    cfg = load_config(mock_config_path)
    cfg.publisher.host, cfg.publisher.port = "127.0.0.1", 0
    cfg.transport.simulator.scenario = "idle"
    with RunningApp(App(cfg)) as ra:
        client = VehicleClient(f"ws://127.0.0.1:{ra.app.publisher.port}").start()
        try:
            snap = wait_for(client.latest)
            assert client.hello["type"] == "hello" and "steer_deg" in client.hello["signals"]
            snap = wait_for(lambda: (s := client.latest()) and s.interlock_ok and s)
            assert snap.gear == "N" and snap.engine_running and snap.link_state == "up"

            reply = client.request("sim_set", gear="D", steer_deg=-120)
            assert reply["ok"], reply
            snap = wait_for(lambda: (s := client.latest()) and s.gear == "D" and s)
            assert snap.interlock_reasons == ["gear_not_allowed:D"] and snap.steer_deg == pytest.approx(-120, abs=0.2)
            names = [e["name"] for e in wait_for(lambda: client.events() or None)]
            assert "gear_changed" in names or "interlock_changed" in names

            status = client.request("get_status")
            assert status["ok"] and status["status"]["frames"] > 0
            assert client.request("nope")["error"] == "unknown_command"
            assert client.request("sim_set", gear="X")["ok"] is False
        finally:
            client.stop()
