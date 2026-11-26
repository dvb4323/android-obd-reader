"""Phase 2 — hỗ trợ reverse-engineer từ file log candump (+ markers CSV). Chạy tốt trên Windows.

    python main.py analyze logs/20261122_101500_steer.log
    python main.py analyze logs/x.log --markers logs/x_markers.csv
    python main.py analyze logs/x.log --id 0C0 --csv steer_0C0.csv     # xuất từng byte để vẽ bằng Excel
    python main.py analyze logs/x.log --markers logs/x_markers.csv --rank   # xếp hạng ứng viên + gợi ý dòng SG_

Cho mỗi CAN ID: tần số, DLC, byte nào thay đổi, byte nào trông như counter. Nếu có markers
(ví dụ "idle", "steer_sweep", "brake"), liệt kê byte chỉ thay đổi trong một nhãn -> ứng viên tín hiệu.
Xe số tự động: ghi các đoạn nhãn gear_P / gear_R / gear_N / gear_D -> --rank tìm luôn trường cần số + `map:`.
"""

from __future__ import annotations

import bisect
import csv
import math
from collections import Counter, defaultdict
from itertools import combinations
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


def _windows(markers: list[tuple[float, str]]) -> list[tuple[float, float, str]]:
    return [(t, markers[i + 1][0] if i + 1 < len(markers) else float("inf"), label)
            for i, (t, label) in enumerate(markers)]


def _group_by_window(frames: list[CanFrame], windows: list[tuple[float, float, str]]) -> list[dict[int, list[bytes]]]:
    starts = [w[0] for w in windows]
    per: list[dict[int, list[bytes]]] = [defaultdict(list) for _ in windows]
    for f in frames:
        wi = bisect.bisect_right(starts, f.ts) - 1
        if wi >= 0 and f.ts < windows[wi][1]:
            per[wi][f.arb_id].append(f.data)
    return per


def _ints(datas: list[bytes], off: int, n: int, endian: str, signed: bool) -> list[int]:
    return [int.from_bytes(d[off : off + n], endian, signed=signed) for d in datas if len(d) >= off + n]  # type: ignore[arg-type]


def _analog_metrics(v: list[int]) -> tuple[float, float, int] | None:
    """(hệ số mượt 0..1, độ phân giải 0..1, khoảng) của 1 chuỗi; None nếu hằng số / quá ít mẫu / trông như counter.

    Mượt = 1 - 5 x (phân vị 95 của |bước| / khoảng). Tín hiệu vật lý lấy mẫu 50-100 Hz đi từng bước nhỏ; ghép SAI
    byte (sai endianness, byte cao của tín hiệu này + byte thấp của tín hiệu khác) tạo bậc thang nhảy >= 256 ->
    phân vị 95 lớn -> điểm thấp. Byte ngẫu nhiên/checksum: bước ~ khoảng -> điểm 0.
    """
    if len(v) < 5:
        return None
    rng = max(v) - min(v)
    if rng == 0:
        return None
    diffs = [b - a for a, b in zip(v, v[1:])]
    nz = [d for d in diffs if d]
    distinct = len(set(v))
    if nz and distinct <= 16 and sum(1 for d in nz if d == 1 or d <= -0.8 * rng) / len(nz) > 0.8:
        return None  # counter tăng dần (mod 16) — không phải tín hiệu
    steps = sorted(abs(d) for d in diffs)
    p95 = steps[min(len(steps) - 1, int(0.95 * len(steps)))]
    smooth = max(0.0, 1.0 - 5.0 * p95 / rng)
    resolution = min(1.0, math.log2(distinct) / 8)
    return smooth, resolution, rng


def _baseline_factor(base: list[int], rng: int) -> float:
    if not base:
        return 0.5  # ID không xuất hiện trong baseline: không kết luận được
    b_rng = max(base) - min(base)
    return 1.0 if b_rng <= 0.02 * rng else max(0.0, 1.0 - b_rng / rng)


def rank_candidates(frames: list[CanFrame], markers: list[tuple[float, str]], top: int = 5) -> list[str]:
    """Xếp hạng trường dữ liệu ỨNG VIÊN cho từng nhãn so với nhãn đầu tiên (baseline, ví dụ 'idle').

    * Analog (góc lái, ga, áp suất phanh): byte đơn và cặp 16-bit LE/BE (tự chọn có/không dấu) — điểm cao khi
      ĐỨNG YÊN trong baseline, thay đổi MƯỢT trong cửa sổ (bước nhỏ so với khoảng), nhiều giá trị khác nhau.
    * Bit (công tắc phanh, xi-nhan, dây an toàn): đổi trạng thái >= 2 lần trong cửa sổ, 0 lần trong baseline.
    Kèm gợi ý dòng `SG_` cho DBC. Đây là ỨNG VIÊN — luôn xác nhận lại bằng --id/--csv hoặc SavvyCAN.
    """
    if len(markers) < 2:
        return ["Cần ít nhất 2 marker (ví dụ 'idle' rồi 'steer_left_slow')."]
    windows = _windows(markers)
    per = _group_by_window(frames, windows)
    base_win = per[0]
    out: list[str] = []
    for wi in range(1, len(windows)):
        label = windows[wi][2]
        analog: list[tuple[float, str]] = []
        bits: list[tuple[float, str]] = []
        for arb, datas in per[wi].items():
            base = base_win.get(arb, [])
            dlc = max(len(d) for d in datas)
            for off in range(dlc):  # ---- byte đơn
                v = _ints(datas, off, 1, "big", False)
                m = _analog_metrics(v)
                if m:
                    smooth, res, rng = m
                    score = smooth * res * _baseline_factor(_ints(base, off, 1, "big", False), rng)
                    analog.append((score, f"ID {arb:03X} byte {off} (u8, {min(v)}..{max(v)}, {len(set(v))} giá trị)"
                                          f"  -> SG_ X : {off * 8}|8@1+"))
            varying = [len({d[i] for d in datas if len(d) > i}) > 1 for i in range(dlc)]
            for off in range(dlc - 1):  # ---- 16-bit (bỏ qua nếu 1 byte hằng số: đã có trong ứng viên byte đơn)
                if not (varying[off] and varying[off + 1]):
                    continue
                for endian, tag in (("little", "LE"), ("big", "BE")):
                    best = None
                    for signed in (False, True):
                        v = _ints(datas, off, 2, endian, signed)
                        m = _analog_metrics(v)
                        if m and (best is None or m[2] < best[1][2]):  # chọn cách đọc có khoảng nhỏ hơn
                            best = (signed, m, v)
                    if best is None:
                        continue
                    signed, (smooth, res, rng), v = best
                    score = smooth * res * _baseline_factor(
                        _ints(base, off, 2, endian, signed), rng)
                    start = off * 8 if endian == "little" else off * 8 + 7
                    analog.append((score, f"ID {arb:03X} byte {off}-{off + 1} {tag} {'có dấu' if signed else 'không dấu'}"
                                          f" ({min(v)}..{max(v)}, {len(set(v))} giá trị)"
                                          f"  -> SG_ X : {start}|16@{1 if endian == 'little' else 0}{'-' if signed else '+'}"))
            for off in range(dlc):  # ---- bit (chỉ ở byte dạng "cờ": ít giá trị; byte analog có bit thấp đổi liên tục)
                if len({d[off] for d in datas if len(d) > off}) > 16:
                    continue
                for b in range(8):
                    v = [(d[off] >> b) & 1 for d in datas if len(d) > off]
                    toggles = sum(1 for x, y in zip(v, v[1:]) if x != y)
                    if toggles < 2 or toggles > 0.3 * len(v):
                        continue
                    bv = [(d[off] >> b) & 1 for d in base if len(d) > off]
                    b_toggles = sum(1 for x, y in zip(bv, bv[1:]) if x != y)
                    if b_toggles:
                        continue
                    score = min(toggles, 4) / 4 * (1.0 if bv else 0.5)
                    bits.append((score, f"ID {arb:03X} byte {off} bit {b}: {toggles} lần đổi"
                                        f"  -> SG_ X : {off * 8 + b}|1@1+"))
        analog.sort(key=lambda x: -x[0])
        bits.sort(key=lambda x: -x[0])
        out.append(f"[{label}] so với [{windows[0][2]}]:")
        good = [(s, t) for s, t in analog if s >= 0.2][:top]
        out.extend(f"   analog {s:.2f}  {t}" for s, t in good)
        out.extend(f"   bit    {s:.2f}  {t}" for s, t in bits[:top])
        if not good and not bits:
            out.append("   (không có ứng viên — thao tác có được ghi đúng nhãn? ID có bị filter không?)")
    return out


def rank_gear_candidates(frames: list[CanFrame], markers: list[tuple[float, str]], top: int = 5) -> list[str]:
    """Xe số tự động: tìm trường CẦN SỐ từ các đoạn có nhãn gear_P, gear_R, gear_N, gear_D (có thể lặp lại).

    Cần số là tín hiệu LIỆT KÊ (mỗi vị trí một giá trị, đứng yên trong cả đoạn) nên không bắt được bằng tiêu chí
    analog/bit của rank_candidates. Một trường bit (trong 1 byte) là ứng viên khi:
      * trong mỗi đoạn, giá trị ỔN ĐỊNH (>= 80% frame cùng một giá trị — cho phép frame chuyển tiếp ở biên),
      * hai đoạn cùng nhãn -> cùng giá trị; hai nhãn khác nhau -> khác giá trị.
    Trường = dải bit liên tục bao các bit thật sự đổi giữa các nhãn -> gợi ý `SG_` và `map:` dùng ngay cho config.
    """
    windows = _windows(markers)
    gear_w = [(i, w[2][5:].upper()) for i, w in enumerate(windows) if w[2].lower().startswith("gear_")]
    labels = list(dict.fromkeys(g for _, g in gear_w))
    if len(labels) < 2:
        return ["   (cần >= 2 nhãn cần số khác nhau, ví dụ gear_P, gear_R, gear_N, gear_D)"]
    per = _group_by_window(frames, windows)
    ids = set().union(*(per[i].keys() for i, _ in gear_w))
    cands: list[tuple[float, int, int, int, int, dict[str, int]]] = []
    for arb in ids:
        if any(not per[i].get(arb) for i, _ in gear_w):
            continue  # ID phải có mặt ở MỌI đoạn
        dlc = min(max(len(d) for d in per[i][arb]) for i, _ in gear_w)
        for off in range(dlc):
            seqs = [(g, [d[off] for d in per[i][arb] if len(d) > off]) for i, g in gear_w]
            modes = [Counter(v).most_common(1)[0][0] for _, v in seqs]
            varying = 0
            for a, b in combinations(modes, 2):
                varying |= a ^ b
            if not varying:
                continue
            lo = (varying & -varying).bit_length() - 1
            width = varying.bit_length() - lo
            mask = (1 << width) - 1
            mapping: dict[str, int] = {}
            purity = 1.0
            ok = True
            for g, vals in seqs:
                val, n = Counter((v >> lo) & mask for v in vals).most_common(1)[0]
                purity = min(purity, n / len(vals))
                if mapping.setdefault(g, val) != val:  # cùng nhãn phải cùng giá trị
                    ok = False
            if ok and purity >= 0.8 and len(set(mapping.values())) == len(mapping):
                cands.append((purity * (1.0 if width <= 4 else 0.7), arb, off, lo, width, mapping))
    cands.sort(key=lambda c: (-c[0], c[4], c[1], c[2]))
    out = []
    for score, arb, off, lo, width, mapping in cands[:top]:
        pairs = " ".join(f"{g}={mapping[g]}" for g in labels)
        cfg_map = ", ".join(f'{mapping[g]}: "{g}"' for g in labels)
        out.append(f"   {score:.2f}  ID {arb:03X} byte {off} bit {lo}-{lo + width - 1}: {pairs}"
                   f"  -> SG_ GEAR : {off * 8 + lo}|{width}@1+   gear: {{ ..., map: {{ {cfg_map} }} }}")
    return out or ["   (không có ứng viên — đã ghi đủ các đoạn gear_*? xe có đưa cần số lên bus OBD không? thử UDS 0x22)"]


def export_id_csv(frames: list[CanFrame], arb_id: int, out: Path) -> int:
    rows = [f for f in frames if f.arb_id == arb_id]
    with out.open("w", encoding="utf-8", newline="") as fh:
        w = csv.writer(fh)
        w.writerow(["ts", *[f"b{i}" for i in range(8)], "u16_b0b1_be", "s16_b0b1_le"])
        for f in rows:
            d = f.data + bytes(8 - len(f.data))
            w.writerow([f"{f.ts:.6f}", *d, int.from_bytes(d[0:2], "big"), int.from_bytes(d[0:2], "little", signed=True)])
    return len(rows)


def run_analyze(path: Path, markers: Path | None = None, arb_id: str | None = None, csv_out: Path | None = None,
                rank: bool = False, top: int = 5) -> str:
    frames = load_frames(path)
    if not frames:
        return f"{path}: không có frame hợp lệ (cần định dạng candump -l hoặc candump -ta)"
    duration = frames[-1].ts - frames[0].ts
    parts = [f"{path.name}: {len(frames)} frame, {duration:.1f}s, {len({f.arb_id for f in frames})} ID",
             format_report(compute_stats(frames), duration)]
    if markers:
        marks = load_markers(markers)
        parts.append("\n=== Ứng viên theo marker ===")
        parts.extend(marker_candidates(frames, marks))
        if rank:
            parts.append("\n=== Xếp hạng ứng viên (--rank) ===")
            parts.extend(rank_candidates(frames, marks, top))
            if any(label.lower().startswith("gear_") for _, label in marks):
                parts.append("\n=== Cần số xe số tự động (nhãn gear_*) ===")
                parts.extend(rank_gear_candidates(frames, marks, top))
    if arb_id and csv_out:
        n = export_id_csv(frames, int(arb_id, 16), csv_out)
        parts.append(f"\nĐã xuất {n} frame của ID {arb_id} -> {csv_out}")
    return "\n".join(parts)
