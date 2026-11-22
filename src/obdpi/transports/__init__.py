"""Factory tạo transport theo config."""

from __future__ import annotations

from ..config import AppConfig, ConfigError
from .base import Transport


def build_transport(cfg: AppConfig, wanted_ids: list[int]) -> Transport:
    t = cfg.transport
    if t.type == "elm":
        from .elm import ElmTransport

        return ElmTransport(t.elm, wanted_ids)
    if t.type == "socketcan":
        from .socketcan import SocketCanTransport

        return SocketCanTransport(t.socketcan, wanted_ids)
    if t.type == "replay":
        from .replay import ReplayTransport

        path = cfg.resolve_path(t.replay.path)
        assert path is not None
        return ReplayTransport(path, t.replay.speed, t.replay.loop)
    if t.type == "simulator":
        from .simulator import SimulatorTransport

        dbc = cfg.resolve_path(cfg.decoder.dbc)
        if dbc is None:
            raise ConfigError("Simulator cần decoder.dbc trỏ tới dbc/sim_vehicle.dbc")
        return SimulatorTransport(t.simulator, dbc)
    raise ConfigError(f"transport.type không hỗ trợ: {t.type}")


__all__ = ["Transport", "build_transport"]
