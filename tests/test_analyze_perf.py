"""Công cụ Phase 2 (analyze --rank), đo hiệu năng (bench/soak) và dọn log (retention)."""

from __future__ import annotations

import dataclasses
import os
import time
from pathlib import Path

import pytest
from test_pipeline import RunningApp

from obdpi.analyze import rank_candidates, rank_gear_candidates
from obdpi.app import App
from obdpi.config import load_config
from obdpi.logger import CandumpLogger, enforce_retention
from obdpi.models import CanFrame
from obdpi.perf import run_bench, run_soak
from obdpi.transports.simulator import PERIODS, SimulatorTransport, demo_scenario


def simulated_session(cfg, dbc, seconds: float = 30.0):
    """Frame + marker giống một buổi reverse-engineer thật: idle -> đánh lái -> phanh -> ga."""
    sim = SimulatorTransport(cfg.transport.simulator, dbc)
    frames = []
    step = 0.01
    prev_steer = 0.0
    for k in range(int(seconds / step)):
        t = k * step
        s = demo_scenario(t)
        s["rpm"] = 780.0 + s["accel_pct"] * 45.0
        s["steer_rate"] = (s["steer_deg"] - prev_steer) / step
        prev_steer = s["steer_deg"]
        for name, period in PERIODS.items():
            if k % round(period / step) == 0:
                frames.append(dataclasses.replace(sim._encode(name, s), ts=1000.0 + t))
        if k % 10 == 0:
            frames += [dataclasses.replace(sim._noise_frame(a), ts=1000.0 + t) for a in sim._noise]
    markers = [(1003.5, "idle"), (1005.0, "steer"), (1015.0, "brake"), (1021.0, "accel"), (1030.0, "end")]
    return frames, markers


def section(report: list[str], label: str) -> list[str]:
    start = next(i for i, line in enumerate(report) if line.startswith(f"[{label}]"))
    end = next((i for i in range(start + 1, len(report)) if report[i].startswith("[")), len(report))
    return report[start + 1 : end]


def test_rank_finds_steering_brake_and_accel(mock_config_path, sim_dbc):
    frames, markers = simulated_session(load_config(mock_config_path), sim_dbc)
    report = rank_candidates(frames, markers, top=3)
    steer = section(report, "steer")
    assert any("ID 0C0 byte 0-1 LE có dấu" in line and "0|16@1-" in line for line in steer), steer
    brake = section(report, "brake")
    assert any("ID 1A0 byte 1 bit 0" in line and "8|1@1+" in line for line in brake), brake
    accel = section(report, "accel")
    assert any("ID 1A0 byte 0 " in line for line in accel), accel
    # byte rác ngẫu nhiên của các ID nhiễu không được lọt vào top analog
    assert not any(line.strip().startswith("analog") and "ID 100 " in line for line in report)


def test_bench_runs_and_reports_throughput(mock_config_path):
    res = run_bench(load_config(mock_config_path), frames=5000)
    assert res["frames_per_s"] > 1000 and res["decode_errors"] == 0


def test_soak_measures_rate_and_gaps(mock_config_path, tmp_path):
    cfg = load_config(mock_config_path)
    cfg.publisher.host, cfg.publisher.port = "127.0.0.1", 0
    cfg.transport.simulator.scenario = "idle"
    with RunningApp(App(cfg)) as ra:
        res = run_soak(f"ws://127.0.0.1:{ra.app.publisher.port}", minutes=0.03, out_dir=tmp_path, progress_s=999)
    assert res["states"] > 30 and 20 < res["rate_hz"] < 40
    assert res["seq_jumps"] == 0 and res["reconnects"] == 0
    assert res["valid_ratio"]["steer_deg"] > 0.9
    assert Path(res["report_file"]).exists()


def test_retention_deletes_oldest_obdpi_logs_only(tmp_path):
    mb = b"x" * (1024 * 1024)
    files = ["20260101_000000_a.log", "20260102_000000_b.log", "20260103_000000_c.log", "ghi_chu.log"]
    for i, name in enumerate(files):
        p = tmp_path / name
        p.write_bytes(mb)
        os.utime(p, (1_700_000_000 + i, 1_700_000_000 + i))
    deleted = enforce_retention(tmp_path, keep_mb=2.5, protect=[tmp_path / "20260101_000000_a.log"])
    assert [p.name for p in deleted] == ["20260102_000000_b.log"]  # cũ nhất bị bảo vệ -> xoá file kế tiếp
    assert (tmp_path / "ghi_chu.log").exists()  # không phải file của obdpi -> không bao giờ xoá


def test_low_disk_space_raises_so_logging_is_paused(tmp_path):
    with pytest.raises(OSError):
        enforce_retention(tmp_path, min_free_mb=1e12)  # "cần 1 EB trống"
    logger = CandumpLogger(tmp_path, min_free_mb=1e12)
    with pytest.raises(OSError):
        logger.write(CanFrame(time.time(), 1, b""))


def gear_session(cfg, dbc):
    """Buổi ghi log cho xe số tự động: giữ phanh, chuyển P -> R -> N -> D -> N, mỗi vị trí ~5 s (đúng quy trình RE)."""
    sim = SimulatorTransport(cfg.transport.simulator, dbc)
    plan = [("P", 0.0), ("R", 5.0), ("N", 10.0), ("D", 15.0), ("N", 20.0)]
    frames, step = [], 0.01
    for k in range(int(25.0 / step)):
        t = k * step
        gear = [g for g, t0 in plan if t >= t0][-1]
        s = {**demo_scenario(4.0), "gear": gear, "brake_on": True, "brake_pct": 50.0, "rpm": 780.0, "steer_rate": 0.0}
        for name, period in PERIODS.items():
            if k % round(period / step) == 0:
                frames.append(dataclasses.replace(sim._encode(name, s), ts=2000.0 + t))
        if k % 10 == 0:
            frames += [dataclasses.replace(sim._noise_frame(a), ts=2000.0 + t) for a in sim._noise]
    markers = [(2000.5 + t0, f"gear_{g}") for g, t0 in plan] + [(2025.0, "end")]
    return frames, markers


def test_rank_finds_automatic_gear_lever_and_suggests_map(mock_config_path, sim_dbc):
    frames, markers = gear_session(load_config(mock_config_path), sim_dbc)
    lines = rank_gear_candidates(frames, markers, top=3)
    assert lines[0].split()[1:6] == ["ID", "2B0", "byte", "0", "bit"], lines
    assert "P=0 R=1 N=2 D=3" in lines[0] and "SG_ GEAR : 0|2@1+" in lines[0]
    assert 'map: { 0: "P", 1: "R", 2: "N", 3: "D" }' in lines[0]
    assert not any("ID 0C0" in line or "ID 3C0" in line for line in lines)  # counter / vòng tua không phải cần số


def test_rank_gear_needs_two_positions():
    assert "cần >= 2 nhãn" in rank_gear_candidates([], [(1.0, "gear_N"), (2.0, "end")])[0]
