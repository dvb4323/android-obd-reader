"""Tín hiệu bổ sung (xi-nhan, dây an toàn, cửa, phanh tay) và interlock cho xe SỐ TỰ ĐỘNG (phục hồi chậm, phanh tay)."""

from __future__ import annotations

import time

import pytest

from obdpi.app import App
from obdpi.config import InterlockConfig, StateConfig, load_config
from obdpi.decoder import CanDecoder
from obdpi.interlock import SafetyInterlock
from obdpi.models import CanFrame, SignalUpdate
from obdpi.publisher import UnknownCommand
from obdpi.state import VehicleStateStore
from obdpi.transports.simulator import demo_scenario


class Clock:
    def __init__(self) -> None:
        self.t = 0.0

    def __call__(self) -> float:
        return self.t


def good_snap(**over):
    snap = {"gear": "N", "speed_kph": 0.0, "rpm": 800.0, "engine_running": True, "parking_brake": True,
            "link": {"state": "up"},
            "valid": {"gear": True, "speed_kph": True, "rpm": True, "engine_running": True, "parking_brake": True}}
    valid = over.pop("valid", {})
    snap.update(over)
    snap["valid"].update(valid)
    return snap


# --------------------------------------------------------------------------- decoder + state


@pytest.fixture
def decoder(mock_config_path):
    cfg = load_config(mock_config_path)
    return CanDecoder(cfg.resolve_path(cfg.decoder.dbc), cfg.decoder.signals)


def body(ts: float, left=0, right=0, belt=1, door=0) -> CanFrame:
    return CanFrame(ts, 0x420, bytes([left | right << 1, belt, door, 0, 0, 0, 0, 0]))


def test_blinking_lamp_is_held_on_between_flashes(decoder):
    def turn_left(frame):
        return {u.name: u.value for u in decoder.decode(frame)}["turn_left"]

    assert turn_left(body(100.0, left=1)) is True
    assert turn_left(body(100.4, left=0)) is True  # pha tắt của nhấp nháy: vẫn "đang bật xi-nhan"
    assert turn_left(body(100.7, left=1)) is True
    assert turn_left(body(101.6, left=0)) is False  # tắt hẳn > hold_true_s (0.8 s)


def make_store(**il) -> tuple[VehicleStateStore, list]:
    store = VehicleStateStore(StateConfig(), SafetyInterlock(InterlockConfig(recover_s=0, **il)), "test")
    events: list = []
    store.add_listener(events.append)
    return store, events


def feed(store, source="can:420", **values):
    for k, v in values.items():
        store.apply(SignalUpdate(k, v, time.time(), source))


def test_turn_signal_is_derived_from_left_right_lamps():
    store, events = make_store()
    feed(store, turn_left=False, turn_right=False)
    assert store.value("turn_signal") == ("OFF", True)
    feed(store, turn_left=True)
    assert store.value("turn_signal")[0] == "LEFT"
    feed(store, turn_right=True)
    assert store.value("turn_signal")[0] == "HAZARD"
    feed(store, turn_left=False)
    assert store.value("turn_signal")[0] == "RIGHT"
    changes = [(e["from"], e["to"]) for e in events if e["name"] == "turn_signal_changed"]
    assert changes == [("OFF", "LEFT"), ("LEFT", "HAZARD"), ("HAZARD", "RIGHT")]


def test_directly_mapped_turn_signal_wins_over_derivation():
    store, _ = make_store()
    feed(store, turn_signal="left")
    feed(store, turn_left=False, turn_right=True)
    assert store.value("turn_signal")[0] == "LEFT"
    feed(store, turn_signal="blink?")
    assert store.value("turn_signal")[0] == "UNKNOWN"


def test_events_for_new_discrete_signals():
    store, events = make_store()
    feed(store, seatbelt_on=False, door_open=True, parking_brake=True, gear="P")
    feed(store, seatbelt_on=True, door_open=False, parking_brake=False, gear="N")
    got = [(e["name"], e.get("to")) for e in events]
    assert got == [("seatbelt_changed", True), ("door_changed", False), ("parking_brake_changed", False),
                   ("gear_changed", "N")]


def test_state_message_has_no_manual_car_fields():
    store, _ = make_store()
    snap = store.snapshot()
    for name in ("turn_signal", "seatbelt_on", "door_open", "parking_brake"):
        assert snap[name] is None and snap["valid"][name] is False
    assert "clutch_on" not in snap and "clutch_on" not in snap["valid"]


# --------------------------------------------------------------------------- interlock (xe số tự động)


def test_interlock_fails_fast_and_recovers_slowly():
    clock = Clock()
    il = SafetyInterlock(InterlockConfig(recover_s=1.0), clock=clock)
    assert il.evaluate(good_snap()) == (False, ["settling"], [])
    clock.t = 0.6
    assert il.evaluate(good_snap())[1] == ["settling"]
    clock.t = 1.0
    assert il.evaluate(good_snap()) == (True, [], [])
    clock.t = 1.05
    assert il.evaluate(good_snap(gear="D"))[0:2] == (False, ["gear_not_allowed:D"])  # hỏng -> dừng NGAY
    clock.t = 1.1
    assert il.evaluate(good_snap())[1] == ["settling"]  # tốt lại 1 nhịp chưa đủ
    clock.t = 2.2
    assert il.evaluate(good_snap())[0] is True


def test_only_neutral_is_allowed_by_default_as_required_by_topic():
    il = SafetyInterlock(InterlockConfig(recover_s=0))
    assert il.evaluate(good_snap(gear="N"))[0] is True
    for g in ("P", "R", "D", "S", "L", "M"):
        assert il.evaluate(good_snap(gear=g))[1] == [f"gear_not_allowed:{g}"]
    assert il.evaluate(good_snap(gear="UNKNOWN"))[1] == ["gear_unknown"]
    assert il.evaluate(good_snap(valid={"gear": False}))[1] == ["gear_unknown"]  # số cũ (stale) = không biết


def test_park_can_be_allowed_by_config():
    il = SafetyInterlock(InterlockConfig(recover_s=0, allowed_gears=["N", "p"]))
    assert il.evaluate(good_snap(gear="P"))[0] is True


def test_parking_brake_requirement():
    il = SafetyInterlock(InterlockConfig(recover_s=0, require_parking_brake=True))
    assert il.evaluate(good_snap())[0] is True
    assert il.evaluate(good_snap(parking_brake=False))[1] == ["parking_brake_off"]
    assert il.evaluate(good_snap(valid={"parking_brake": False}))[1] == ["parking_brake_unknown"]


def test_status_reports_automatic_car_settings():
    st = SafetyInterlock(InterlockConfig(require_parking_brake=True)).status()
    assert st == {"allowed_gears": ["N"], "require_parking_brake": True, "max_speed_kph": 1.0, "recover_s": 1.0}


# --------------------------------------------------------------------------- xác nhận tay (xe không báo N / phanh tay)

VIOS = "toyota_vios_obd"


def vios_snap(in_drive=False, in_drive_valid=True, link="up", **over):
    """Như xe Vios thật: không báo cần số và phanh tay, chỉ báo đang ở D/R hay không."""
    valid = {"gear": False, "parking_brake": False, **over.pop("valid", {})}
    snap = good_snap(valid=valid, **{"gear": None, "parking_brake": None, **over})
    return {**snap, "link": {"state": link}, "extra": {"in_drive": in_drive}, "extra_valid": {"in_drive": in_drive_valid}}


def vios_lock(clock=None, vehicle=VIOS, **kw):
    cfg = InterlockConfig(**{"recover_s": 0, "require_parking_brake": True, "manual_confirm_vehicles": [VIOS], **kw})
    return SafetyInterlock(cfg, clock=clock or Clock(), vehicle_id=vehicle)


def confirmed_lock(clock=None, **kw):
    il = vios_lock(clock, **kw)
    il.evaluate(vios_snap())
    il.confirm("gear")
    il.confirm("parking_brake")
    assert il.evaluate(vios_snap())[0] is True
    return il


def test_manual_confirmation_needs_both_items():
    il = vios_lock()
    assert il.evaluate(vios_snap())[1] == ["gear_unknown", "parking_brake_unknown"]
    assert il.manual() == {"can_confirm": ["gear", "parking_brake"], "confirmed": [], "expires_in_s": None}
    il.confirm("gear")
    assert il.evaluate(vios_snap())[1] == ["parking_brake_unknown"]
    assert il.confirm("parking_brake") == {"can_confirm": ["gear", "parking_brake"],
                                           "confirmed": ["gear", "parking_brake"], "expires_in_s": 600}
    assert il.evaluate(vios_snap()) == (True, [], [])
    il.confirm("gear", False)  # rút lại -> khóa ngay
    assert il.evaluate(vios_snap())[:2] == (False, ["gear_unknown"])


@pytest.mark.parametrize("bad", [
    {"in_drive": True}, {"in_drive": None}, {"in_drive_valid": False}, {"link": "down"},
    {"speed_kph": 2.0}, {"speed_kph": None}, {"valid": {"speed_kph": False}},
    {"engine_running": False}, {"engine_running": None},
])
def test_manual_confirmation_is_cancelled_when_the_car_changes(bad):
    il = confirmed_lock()
    assert il.evaluate(vios_snap(**bad))[0] is False
    assert il.manual() == {"can_confirm": [], "confirmed": [], "expires_in_s": None}
    for item in ("gear", "parking_brake"):
        with pytest.raises(ValueError):
            il.confirm(item)
    assert il.evaluate(vios_snap())[1] == ["gear_unknown", "parking_brake_unknown"]  # tốt lại vẫn phải xác nhận lại


def test_manual_confirmation_never_relies_on_disabled_checks():
    il = vios_lock(require_speed=False, require_engine_running=False, require_link=False)
    il.evaluate(vios_snap(speed_kph=None))
    with pytest.raises(ValueError):
        il.confirm("gear")


def test_manual_confirmation_expires():
    clock = Clock()
    il = confirmed_lock(clock, manual_confirm_s=600)
    clock.t = 599.5
    assert il.evaluate(vios_snap())[0] is True
    assert il.manual()["expires_in_s"] == 1
    clock.t = 600
    assert il.evaluate(vios_snap())[:2] == (False, ["gear_unknown", "parking_brake_unknown"])


def test_manual_confirmation_only_for_listed_vehicles():
    for il in (vios_lock(vehicle=""), vios_lock(vehicle="toyota_vios"), vios_lock(manual_confirm_vehicles=[])):
        il.evaluate(vios_snap())
        assert il.manual()["can_confirm"] == []
        with pytest.raises(ValueError):
            il.confirm("gear")


def test_manual_confirmation_never_overrides_what_the_car_reports():
    il = confirmed_lock()
    seen = {"gear": True, "parking_brake": True}
    assert il.evaluate(vios_snap(gear="P", parking_brake=False, valid=seen))[1] == ["gear_not_allowed:P", "parking_brake_off"]
    with pytest.raises(ValueError):
        il.confirm("gear")
    assert vios_lock().evaluate(vios_snap(in_drive=True))[1] == ["gear_not_allowed:D/R", "parking_brake_unknown"]


def test_manual_confirmation_rejects_bad_input():
    il = vios_lock()
    with pytest.raises(ValueError):
        il.confirm("gear")  # chưa có dữ liệu nào từ xe
    il.evaluate(vios_snap())
    for item, on in (("speed", True), (None, True), (["gear"], True), ("gear", "true"), ("gear", None), ("gear", 1)):
        with pytest.raises(ValueError):
            il.confirm(item, on)
    assert il.manual()["confirmed"] == []


def test_shipped_config_allows_manual_confirmation_only_for_the_checked_vios(root):
    base = root / "config" / "vgate_icar_pro_2s.yaml"
    app = App(load_config(base, root / "vehicles" / f"{VIOS}.yaml"))
    assert app.cfg.interlock.manual_confirm_vehicles == [VIOS]
    assert app.state.snapshot()["interlock"]["manual"]["can_confirm"] == []  # chưa có dữ liệu xe
    with pytest.raises(ValueError):
        app.handle_command({"cmd": "confirm_manual", "item": "gear"})
    app.interlock.evaluate(vios_snap())
    assert app.handle_command({"cmd": "confirm_manual", "item": "gear"})["manual"]["confirmed"] == ["gear"]


# --------------------------------------------------------------------------- kịch bản giả lập + app


def test_demo_scenario_follows_automatic_transmission_procedure():
    assert demo_scenario(0.5)["gear"] == "P" and demo_scenario(0.5)["door_open"] is True
    assert demo_scenario(2.0)["gear"] == "P" and demo_scenario(2.0)["brake_on"] is True  # đạp phanh để ra khỏi P
    assert demo_scenario(2.6)["gear"] == "N" and demo_scenario(2.6)["brake_on"] is True
    assert demo_scenario(4.0) == {**demo_scenario(4.0), "gear": "N", "brake_on": False, "seatbelt_on": True}
    d = demo_scenario(37.0)
    assert d["gear"] == "D" and d["brake_on"] is True  # vào D luôn giữ phanh
    assert demo_scenario(49.5)["parking_brake"] is False and demo_scenario(51.0)["parking_brake"] is True
    assert "clutch_on" not in demo_scenario(10.0)


def test_manual_car_commands_were_removed(mock_config_path):
    app = App(load_config(mock_config_path))
    for cmd in ("confirm_gear", "cancel_gear_confirm"):
        with pytest.raises(UnknownCommand):
            app.handle_command({"cmd": cmd})


def test_vgate_config_without_mappings_needs_no_dbc(root, tmp_path):
    """Trước Phase 2 (signals trống): config Vgate khởi tạo được, kể cả khi chưa có file DBC (chỉ chạy PID)."""
    cfg = load_config(root / "config" / "vgate_icar_pro_2s.yaml")
    assert cfg.decoder.signals == {}
    cfg.decoder.dbc = str(tmp_path / "chua_co.dbc")
    cfg.logging.candump = cfg.logging.signals_csv = False
    app = App(cfg)
    assert app.decoder is None and app.transport.kind == "elm"
    assert cfg.interlock.allowed_gears == ["N"] and cfg.interlock.require_parking_brake is True
