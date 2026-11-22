from __future__ import annotations

import sys
from pathlib import Path

import pytest

ROOT = Path(__file__).resolve().parents[1]
sys.path.insert(0, str(Path(__file__).parent))  # cho phép `from fake_elm import FakeElm`


@pytest.fixture
def root() -> Path:
    return ROOT


@pytest.fixture
def mock_config_path(root: Path) -> Path:
    return root / "config" / "mock.yaml"


@pytest.fixture
def sim_dbc(root: Path) -> Path:
    return root / "dbc" / "sim_vehicle.dbc"
