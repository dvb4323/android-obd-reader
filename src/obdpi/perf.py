"""Đo hiệu năng / độ ổn định — số liệu cho chương "Kết quả thực nghiệm" của đồ án.

    python main.py bench                                   # năng lực xử lý của pipeline (không cần xe/adapter)
    python main.py soak --url ws://127.0.0.1:8765 --minutes 60 --out logs   # chạy cạnh service, đóng vai UI

bench: đẩy CAN frame tổng hợp qua decoder + state + snapshot JSON, đo frame/s và µs/frame. So với tải thật
       (vài trăm frame/s sau khi lọc ID, tối đa ~3000 frame/s khi nghe cả bus 500k) để biết Pi4 còn dư bao nhiêu.
soak : kết nối WebSocket như UI của teammate, ghi lại: tần số state thực tế, khoảng trống lớn nhất giữa 2 bản tin,
       số lần > 100 ms, seq bị nhảy, interlock đổi trạng thái, link đổi trạng thái, tỉ lệ valid của từng tín hiệu,
       độ trễ server -> client. Xuất JSON để đưa vào báo cáo.
"""

from __future__ import annotations

import dataclasses
import json
import statistics
import time
from collections import Counter
from pathlib import Path
from typing import Any

from .config import AppConfig
from .contract import CORE_NAMES
from .decoder import CanDecoder
from .interlock import SafetyInterlock
from .models import CanFrame
from .publisher import _dumps
from .state import VehicleStateStore


def run_bench(cfg: AppConfig, frames: int = 200_000) -> dict[str, Any]:
    from .app import Pipeline
    from .transports.simulator import PERIODS, SimulatorTransport, demo_scenario

    dbc = cfg.resolve_path(cfg.decoder.dbc)
    if dbc is None:
        raise SystemExit("bench cần config có decoder.dbc (mặc định config/mock.yaml)")
    decoder = CanDecoder(dbc, cfg.decoder.signals)
    state = VehicleStateStore(cfg.state, SafetyInterlock(cfg.interlock), "bench")
    pipe = Pipeline(state, decoder, None)

    # Bộ frame mẫu: frame thật của xe giả lập (decode được) + frame "rác" (bị lọc bỏ) theo tỉ lệ bus thật.
    sim = SimulatorTransport(cfg.transport.simulator, dbc)
    samples: list[CanFrame] = []
    for k in range(200):
        s = demo_scenario(k * 0.3)
        s.update(rpm=800.0 + k, steer_rate=0.0)
        samples += [sim._encode(name, s) for name in PERIODS]
        samples.append(sim._noise_frame(0x100 + k))
    n_decoded = sum(1 for f in samples if f.arb_id in decoder.wanted_ids)

    t0 = time.perf_counter()
    next_snap, snaps, snap_cost = 0, 0, 0.0
    for i in range(frames):
        f = samples[i % len(samples)]
        pipe.handle(dataclasses.replace(f, ts=time.time()))
        if i >= next_snap:  # chen vòng publisher: 1 snapshot / 100 frame = bus 3000 frame/s với state 30 Hz
            s0 = time.perf_counter()
            _dumps(state.snapshot())
            snap_cost += time.perf_counter() - s0
            snaps += 1
            next_snap += 100
    elapsed = time.perf_counter() - t0
    fps = frames / elapsed
    res = {
        "frames": frames,
        "elapsed_s": round(elapsed, 3),
        "frames_per_s": round(fps),
        "us_per_frame": round(elapsed / frames * 1e6, 2),
        "decoded_ratio": round(n_decoded / len(samples), 2),
        "snapshot_json_us": round(snap_cost / max(1, snaps) * 1e6, 1),
        "headroom_vs_3000fps": round(fps / 3000, 1),
        "decode_errors": decoder.decode_errors,
    }
    return res


def run_soak(url: str, minutes: float, out_dir: Path | None = None, gap_ms: float = 100.0,
             progress_s: float = 60.0) -> dict[str, Any]:
    from websockets.sync.client import connect

    t_start = time.monotonic()
    end = t_start + minutes * 60.0
    stats: dict[str, Any] = {"url": url, "minutes": minutes, "started": time.strftime("%Y-%m-%d %H:%M:%S")}
    gaps: list[float] = []
    lat_ms: list[float] = []
    valid_counts: Counter[str] = Counter()
    events: Counter[str] = Counter()
    n_state = seq_jumps = reconnects = 0
    last_rx: float | None = None
    last_seq: int | None = None
    last_ok: bool | None = None
    interlock_flips = 0
    max_gap = 0.0
    big_gaps = 0
    next_progress = time.monotonic() + progress_s

    while time.monotonic() < end:
        try:
            with connect(url, open_timeout=3, close_timeout=1) as ws:
                while time.monotonic() < end:
                    try:
                        raw = ws.recv(timeout=1.0)
                    except TimeoutError:
                        continue
                    now_m = time.monotonic()
                    msg = json.loads(raw)
                    kind = msg.get("type")
                    if kind == "event":
                        events[msg.get("name", "?")] += 1
                        continue
                    if kind != "state":
                        continue
                    n_state += 1
                    lat_ms.append((time.time() - msg.get("ts", time.time())) * 1000)
                    if last_rx is not None:
                        gap = now_m - last_rx
                        gaps.append(gap)
                        max_gap = max(max_gap, gap)
                        if gap * 1000 > gap_ms:
                            big_gaps += 1
                    last_rx = now_m
                    seq = msg.get("seq")
                    if last_seq is not None and seq is not None and seq != last_seq + 1:
                        seq_jumps += 1
                    last_seq = seq
                    for name, ok in msg.get("valid", {}).items():
                        valid_counts[name] += bool(ok)
                    ok = bool(msg.get("interlock", {}).get("ok"))
                    if last_ok is not None and ok != last_ok:
                        interlock_flips += 1
                    last_ok = ok
                    if now_m >= next_progress:
                        next_progress = now_m + progress_s
                        print(f"[soak] {n_state} state, max gap {max_gap * 1000:.0f} ms, >{gap_ms:.0f} ms: {big_gaps}, "
                              f"interlock đổi {interlock_flips} lần, link đổi {events['link_changed']} lần", flush=True)
        except KeyboardInterrupt:  # Ctrl+C: dừng sớm nhưng vẫn xuất báo cáo
            break
        except (OSError, TimeoutError) as exc:  # server chưa chạy / mất kết nối -> ghi nhận và thử lại
            reconnects += 1
            print(f"[soak] mất kết nối ({exc}), thử lại sau 1 s", flush=True)
            last_rx = last_seq = None
            time.sleep(1.0)
        except Exception as exc:  # noqa: BLE001 — websockets.ConnectionClosed...
            reconnects += 1
            print(f"[soak] kết nối đóng ({type(exc).__name__}), thử lại sau 1 s", flush=True)
            last_rx = last_seq = None
            time.sleep(1.0)

    def pct(xs: list[float], p: float) -> float | None:
        if not xs:
            return None
        xs = sorted(xs)
        return round(xs[min(len(xs) - 1, int(p * len(xs)))], 2)

    duration = time.monotonic() - t_start
    stats.update(
        duration_s=round(duration, 1),
        states=n_state,
        rate_hz=round(n_state / duration, 2) if duration else 0,
        gap_ms={"max": round(max_gap * 1000, 1), "p99": pct([g * 1000 for g in gaps], 0.99),
                "mean": round(statistics.fmean(gaps) * 1000, 2) if gaps else None, f"over_{gap_ms:.0f}ms": big_gaps},
        latency_ms={"p50": pct(lat_ms, 0.5), "p99": pct(lat_ms, 0.99), "max": round(max(lat_ms), 2) if lat_ms else None},
        seq_jumps=seq_jumps,
        reconnects=reconnects,
        interlock_flips=interlock_flips,
        events=dict(events),
        valid_ratio={n: round(valid_counts[n] / n_state, 3) for n in (*CORE_NAMES, "engine_running")} if n_state else {},
    )
    if out_dir is not None:
        out_dir.mkdir(parents=True, exist_ok=True)
        path = out_dir / f"soak_{time.strftime('%Y%m%d_%H%M%S')}.json"
        path.write_text(json.dumps(stats, indent=2, ensure_ascii=False), encoding="utf-8")
        stats["report_file"] = str(path)
    return stats
