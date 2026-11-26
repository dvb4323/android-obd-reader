"""Dòng lệnh của obdpi. Điểm vào: python main.py <lệnh>  (tương đương: python -m obdpi <lệnh>)

  run      chạy gateway theo file config (service chính trên Pi)
  mock     chạy xe giả lập + WebSocket (cho teammate dev UI trên Windows)
  probe    Phase 0: kiểm tra adapter + xe (Path A/B/C)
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

EXAMPLES = """\
ví dụ:
  %(prog)s mock                                   xe giả lập, không cần xe (teammate dev UI)
  %(prog)s run -c config/vgate_icar_pro_2s.yaml   chạy với xe thật qua Vgate (service trên Pi)
  %(prog)s probe --serial COM5                    Phase 0 trên Windows (Pi: --rfcomm <MAC>)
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


def cmd_run(args: argparse.Namespace) -> None:
    cfg = load_config(args.config)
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
    cfg = load_config(args.config) if args.config else load_config(_default_config("mock.yaml"))
    _setup_logging(args.log_level or cfg.logging.level)
    cfg.transport.type = "replay"
    cfg.transport.replay.path = str(Path(args.file).resolve())
    cfg.transport.replay.speed = args.speed
    cfg.transport.replay.loop = not args.once
    _apply_port(cfg, args.port)
    _run_app(cfg)


def cmd_probe(args: argparse.Namespace) -> None:
    from .probe import run_probe

    _setup_logging(args.log_level or "WARNING")
    if args.serial:
        link = LinkConfig(type="serial", port=args.serial, baudrate=args.baudrate)
    elif args.rfcomm:
        link = LinkConfig(type="rfcomm", mac=args.rfcomm, channel=args.channel)
    elif args.tcp:
        host, _, port = args.tcp.partition(":")
        link = LinkConfig(type="tcp", host=host, tcp_port=int(port or 35000))
    else:
        raise SystemExit("Cần --serial COMx | --rfcomm MAC | --tcp host:port")
    run_probe(link, Path(args.out), args.monitor_seconds, args.protocol)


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
    s.add_argument("-c", "--config", required=True)
    s.add_argument("--port", type=int, help="ghi đè publisher.port")
    s.set_defaults(func=cmd_run)

    s = sub.add_parser("mock", help="xe giả lập cho teammate (mặc định config/mock.yaml)")
    s.add_argument("-c", "--config")
    s.add_argument("--port", type=int)
    s.add_argument("--scenario", choices=["demo", "idle"])
    s.set_defaults(func=cmd_mock)

    s = sub.add_parser("probe", help="Phase 0: kiểm tra adapter + xe")
    s.add_argument("--serial", help="COM5 (Windows) hoặc /dev/rfcomm0")
    s.add_argument("--baudrate", type=int, default=38400)
    s.add_argument("--rfcomm", help="MAC adapter (Linux/Pi)")
    s.add_argument("--channel", default=1, help="kênh RFCOMM hoặc 'auto'")
    s.add_argument("--tcp", help="host:port (ELM327-emulator / adapter WiFi)")
    s.add_argument("--protocol", default="0", help="ATSP (0=auto, 6=CAN 11bit 500k)")
    s.add_argument("--monitor-seconds", type=float, default=10.0)
    s.add_argument("--out", default="logs")
    s.set_defaults(func=cmd_probe)

    s = sub.add_parser("record", help="ghi log CAN có nhãn (mặc định config/re_capture.yaml)")
    s.add_argument("-c", "--config")
    s.add_argument("--label", default="")
    s.set_defaults(func=cmd_record)

    s = sub.add_parser("replay", help="phát lại file log candump")
    s.add_argument("file")
    s.add_argument("-c", "--config", help="config chứa decoder (mặc định config/mock.yaml)")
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
