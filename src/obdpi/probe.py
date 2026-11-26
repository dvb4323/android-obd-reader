"""Phase 0 — Go/No-go trên xe thật. Chạy được NGAY trên laptop Windows (COM port Bluetooth của Vgate).

    python main.py probe --serial COM5
    python main.py probe --rfcomm AA:BB:CC:DD:EE:FF        (trên Pi)

Trả lời 3 câu hỏi quyết định kiến trúc:
  1. Adapter là gì (ELM version, có lệnh STN không), xe dùng protocol nào?
  2. Xe hỗ trợ PID nào (đặc biệt bàn đạp ga 0x49/0x5A, cần số 0xA4)?
  3. Nghe thụ động (ATMA) có thấy CAN broadcast không? -> Path A (sniff) hay Path B (UDS) / C (đấu dây).

Chỉ gửi lệnh AT và request ĐỌC (01, 03, 09). Không xoá DTC, không ghi gì vào xe.
"""

from __future__ import annotations

import datetime as dt
import json
import logging
import time
from collections import defaultdict
from pathlib import Path
from typing import Any

from .config import LinkConfig
from .elm.link import make_link
from .elm.protocol import Elm327, ElmError, parse_monitor_line
from .obd.dtc import DtcDatabase
from .obd.pids import INTERESTING_PIDS, PIDS, decode_pid_response
from .obd.vin import decode_vin

log = logging.getLogger(__name__)

DIAG_IDS = set(range(0x7E0, 0x7F0)) | {0x7DF}


def run_probe(link_cfg: LinkConfig, out_dir: Path, monitor_s: float = 10.0, protocol: str = "0") -> dict[str, Any]:
    out_dir.mkdir(parents=True, exist_ok=True)
    stamp = dt.datetime.now().strftime("%Y%m%d_%H%M%S")
    report: dict[str, Any] = {"started": dt.datetime.now().isoformat(timespec="seconds")}
    link = make_link(link_cfg)
    report["link"] = link.describe()
    print(f"[1/5] Kết nối {link.describe()} ...")
    link.open()
    elm = Elm327(link)
    try:
        report["adapter"] = elm.initialize(protocol=protocol)
        report["st_commands"] = elm.st_supported
        print(f"      Adapter: {report['adapter'].get('elm')} | {report['adapter'].get('device', '')} | "
              f"điện áp {report['adapter'].get('voltage', '?')} | STN: {elm.st_supported}")

        print("[2/5] Dò protocol (0100) ...")
        report["protocol_num"] = elm.ensure_protocol()
        report["protocol"] = elm.info.get("protocol")
        print(f"      Protocol: {report['protocol']} (ATDPN={report['protocol_num']})")

        print("[3/5] PID hỗ trợ + đọc thử ...")
        supported = elm.read_supported_pids()
        report["supported_pids"] = [f"{p:02X}" for p in sorted(supported)]
        report["interesting_pids"] = {f"{p:02X} {name}": (p in supported) for p, name in INTERESTING_PIDS.items()}
        readings: dict[str, Any] = {}
        for pid in sorted(PIDS):
            if pid not in supported:
                continue
            try:
                resp = elm.query(f"01{pid:02X}")
                payload = next(iter(resp.values()))
                readings[PIDS[pid].signal] = decode_pid_response(pid, payload)
            except (ElmError, ValueError) as exc:
                readings[PIDS[pid].signal] = f"lỗi: {exc}"
        if 0xA4 in supported:
            try:
                readings["pid_A4_raw"] = next(iter(elm.query("01A4").values())).hex()
            except ElmError as exc:
                readings["pid_A4_raw"] = f"lỗi: {exc}"
        report["readings"] = readings
        for k, v in report["interesting_pids"].items():
            print(f"      {'✔' if v else '✘'} PID {k}")
        print(f"      Giá trị: {readings}")

        print("[4/5] VIN + DTC ...")
        vin = elm.read_vin()
        report["vin"] = vin
        report["vin_decoded"] = decode_vin(vin) if vin else None
        db = DtcDatabase()
        report["dtcs"] = [db.describe(c).to_dict() for c in elm.read_dtcs()]
        print(f"      VIN: {vin} | DTC: {[d['code'] for d in report['dtcs']] or 'không có'}")

        print(f"[5/5] Nghe thụ động CAN (ATMA, không lọc) {monitor_s:.0f}s — HÃY NỔ MÁY và đánh lái/đạp phanh nhẹ ...")
        report["monitor"] = _monitor_test(elm, monitor_s, out_dir / f"probe_{stamp}.log") if elm.is_can else {
            "skipped": "protocol không phải CAN"}
    finally:
        elm.close()

    report["verdict"] = _verdict(report)
    json_path = out_dir / f"probe_{stamp}.json"
    json_path.write_text(json.dumps(report, indent=2, ensure_ascii=False), encoding="utf-8")
    report["report_file"] = str(json_path)
    print("\n=== KẾT LUẬN ===")
    print(f"{report['verdict']['code']}: {report['verdict']['message']}")
    print(f"Báo cáo: {json_path}")
    return report


def _monitor_test(elm: Elm327, seconds: float, log_path: Path) -> dict[str, Any]:
    counts: dict[int, int] = defaultdict(int)
    dlcs: dict[int, int] = {}
    stats = {"frames": 0, "buffer_full": 0, "errors": 0, "restarts": 0}
    with log_path.open("w", encoding="ascii", newline="\n") as fh:

        def handle(lines: list[str]) -> None:
            ts = time.time()
            for line in lines:
                f = parse_monitor_line(line, ts, elm.id_len)
                if f is not None:
                    stats["frames"] += 1
                    counts[f.arb_id] += 1
                    dlcs[f.arb_id] = len(f.data)
                    fh.write(f.to_candump() + "\n")
                elif "BUFFER FULL" in line.upper():
                    stats["buffer_full"] += 1
                elif "ERROR" in line.upper():
                    stats["errors"] += 1

        elm.start_monitor(None)
        end = time.monotonic() + seconds
        while time.monotonic() < end:
            lines, prompt = elm.read_monitor(0.05)
            handle(lines)
            if prompt:
                stats["restarts"] += 1
                elm.restart_monitor()
        handle(elm.stop_monitor())
    ids = sorted(counts)
    broadcast = [i for i in ids if i not in DIAG_IDS]
    return {
        **stats,
        "fps": round(stats["frames"] / seconds, 1),
        "unique_ids": len(ids),
        "broadcast_ids": len(broadcast),
        "ids": [{"id": f"{i:03X}", "hz": round(counts[i] / seconds, 1), "dlc": dlcs[i]} for i in ids],
        "log_file": str(log_path),
    }


def _verdict(report: dict[str, Any]) -> dict[str, str]:
    mon = report.get("monitor", {})
    if "skipped" in mon:
        return {"code": "NOT_CAN", "message": "Xe không dùng CAN ở cổng OBD -> chỉ poll PID được (Path B rút gọn)."}
    n, frames = mon.get("broadcast_ids", 0), mon.get("frames", 0)
    if n >= 5:
        note = (" Adapter bị BUFFER FULL khi không lọc — bình thường; khi chạy thật obdpi sẽ lọc theo ID trong DBC."
                if mon.get("buffer_full") else "")
        return {"code": "BROADCAST_VISIBLE",
                "message": f"Thấy {n} CAN ID broadcast ({mon.get('fps')} frame/s). Đi Path A: ghi log có nhãn rồi "
                           f"reverse-engineer vô-lăng/ga/phanh/số (docs/REVERSE_ENGINEERING.md).{note}"}
    if frames == 0:
        return {"code": "NO_BROADCAST",
                "message": "Không thấy frame nào khi nghe thụ động -> khả năng cao xe có gateway chặn cổng OBD. "
                           "Đi Path B (UDS 0x22 qua mode poll) hoặc Path C (CAN HAT/USB-CAN đấu sau gateway)."}
    return {"code": "PARTIAL",
            "message": f"Chỉ thấy {n} ID broadcast — có thể gateway chỉ cho qua một phần. Kiểm tra lại khi nổ máy, "
                       f"thử đánh lái/đạp phanh trong lúc probe; cân nhắc Path B/C."}
