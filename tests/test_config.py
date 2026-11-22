from pathlib import Path

import pytest

from obdpi.config import ConfigError, load_config


def write(tmp_path: Path, text: str) -> Path:
    p = tmp_path / "c.yaml"
    p.write_text(text, encoding="utf-8")
    return p


def test_all_shipped_configs_load(root):
    for f in sorted((root / "config").glob("*.yaml")):
        cfg = load_config(f)
        assert cfg.base_dir == str(f.parent)


def test_unknown_key_is_rejected(tmp_path):
    with pytest.raises(ConfigError, match="key không hợp lệ"):
        load_config(write(tmp_path, "publisher:\n  prot: 8765\n"))


def test_relative_paths_resolve_from_config_dir(tmp_path):
    cfg = load_config(write(tmp_path, "decoder:\n  dbc: dbc/x.dbc\n"))
    assert cfg.resolve_path(cfg.decoder.dbc) == (tmp_path / "dbc" / "x.dbc").resolve()


def test_poll_request_must_have_exactly_one_kind(tmp_path):
    with pytest.raises(ConfigError, match="đúng một"):
        load_config(write(tmp_path, "transport:\n  elm:\n    poll:\n      - { pid: '0C', request: '010C' }\n"))
    with pytest.raises(ConfigError, match="cần 'name'"):
        load_config(write(tmp_path, "transport:\n  elm:\n    poll:\n      - { request: '22F010' }\n"))


def test_gear_map_keys_are_ints(tmp_path):
    cfg = load_config(write(tmp_path, (
        "decoder:\n  signals:\n    gear: { message: T, signal: G, map: { 0: 'P', 2: 'N' } }\n")))
    assert cfg.decoder.signals["gear"].map == {0: "P", 2: "N"}


def test_type_errors_are_reported(tmp_path):
    with pytest.raises(ConfigError, match="cần số"):
        load_config(write(tmp_path, "publisher:\n  rate_hz: fast\n"))
    with pytest.raises(ConfigError, match="mode"):
        load_config(write(tmp_path, "transport:\n  elm:\n    mode: turbo\n"))


def test_write_service_rejected_in_poll_config():
    from obdpi.config import ElmConfig, PollRequestConfig
    from obdpi.transports.elm import ElmTransport

    with pytest.raises(ConfigError, match="chỉ cho phép service đọc"):
        ElmTransport(ElmConfig(mode="poll", poll=[PollRequestConfig(name="x", request="2E0101FF")]))
