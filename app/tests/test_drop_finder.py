"""Drop finder, gate and trial mode (events/drop_*.py)."""

import importlib.util
import json
from pathlib import Path

import pytest
from isabet.contracts import Event
from isabet.events.drop_finder import DropFound
from isabet.events.drop_gate import DropGate, DropTrial
from isabet.guidance.state import State

TOOL = Path(__file__).resolve().parents[2] / "tools/make_drop_fixture.py"


@pytest.fixture(scope="module")
def fx():
    spec = importlib.util.spec_from_file_location("make_drop_fixture", TOOL)
    mod = importlib.util.module_from_spec(spec)
    spec.loader.exec_module(mod)
    return mod


@pytest.fixture(scope="module")
def built(fx):
    return json.loads(json.dumps(fx.build()))


def _found(case):
    return [c["found"] for c in case["calls"] if c.get("found")]


def test_fixture_is_up_to_date(fx, built):
    """The Kotlin port is tested on this file: python tools/make_drop_fixture.py."""
    assert fx.differs(built, json.loads(fx.OUT.read_text())) is None


@pytest.mark.parametrize(
    ("name", "releases"),
    [
        ("still", [300]),
        ("moving head and hand", [300]),
        ("moving head, no drop", []),
        ("two drops", [250, 1050]),
        ("one drop hidden in one frame", [300]),
        ("one drop hidden in two frames", []),
        ("slow mover", []),
        ("bottle upside down", []),
        ("30 fps, off", []),
        ("50 fps", [300]),
    ],
)
def test_drawn_drops(built, name, releases):
    case = next(c for c in built["cases"] if c["name"] == name)
    got = [f["release_ns"] / 1e6 - 7000 for f in _found(case)]
    assert got == pytest.approx(releases, abs=15)


def test_camera_and_button_on_one_drop_count_once():
    g = DropGate(1000)
    assert g.automatic(5000, State.AIMING) == Event("DROP", 5000, None)
    assert g.button(5600) is None
    assert g.button(6000) == Event("DROP", 6000, None)
    assert g.automatic(6999, State.AIMING) is None


def test_camera_counts_only_in_aiming():
    for s in State:
        want = Event("DROP", 10, None) if s is State.AIMING else None
        assert DropGate(1000).automatic(10, s) == want
    g = DropGate(1000)
    assert g.automatic(10, State.EYE_CLOSED) is None
    assert g.button(20) == Event("DROP", 20, None)


def test_trial_only_writes():
    lines = []
    trial = DropTrial(lines.append)
    d = DropFound(1_000_400_000, 0, 0, 3, 0.234, (100.0, 200.0), 0.22, 59.94)
    assert trial.found(1_150_000_000, d, [(100.0, 300.0), (400.0, 300.0)]) is None
    assert trial.button(1_300_000_000) is None
    assert trial.timing(1_400_000_000, 59.94, 2, 9.0) is None
    found, button, timing = map(json.loads, lines)
    assert found == {
        "kind": "found",
        "t_ms": 1150.0,
        "release_ms": 1000.4,
        "spots": 3,
        "fit_mm": 0.23,
        "tip_x": 100.0,
        "tip_y": 200.0,
        "tip_eye_mm": 22.0,
        "fps": 59.9,
    }
    assert button == {"kind": "button", "t_ms": 1300.0}
    assert timing["frame_ms"] == 4.5
