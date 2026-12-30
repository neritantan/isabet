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


def _aiming_gate():
    g = DropGate(1000)
    g.state(0, State.AIMING)
    return g


def test_camera_and_button_on_one_drop_count_once():
    g = _aiming_gate()
    assert g.automatic(4850, 5000) == Event("DROP", 5000, None)
    assert g.button(5600) is None
    assert g.button(6000) == Event("DROP", 6000, None)
    assert g.automatic(6950, 7100) is None


@pytest.mark.parametrize(
    ("press", "release", "report"),
    [(5000, 4900, 5650), (5000, 3500, 5100), (5000, 5990, 6700)],
)
def test_late_report_is_the_drop_of_the_press(press, release, report):
    g = _aiming_gate()
    assert g.button(press) == Event("DROP", press, None)
    assert g.automatic(release, report) is None


def test_two_drops_the_camera_saw_count_twice():
    g = _aiming_gate()
    assert g.automatic(5000, 6900) == Event("DROP", 6900, None)
    assert g.automatic(5999, 7000) is None
    assert g.automatic(6000, 7100) == Event("DROP", 7100, None)


def test_camera_counts_by_the_state_at_the_release():
    for s in State:
        g = DropGate(1000)
        g.state(0, s)
        g.state(1000, State.SETUP if s is State.AIMING else State.AIMING)
        want = Event("DROP", 1500, None) if s is State.AIMING else None
        assert g.automatic(999, 1500) == want
    g = DropGate(1000)
    assert g.automatic(10, 700) is None  # no state known
    assert g.button(720) == Event("DROP", 720, None)


def test_press_before_the_first_aiming_is_not_remembered():
    for before in (State.CALIBRATION, State.SETUP):
        g = DropGate(1000)
        g.state(0, before)
        assert g.button(1000) == Event("DROP", 1000, None)  # the machine ignores it
        g.state(1100, State.AIMING)
        assert g.automatic(1300, 2000) == Event("DROP", 2000, None)
        assert g.button(2100) is None


def test_press_back_in_setup_is_remembered():
    g = _aiming_gate()
    g.state(5000, State.SETUP)
    assert g.button(5100) == Event("DROP", 5100, None)
    assert g.automatic(4900, 5600) is None
    # a new session has seen no AIMING
    g.reset()
    g.state(6000, State.SETUP)
    assert g.button(6100) == Event("DROP", 6100, None)
    g.state(6200, State.AIMING)
    assert g.automatic(6300, 7000) == Event("DROP", 7000, None)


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
