"""Phase 2 — hỗ trợ reverse-engineer từ file log candump (+ markers CSV). Chạy tốt trên Windows.

    python -m obdpi analyze logs/20261122_101500_steer.log
    python -m obdpi analyze logs/x.log --markers logs/x_markers.csv
    python -m obdpi analyze logs/x.log --id 0C0 --csv steer_0C0.csv     # xuất từng byte để vẽ bằng Excel

Cho mỗi CAN ID: tần số, DLC, byte nào thay đổi, byte nào trông như counter. Nếu có markers
(ví dụ "idle", "steer_sweep", "brake"), liệt kê byte chỉ thay đổi trong một nhãn -> ứng viên tín hiệu.
"""

from __future__ import annotations

import csv
from collections import defaultdict
from dataclasses import dataclass, field
from pathlib import Path

from .models import CanFrame


@dataclass
class IdStats:
    count: int = 0
    first: float = 0.0
    last: float = 0.0
    dlc: int = 0
    values: list[set[int]] = field(default_factory=lambda: [set() for _ in range(8)])
    changes: list[int] = field(default_factory=lambda: [0] * 8)
    counter_hits: list[int] = field(default_factory=lambda: [0] * 8)
    prev: bytes | None = None


def load_frames(path: Path) -> list[CanFrame]:
    with path.open("r", encoding="ascii", errors="replace") as fh:
        return [f for f in (CanFrame.from_candump(line) for line in fh) if f is not None]


def load_markers(path: Path) -> list[tuple[float, str]]:
    with path.open("r", encoding="utf-8") as fh:
        return sorted((float(r["ts"]), r["label"]) for r in csv.DictReader(fh))


def compute_stats(frames: list[CanFrame]) -> dict[int, IdStats]:
    stats: dict[int, IdStats] = defaultdict(IdStats)
    for f in frames:
        s = stats[f.arb_id]
        if s.count == 0:
            s.first = f.ts
        s.count += 1
        s.last = f.ts
        s.dlc = max(s.dlc, len(f.data))
        for i, b in enumerate(f.data[:8]):
            s.values[i].add(b)
            if s.prev is not None and i < len(s.prev):
                if s.prev[i] != b:
                    s.changes[i] += 1
                if (s.prev[i] + 1) & 0x0F == b & 0x0F:
                    s.counter_hits[i] += 1
        s.prev = f.data
    return stats


def format_report(stats: dict[int, IdStats], duration: float) -> str:
    lines = [f"{'ID':>8} {'Hz':>7} {'DLC':>3}  byte thay đổi (số giá trị khác nhau) — C = nghi là counter"]
    for arb in sorted(stats):
        s = stats[arb]
        hz = s.count / duration if duration > 0 else 0.0
        parts = []
        for i in range(s.dlc):
            n = len(s.values[i])
            if n <= 1:
                parts.append("  .  ")
                continue
            steps = max(1, s.count - 1)
            tag = "C" if s.counter_hits[i] / steps > 0.9 else " "
            parts.append(f"{i}:{n:>3}{tag}")
        lines.append(f"{arb:>8X} {hz:>7.1f} {s.dlc:>3}  {' '.join(parts)}")
    return "\n".join(lines)


def marker_candidates(frames: list[CanFrame], markers: list[tuple[float, str]]) -> list[str]:
    """Byte có giá trị CỐ ĐỊNH ở cửa sổ đầu tiên (baseline, ví dụ 'idle') nhưng THAY ĐỔI trong cửa sổ khác."""
    if len(markers) < 2:
        return ["Cần ít nhất 2 marker (ví dụ 'idle' rồi 'steer_sweep')."]
    windows = [(t, markers[i + 1][0] if i + 1 < len(markers) else float("inf"), label)
               for i, (t, label) in enumerate(markers)]
    per_window: list[dict[tuple[int, int], set[int]]] = [defaultdict(set) for _ in windows]
    for f in frames:
        for wi, (t0, t1, _) in enumerate(windows):
            if t0 <= f.ts < t1:
                for bi, b in enumerate(f.data):
                    per_window[wi][(f.arb_id, bi)].add(b)
                break
    base = per_window[0]
    out = []
    for wi in range(1, len(windows)):
        label = windows[wi][2]
        hits = sorted(
            (key, len(vals)) for key, vals in per_window[wi].items() if len(vals) > 2 and len(base.get(key, {0})) <= 1
        )
        out.append(f"[{label}] so với [{windows[0][2]}]: " + (
            ", ".join(f"ID {k[0]:03X} byte {k[1]} ({n} giá trị)" for k, n in hits[:30]) or "không có ứng viên"))
    return out


def export_id_csv(frames: list[CanFrame], arb_id: int, out: Path) -> int:
    rows = [f for f in frames if f.arb_id == arb_id]
    with out.open("w", encoding="utf-8", newline="") as fh:
        w = csv.writer(fh)
        w.writerow(["ts", *[f"b{i}" for i in range(8)], "u16_b0b1_be", "s16_b0b1_le"])
        for f in rows:
            d = f.data + bytes(8 - len(f.data))
            w.writerow([f"{f.ts:.6f}", *d, int.from_bytes(d[0:2], "big"), int.from_bytes(d[0:2], "little", signed=True)])
    return len(rows)


def run_analyze(path: Path, markers: Path | None = None, arb_id: str | None = None, csv_out: Path | None = None) -> str:
    frames = load_frames(path)
    if not frames:
        return f"{path}: không có frame hợp lệ"
    duration = frames[-1].ts - frames[0].ts
    parts = [f"{path.name}: {len(frames)} frame, {duration:.1f}s, {len({f.arb_id for f in frames})} ID",
             format_report(compute_stats(frames), duration)]
    if markers:
        parts.append("\n=== Ứng viên theo marker ===")
        parts.extend(marker_candidates(frames, load_markers(markers)))
    if arb_id and csv_out:
        n = export_id_csv(frames, int(arb_id, 16), csv_out)
        parts.append(f"\nĐã xuất {n} frame của ID {arb_id} -> {csv_out}")
    return "\n".join(parts)
