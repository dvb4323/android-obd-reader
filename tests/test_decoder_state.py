import time

import pytest

from obdpi.config import ConfigError, InterlockConfig, SignalMapConfig, StateConfig, load_config
from obdpi.decoder import CanDecoder
from obdpi.interlock import SafetyInterlock
from obdpi.models import CanFrame, LinkState, LinkStatus, SignalUpdate
from obdpi.state import VehicleStateStore


def frame(arb: int, hexdata: str) -> CanFrame:
    return CanFrame(time.time(), arb, bytes.fromhex(hexdata))


@pytest.fixture
def decoder(mock_config_path):
    cfg = load_config(mock_config_path)
    return CanDecoder(cfg.resolve_path(cfg.decoder.dbc), cfg.decoder.signals)


def test_decoder_maps_dbc_to_contract(decoder):
    assert decoder.wanted_ids == [0x0C0, 0x1A0, 0x2B0, 0x3C0, 0x420]
    ups = {u.name: u.value for u in decoder.decode(frame(0x0C0, "7CFC0A0000000003"))}
    assert ups == {"steer_deg": -90.0, "steer_rate_dps": 10.0}
    ups = {u.name: u.value for u in decoder.decode(frame(0x1A0, "4B01000000000000"))}
    assert ups["accel_pct"] == 30.0 and ups["brake_on"] is True
    ups = {u.name: u.value for u in decoder.decode(frame(0x2B0, "0301000000000000"))}
    assert ups["gear"] == "D" and ups["parking_brake"] is True
    assert decoder.decode(frame(0x555, "00")) == []
    errors = decoder.decode_errors
    assert decoder.decode(frame(0x0C0, "7CFC")) == []  # thiếu byte so với DBC (dòng hỏng): loại, không decode nửa vời
    assert decoder.decode_errors == errors + 1


def test_decoder_transform_invert_threshold():
    m = SignalMapConfig(message="X", signal="Y", invert=True)
    assert CanDecoder.transform("steer_deg", m, 12.5) == -12.5
    m = SignalMapConfig(message="X", signal="Y", threshold=5.0)
    assert CanDecoder.transform("brake_on", m, 7.0) is True


def test_decoder_config_errors(sim_dbc):
    with pytest.raises(ConfigError, match="không có message"):
        CanDecoder(sim_dbc, {"steer_deg": SignalMapConfig(message="NOPE", signal="X")})
    with pytest.raises(ConfigError, match="không có signal"):
        CanDecoder(sim_dbc, {"steer_deg": SignalMapConfig(message="STEERING", signal="NOPE")})


def make_store(interlock: InterlockConfig | None = None, **state_kw) -> tuple[VehicleStateStore, list]:
    store = VehicleStateStore(StateConfig(**state_kw), SafetyInterlock(interlock or InterlockConfig(recover_s=0)),
                              "test")
    events: list = []
    store.add_listener(events.append)
    return store, events


def feed(store, **values):
    for k, v in values.items():
        store.apply(SignalUpdate(k, v, time.time(), "can:000"))


def test_snapshot_contract_shape_and_validity():
    store, _ = make_store()
    snap = store.snapshot()
    for key in ("v", "type", "seq", "ts", "steer_deg", "gear", "valid", "extra", "link", "interlock", "engine_running"):
        assert key in snap
    assert snap["steer_deg"] is None and snap["valid"]["steer_deg"] is False
    feed(store, steer_deg=12.0, coolant_c=88)
    snap = store.snapshot()
    assert snap["steer_deg"] == 12.0 and snap["valid"]["steer_deg"] is True
    assert snap["extra"]["coolant_c"] == 88.0


def test_stale_values_become_invalid():
    store, _ = make_store(stale_s=0.05)
    feed(store, steer_deg=1.0)
    assert store.snapshot()["valid"]["steer_deg"]
    time.sleep(0.08)
    snap = store.snapshot()
    assert snap["steer_deg"] == 1.0 and snap["valid"]["steer_deg"] is False


def test_events_gear_and_brake():
    store, events = make_store()
    feed(store, gear="N", brake_on=False)
    feed(store, gear="D", brake_on=True)
    feed(store, brake_on=False)
    names = [e["name"] for e in events]
    assert names == ["gear_changed", "brake_pressed", "brake_released"]
    assert events[0]["from"] == "N" and events[0]["to"] == "D"


def test_steer_rate_is_derived_when_not_on_can():
    store, _ = make_store()
    t = time.time()
    store.apply(SignalUpdate("steer_deg", 0.0, t))
    store.apply(SignalUpdate("steer_deg", 10.0, t + 0.1))
    store.apply(SignalUpdate("steer_deg", 20.0, t + 0.2))
    assert store.snapshot()["steer_rate_dps"] == pytest.approx(100.0, rel=0.01)


def test_interlock_rules():
    store, events = make_store()
    snap = store.snapshot()
    assert not snap["interlock"]["ok"]
    assert set(snap["interlock"]["reasons"]) == {"link_down", "gear_unknown", "speed_unknown", "rpm_unknown"}

    store.set_link(LinkStatus(LinkState.UP))
    feed(store, gear="N", speed_kph=0.0, rpm=800.0)
    snap = store.snapshot()
    assert snap["interlock"] == {"ok": True, "reasons": [], "warnings": [],
                                 "manual": {"can_confirm": [], "confirmed": [], "expires_in_s": None}}

    feed(store, gear="D")
    assert store.snapshot()["interlock"]["reasons"] == ["gear_not_allowed:D"]
    feed(store, gear="N", speed_kph=5.0)
    assert store.snapshot()["interlock"]["reasons"] == ["vehicle_moving"]
    feed(store, speed_kph=0.0, rpm=0.0)
    assert store.snapshot()["interlock"]["reasons"] == ["engine_off"]
    feed(store, rpm=3500.0)
    snap = store.snapshot()
    assert snap["interlock"]["ok"] and snap["interlock"]["warnings"] == ["rpm_high"]

    oks = [e["ok"] for e in events if e["name"] == "interlock_changed"]
    assert oks == [False, True, False, True]


def test_gear_unknown_value_is_coerced():
    store, _ = make_store()
    feed(store, gear="X")
    assert store.snapshot()["gear"] == "UNKNOWN"
