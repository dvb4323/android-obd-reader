import json
from pathlib import Path

from fake_elm import TEST_VIN, FakeElm

import obdpi.probe as probe
from obdpi.config import LinkConfig


def _run(monkeypatch, tmp_path, fake):
    monkeypatch.setattr(probe, "make_link", lambda _cfg: fake)
    return probe.run_probe(LinkConfig(type="tcp"), tmp_path, monitor_s=0.3)


def test_probe_detects_broadcast(monkeypatch, tmp_path):
    frames = [f"{0x100 + i:03X}" + "0011223344556677" for i in range(8)]
    report = _run(monkeypatch, tmp_path, FakeElm(monitor_frames=frames))
    assert report["verdict"]["code"] == "BROADCAST_VISIBLE"
    assert report["vin"] == TEST_VIN
    assert report["interesting_pids"]["5A relative accel pedal"] is True
    assert report["interesting_pids"]["49 accel pedal D"] is False
    assert report["readings"]["rpm"] == 1726.0
    saved = json.loads(Path(report["report_file"]).read_text(encoding="utf-8"))
    assert saved["monitor"]["broadcast_ids"] == 8


def test_probe_detects_gateway(monkeypatch, tmp_path):
    report = _run(monkeypatch, tmp_path, FakeElm(monitor_frames=[]))
    assert report["verdict"]["code"] == "NO_BROADCAST"
