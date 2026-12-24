"""Hợp đồng v1 dùng chung cho 2 bản: Python (PC, Raspberry Pi OS) và Kotlin (Android — nền chính của đề tài).

docs/contract_v1.json là bản máy đọc được. Test này giữ bản Python khớp với file; ContractSyncTest.kt giữ bản Kotlin
khớp với CÙNG file -> UI của teammate nói chuyện được với gateway nào cũng như nhau.
Đổi contract.py thì chạy:  cd src && python -m obdpi.contract > ../docs/contract_v1.json  (rồi sửa bản Kotlin).
"""

from __future__ import annotations

import json
import time

from obdpi.app import App
from obdpi.config import load_config
from obdpi.contract import contract_dict
from obdpi.models import LinkState, LinkStatus, SignalUpdate


def test_python_contract_matches_shared_json(root):
    shared = json.loads((root / "docs" / "contract_v1.json").read_text(encoding="utf-8"))
    assert contract_dict() == shared, "contract.py lệch docs/contract_v1.json — chạy lại python -m obdpi.contract"


def test_real_messages_have_exactly_the_contract_keys(root, mock_config_path):
    shared = json.loads((root / "docs" / "contract_v1.json").read_text(encoding="utf-8"))
    app = App(load_config(mock_config_path))
    app.state.set_link(LinkStatus(LinkState.UP))
    app.state.apply(SignalUpdate("coolant_c", 88.0, time.time(), "can:3C0"))
    snap = app.state.snapshot()
    assert list(snap) == shared["state_keys"]
    assert set(snap["valid"]) == {s["name"] for s in shared["core_signals"]} | {"engine_running"}
    assert list(app.publisher.hello()) == shared["hello_keys"]
    assert set(snap["interlock"]) == {"ok", "reasons", "warnings", "manual"}
    assert set(snap["interlock"]["manual"]) == {"can_confirm", "confirmed", "expires_in_s"}
