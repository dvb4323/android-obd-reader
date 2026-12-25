"""Dòng lệnh của obdpi. Điểm vào: python main.py <lệnh>  (tương đương: python -m obdpi <lệnh>)

  run      chạy gateway theo file config (service chính trên Pi)
  mock     chạy xe giả lập + WebSocket (cho teammate dev UI trên Windows)
  probe    Phase 0: kiểm tra adapter + xe (Path A/B/C)
  udsscan  dò DID UDS (BMW: gateway chặn, phải hỏi từng ECU) — tìm ECU, quét DID, chụp theo trạng thái, so sánh
  vehicles thư viện hồ sơ xe (vehicles/*.yaml): liệt kê, thử tự nhận theo VIN, kiểm tra
  record   ghi log CAN có nhãn để reverse-engineer (gõ nhãn + Enter để đánh dấu)
  replay   phát lại file log qua đúng pipeline + WebSocket
  analyze  phân tích file log (byte nào thay đổi, counter, ứng viên theo marker, --rank)
  bench    đo năng lực xử lý của pipeline (frame/s) — chạy trên Pi4 để lấy số liệu
  soak     chạy lâu như một UI, đo tần số/khoảng trống/độ trễ/interlock — kiểm thử độ ổn định
"""

from __future__ import annotations

import argparse
import asyncio
import json
import logging
import sys
import threading
from pathlib import Path

from . import CONTRACT_VERSION, __version__
from .config import AppConfig, ConfigError, LinkConfig, load_config

REPO_ROOT = Path(__file__).resolve().parents[2]
VEHICLES_DIR = REPO_ROOT / "vehicles"
DID_PRESET_NAMES = ("nhanh", "chuan", "day_du")  # khớp uds_scan.DID_PRESETS (không import sớm để CLI khởi động nhanh)

EXAMPLES = """\
ví dụ:
  %(prog)s mock                                   xe giả lập, không cần xe (teammate dev UI)
  %(prog)s run -c config/vgate_icar_pro_2s.yaml   chạy với xe thật qua Vgate (service trên Pi)
  %(prog)s run -c config/vgate_icar_pro_2s.yaml --vehicle auto    tự chọn hồ sơ xe (VIN + vân tay)
  %(prog)s vehicles --vin WBAXXXXXXXXXXXXXX       xem VIN này khớp hồ sơ xe nào
  %(prog)s probe --serial COM5                    Phase 0 trên Windows (Pi: --rfcomm <MAC>)
  %(prog)s udsscan --serial COM5                  dò DID trên BMW (gear, phanh, phanh tay, góc lái...)
  %(prog)s udsscan --analyze logs/uds_x.json      phân tích file phiên dò (kéo từ Pi về bằng adb pull)
  %(prog)s udsscan --serial COM5 --scheme toyota  dò dữ liệu chẩn đoán Toyota (21xx / 22xxxx)
  %(prog)s btsnoop logs/btsnoop_hci.log --yaml    xem app khác (Car Scanner) hỏi xe những gì
  %(prog)s <lệnh> -h                              xem tham số của từng lệnh
"""


def _setup_logging(level: str) -> None:
    logging.basicConfig(level=getattr(logging, level.upper(), logging.INFO),
                        format="%(asctime)s %(levelname)-7s %(name)s: %(message)s", datefmt="%H:%M:%S")


def _default_config(name: str) -> Path:
    return REPO_ROOT / "config" / name


def _apply_port(cfg: AppConfig, port: int | None) -> None:
    if port is not None:  # `--port 0` = cổng trống bất kỳ, phải được tôn trọng (không phải "không truyền")
        cfg.publisher.port = port


def _run_app(cfg: AppConfig, stdin_markers: bool = False) -> None:
    from .app import App

    app = App(cfg)

    async def main() -> None:
        if stdin_markers:
            loop = asyncio.get_running_loop()

            def reader() -> None:
                print(">>> Gõ nhãn rồi Enter để đánh dấu (ví dụ: idle, steer_sweep, brake, accel, gear_PRND). "
                      "Ctrl+C để dừng.")
                for line in sys.stdin:
                    label = line.strip() or "mark"
                    loop.call_soon_threadsafe(lambda lbl=label: app.handle_command({"cmd": "mark", "label": lbl}))

            threading.Thread(target=reader, daemon=True).start()
        await app.run()

    try:
        asyncio.run(main())
    except KeyboardInterrupt:
        pass
    if app.exit_code:
        raise SystemExit(app.exit_code)


def _load(path: str | Path, args: argparse.Namespace) -> AppConfig:
    """Hồ sơ adapter + hồ sơ xe theo --vehicle: id trong vehicles/, đường dẫn .yaml, 'auto' (VIN + vân tay) hoặc
    'generic'."""
    from .vehicles import AUTO, VehicleLibrary, identify

    choice = getattr(args, "vehicle", None)
    lib = VehicleLibrary(getattr(args, "vehicles_dir", None) or VEHICLES_DIR)
    if choice == AUTO:
        base = load_config(path)
        print("Đang đọc VIN + vân tay để chọn hồ sơ xe...")
        vin, probes = identify(base, lib)
        prof = lib.match(vin, probes)
        fp = f" · vân tay {len(probes)} câu có kết quả" if probes else ""
        print(f"VIN {vin or '?'}{fp} -> "
              + (f"hồ sơ xe {prof.id} ({prof.name})" if prof else "không khớp hồ sơ nào: OBD chung"))
        return load_config(path, prof.path) if prof else base
    return load_config(path, lib.resolve(choice))


def cmd_run(args: argparse.Namespace) -> None:
    cfg = _load(args.config, args)
    _setup_logging(args.log_level or cfg.logging.level)
    _apply_port(cfg, args.port)
    _run_app(cfg)


def cmd_mock(args: argparse.Namespace) -> None:
    cfg = load_config(args.config or _default_config("mock.yaml"))
    _setup_logging(args.log_level or cfg.logging.level)
    _apply_port(cfg, args.port)
    if args.scenario:
        cfg.transport.simulator.scenario = args.scenario
    _run_app(cfg)


def cmd_record(args: argparse.Namespace) -> None:
    cfg = load_config(args.config or _default_config("re_capture.yaml"))
    _setup_logging(args.log_level or cfg.logging.level)
    cfg.logging.candump = True
    cfg.logging.label = args.label or cfg.logging.label
    _run_app(cfg, stdin_markers=True)


def cmd_replay(args: argparse.Namespace) -> None:
    cfg = _load(args.config, args) if args.config else load_config(_default_config("mock.yaml"))
    _setup_logging(args.log_level or cfg.logging.level)
    cfg.transport.type = "replay"
    cfg.transport.replay.path = str(Path(args.file).resolve())
    cfg.transport.replay.speed = args.speed
    cfg.transport.replay.loop = not args.once
    _apply_port(cfg, args.port)
    _run_app(cfg)


def _link_from_args(args: argparse.Namespace) -> LinkConfig:
    if args.serial:
        return LinkConfig(type="serial", port=args.serial, baudrate=args.baudrate)
    if args.rfcomm:
        return LinkConfig(type="rfcomm", mac=args.rfcomm, channel=args.channel)
    if args.tcp:
        host, _, port = args.tcp.partition(":")
        return LinkConfig(type="tcp", host=host, tcp_port=int(port or 35000))
    raise SystemExit("Cần --serial COMx | --rfcomm MAC | --tcp host:port")


def _add_vehicle_args(s: argparse.ArgumentParser, auto: bool = True) -> None:
    s.add_argument("--vehicle", help="hồ sơ xe: id trong vehicles/ (xem lệnh `vehicles`), đường dẫn .yaml, "
                                     + ("'auto' = theo VIN, " if auto else "") + "'generic' = chỉ PID chuẩn")
    s.add_argument("--vehicles-dir", default=str(VEHICLES_DIR), help=argparse.SUPPRESS)


def _add_link_args(s: argparse.ArgumentParser) -> None:
    s.add_argument("--serial", help="COM5 (Windows) hoặc /dev/rfcomm0")
    s.add_argument("--baudrate", type=int, default=38400)
    s.add_argument("--rfcomm", help="MAC adapter (Linux/Pi)")
    s.add_argument("--channel", default=1, help="kênh RFCOMM hoặc 'auto'")
    s.add_argument("--tcp", help="host:port (ELM327-emulator / adapter WiFi)")


def cmd_probe(args: argparse.Namespace) -> None:
    from .probe import run_probe

    _setup_logging(args.log_level or "WARNING")
    run_probe(_link_from_args(args), Path(args.out), args.monitor_seconds, args.protocol)


def _save_vehicle(session_path: Path, name: str, vehicles_dir: Path) -> Path:
    from . import uds_scan
    from .vehicles import slugify, unique_path

    session = uds_scan.UdsSession.load(session_path)
    results = uds_scan.analyze_snapshots(session.snapshots, scheme=session.sch)
    if not any(results.values()):
        raise SystemExit("Chưa tìm được tín hiệu nào -> chưa lưu hồ sơ xe. Chụp thêm trạng thái (mỗi trạng thái 2 lần) rồi thử lại.")
    text = uds_scan.render_vehicle_profile(session, results, name)
    vehicles_dir.mkdir(parents=True, exist_ok=True)
    out = unique_path(vehicles_dir, slugify(name))
    out.write_text(text, encoding="utf-8")
    try:
        load_config(_default_config("vgate_icar_pro_2s.yaml"), out)  # ghép thử với hồ sơ adapter thật
    except ConfigError as exc:
        out.unlink()
        raise SystemExit(f"Hồ sơ xe tạo ra không hợp lệ (đã xoá): {exc}") from None
    print(f"Đã lưu hồ sơ xe: {out}\n  Chạy: python main.py run -c config/vgate_icar_pro_2s.yaml --vehicle {out.stem}")
    return out


def cmd_udsscan(args: argparse.Namespace) -> None:
    from . import uds_scan

    _setup_logging(args.log_level or "WARNING")
    if args.analyze:
        path = Path(args.analyze)
        uds_scan.write_report(uds_scan.UdsSession.load(path), path)
        if args.save_vehicle:
            _save_vehicle(path, args.save_vehicle, Path(args.vehicles_dir))
        return
    try:
        # --resume: scheme theo file phiên; không thì theo --scheme
        name = uds_scan.UdsSession.load(Path(args.resume)).scheme if args.resume else args.scheme
        if name == uds_scan.AUTO_SCHEME and (args.ecus or args.ranges):
            raise ValueError("--ecus / --ranges phụ thuộc hãng: chọn --scheme bmw | toyota")
        sc = None if name == uds_scan.AUTO_SCHEME else uds_scan.get_scheme(name)
        ecus = [sc.parse_ecu(x) for x in args.ecus.replace(",", " ").split()] if sc and args.ecus else None
        ranges = sc.presets[args.preset] if sc and args.preset else None
        if sc and args.ranges:
            ranges = sc.parse_ranges(args.ranges)
    except (ValueError, OSError) as exc:
        raise SystemExit(f"Tham số không hợp lệ: {exc}") from None
    path = uds_scan.run_uds_scan(_link_from_args(args), Path(args.out), ecus=ecus, ranges=ranges,
                                 resume=Path(args.resume) if args.resume else None, skip_scan=args.skip_scan,
                                 timeout_ms=args.timeout_ms, scheme=name, preset=args.preset)
    if args.save_vehicle:
        _save_vehicle(path, args.save_vehicle, Path(args.vehicles_dir))


def cmd_vehicles(args: argparse.Namespace) -> None:
    from .vehicles import VehicleLibrary, match_score

    lib = VehicleLibrary(args.vehicles_dir)
    profiles = lib.profiles()
    print(f"Hồ sơ xe trong {lib.dir} ({len(profiles)}):")
    for prof in profiles:
        print("  " + prof.describe())
    if args.vin:
        vin = args.vin.strip().upper()
        best = lib.match(vin)
        print(f"\nVIN {vin}:")
        for prof in profiles:
            if prof.vehicle is not None and match_score(prof.vehicle, vin):
                print(f"  khớp {prof.id} (điểm {match_score(prof.vehicle, vin)})")
        print(f"  => chọn: {best.id + ' (' + best.name + ')' if best else 'không có — dùng OBD chung'}")
    if args.check:
        base = args.config or _default_config("vgate_icar_pro_2s.yaml")
        bad = {k: v for k, v in lib.check(base).items() if v}
        print(f"\nGhép thử với {Path(base).name}: " + ("tất cả hợp lệ" if not bad else f"{len(bad)} hồ sơ lỗi"))
        for k, v in bad.items():
            print(f"  {k}: {v}")
        if bad:
            raise SystemExit(1)


def cmd_btsnoop(args: argparse.Namespace) -> None:
    from .btsnoop import BtsnoopError, analyze_file

    try:
        text = analyze_file(Path(args.file), transcript=args.transcript, with_yaml=args.yaml)
    except (OSError, BtsnoopError) as exc:
        raise SystemExit(str(exc)) from None
    if args.out:
        Path(args.out).write_text(text + "\n", encoding="utf-8")
        print(f"Đã ghi {args.out}")
    else:
        print(text)


def cmd_analyze(args: argparse.Namespace) -> None:
    from .analyze import run_analyze

    if args.rank and not args.markers:
        raise SystemExit("--rank cần --markers <file>_markers.csv")
    print(run_analyze(Path(args.file), Path(args.markers) if args.markers else None, args.id,
                      Path(args.csv) if args.csv else None, rank=args.rank, top=args.top))


def cmd_bench(args: argparse.Namespace) -> None:
    from .perf import run_bench

    cfg = load_config(args.config or _default_config("mock.yaml"))
    logging.disable(logging.WARNING)
    print(f"bench: {args.frames} frame qua decoder + state + JSON ...")
    res = run_bench(cfg, args.frames)
    for k, v in res.items():
        print(f"  {k:22s} {v}")
    print(f"=> Pipeline xử lý ~{res['frames_per_s']} frame/s, gấp {res['headroom_vs_3000fps']}x tải bus 500k "
          "nghe toàn bộ (~3000 frame/s).")


def cmd_soak(args: argparse.Namespace) -> None:
    from .perf import run_soak

    print(f"soak: {args.url} trong {args.minutes} phút (Ctrl+C để dừng sớm) ...")
    res = run_soak(args.url, args.minutes, Path(args.out) if args.out else None, args.gap_ms)
    print(json.dumps(res, indent=2, ensure_ascii=False))


def build_parser(prog: str = "obdpi") -> argparse.ArgumentParser:
    p = argparse.ArgumentParser(prog=prog, description=__doc__, epilog=EXAMPLES,
                                formatter_class=argparse.RawDescriptionHelpFormatter)
    p.add_argument("--version", action="version", version=f"obdpi {__version__} (contract v{CONTRACT_VERSION})")
    p.add_argument("--log-level", default=None, help="DEBUG | INFO | WARNING")
    # Cho phép đặt --log-level cả SAU tên lệnh (`main.py mock --log-level DEBUG`) — SUPPRESS để không ghi đè
    # giá trị đã đặt trước tên lệnh.
    common = argparse.ArgumentParser(add_help=False)
    common.add_argument("--log-level", default=argparse.SUPPRESS, help="DEBUG | INFO | WARNING")
    sub = p.add_subparsers(dest="command", required=True)
    _add = sub.add_parser
    sub.add_parser = lambda *a, **kw: _add(*a, parents=[common], **kw)  # type: ignore[method-assign]

    s = sub.add_parser("run", help="chạy gateway theo config")
    s.add_argument("-c", "--config", required=True, help="hồ sơ adapter (config/*.yaml)")
    _add_vehicle_args(s)
    s.add_argument("--port", type=int, help="ghi đè publisher.port")
    s.set_defaults(func=cmd_run)

    s = sub.add_parser("mock", help="xe giả lập cho teammate (mặc định config/mock.yaml)")
    s.add_argument("-c", "--config")
    s.add_argument("--port", type=int)
    s.add_argument("--scenario", choices=["demo", "idle"])
    s.set_defaults(func=cmd_mock)

    s = sub.add_parser("probe", help="Phase 0: kiểm tra adapter + xe")
    _add_link_args(s)
    s.add_argument("--protocol", default="0", help="ATSP (0=auto, 6=CAN 11bit 500k)")
    s.add_argument("--monitor-seconds", type=float, default=10.0)
    s.add_argument("--out", default="logs")
    s.set_defaults(func=cmd_probe)

    s = sub.add_parser("udsscan", help="dò dữ liệu chẩn đoán (BMW: DID 0x22 · Toyota: 21xx/22xxxx): tìm ECU, quét, "
                                       "chụp, so sánh")
    _add_link_args(s)
    s.add_argument("--scheme", choices=["auto", "bmw", "toyota"], default="auto",
                   help="hãng: auto (theo VIN, mặc định) | bmw (6F1 + địa chỉ ECU) | "
                        "toyota (7E0/7E1/7B0/7C0... + thân xe 750+xx)")
    s.add_argument("--ecus", help="ECU cần quét: BMW '18 29 30 60' · Toyota '7E1 7C0 750+40' "
                                  "(mặc định: ECU ưu tiên tìm thấy)")
    s.add_argument("--preset", choices=sorted(DID_PRESET_NAMES), help="dải quét: nhanh | chuan (mặc định) | day_du")
    s.add_argument("--ranges", help="dải tuỳ chọn (ghi đè --preset): BMW 'D000-DFFF,4000-40FF' · Toyota "
                                    "'2101-21FF,220100-2201FF'")
    s.add_argument("--resume", help="tiếp tục file phiên uds_*.json (bỏ qua dải đã quét)")
    s.add_argument("--skip-scan", action="store_true", help="không quét DID nữa, chụp + phân tích luôn (dùng với --resume)")
    s.add_argument("--analyze", help="chỉ phân tích file phiên uds_*.json (không cần xe)")
    s.add_argument("--timeout-ms", type=int, default=150, help="ATST: chờ ECU trả lời (ms)")
    s.add_argument("--out", default="logs")
    s.add_argument("--save-vehicle", metavar="TÊN", help="lưu kết quả thành hồ sơ xe vehicles/<tên>.yaml")
    s.add_argument("--vehicles-dir", default=str(VEHICLES_DIR), help=argparse.SUPPRESS)
    s.set_defaults(func=cmd_udsscan)

    s = sub.add_parser("vehicles", help="thư viện hồ sơ xe: liệt kê, thử tự nhận theo VIN, kiểm tra")
    s.add_argument("--vin", help="VIN 17 ký tự: xem khớp hồ sơ nào")
    s.add_argument("--check", action="store_true", help="ghép thử mọi hồ sơ xe với hồ sơ adapter (-c)")
    s.add_argument("-c", "--config", help="hồ sơ adapter để --check (mặc định config/vgate_icar_pro_2s.yaml)")
    s.add_argument("--vehicles-dir", default=str(VEHICLES_DIR), help=argparse.SUPPRESS)
    s.set_defaults(func=cmd_vehicles)

    s = sub.add_parser("record", help="ghi log CAN có nhãn (mặc định config/re_capture.yaml)")
    s.add_argument("-c", "--config")
    s.add_argument("--label", default="")
    s.set_defaults(func=cmd_record)

    s = sub.add_parser("replay", help="phát lại file log candump")
    s.add_argument("file")
    s.add_argument("-c", "--config", help="config chứa decoder (mặc định config/mock.yaml)")
    _add_vehicle_args(s, auto=False)
    s.add_argument("--speed", type=float, default=1.0)
    s.add_argument("--once", action="store_true")
    s.add_argument("--port", type=int)
    s.set_defaults(func=cmd_replay)

    s = sub.add_parser("analyze", help="phân tích file log candump")
    s.add_argument("file")
    s.add_argument("--markers")
    s.add_argument("--id", help="CAN ID hex để xuất CSV")
    s.add_argument("--csv", help="đường dẫn CSV xuất ra (dùng với --id)")
    s.add_argument("--rank", action="store_true", help="xếp hạng trường ứng viên theo marker + gợi ý dòng SG_")
    s.add_argument("--top", type=int, default=5, help="số ứng viên mỗi nhãn (với --rank)")
    s.set_defaults(func=cmd_analyze)

    s = sub.add_parser("btsnoop", help="đọc Bluetooth HCI snoop log: lệnh ELM app khác gửi + byte đổi theo thao tác")
    s.add_argument("file", help="btsnoop_hci.log (lấy từ adb bugreport)")
    s.add_argument("--transcript", action="store_true", help="in toàn bộ lệnh/phản hồi theo thời gian")
    s.add_argument("--yaml", action="store_true", help="in khung dòng poll cho các byte có đổi")
    s.add_argument("--out", help="ghi báo cáo ra file thay vì in ra màn hình")
    s.set_defaults(func=cmd_btsnoop)

    s = sub.add_parser("bench", help="đo năng lực xử lý pipeline (không cần xe)")
    s.add_argument("-c", "--config", help="config có decoder (mặc định config/mock.yaml)")
    s.add_argument("--frames", type=int, default=200_000)
    s.set_defaults(func=cmd_bench)

    s = sub.add_parser("soak", help="kiểm thử độ ổn định: chạy như UI, đo tần số/khoảng trống/interlock")
    s.add_argument("--url", default="ws://127.0.0.1:8765")
    s.add_argument("--minutes", type=float, default=60.0)
    s.add_argument("--out", default="logs", help="thư mục lưu báo cáo JSON ('' = không lưu)")
    s.add_argument("--gap-ms", type=float, default=100.0, help="ngưỡng đếm khoảng trống bất thường")
    s.set_defaults(func=cmd_soak)
    return p


def main(argv: list[str] | None = None, prog: str = "obdpi") -> None:
    for stream in (sys.stdout, sys.stderr):
        try:
            stream.reconfigure(encoding="utf-8", errors="replace")  # type: ignore[union-attr]
        except (AttributeError, ValueError):
            pass
    parser = build_parser(prog)
    argv = sys.argv[1:] if argv is None else argv
    if not argv:  # gõ không kèm lệnh -> in hướng dẫn thay vì báo lỗi
        parser.print_help()
        return
    args = parser.parse_args(argv)
    try:
        args.func(args)
    except ConfigError as exc:
        raise SystemExit(f"Lỗi config: {exc}") from None


if __name__ == "__main__":
    main()
