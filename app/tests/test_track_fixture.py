"""The drawn strips Kotlin's gone finder, version 3, is tested on (make_track_fixture)."""

import importlib.util
import json
import sys
from pathlib import Path

import pytest

TOOLS = Path(__file__).resolve().parents[2] / "tools"


@pytest.fixture(scope="module")
def fx():
    sys.path.insert(0, str(TOOLS))  # it uses the drawings of the other two
    try:
        name = "make_track_fixture"
        spec = importlib.util.spec_from_file_location(name, TOOLS / f"{name}.py")
        mod = importlib.util.module_from_spec(spec)
        spec.loader.exec_module(mod)
    finally:
        sys.path.remove(str(TOOLS))
    return mod


@pytest.fixture(scope="module")
def stored(fx):
    return {c["name"]: c for c in json.loads(fx.OUT.read_text())["cases"]}


def test_fixture_is_up_to_date(fx):
    """If this fails: python tools/make_track_fixture.py, then review the diff."""
    assert fx.check() is None


@pytest.mark.parametrize(
    ("name", "want", "stopped"),
    [
        ("every tip, the hand moves", [500], []),
        ("no tip for a while, the hand moves", [500], []),
        ("no tip for a while, near", [], []),
        ("no tip for a while, drawn back", [], []),
        ("no tip for a while, then it is elsewhere", [], ["gap: disagree"]),
        ("two gaps, two drops", [500, 1100], []),
        ("no tip again", [500], []),
        ("the bottle leaves after the drop", [500], []),
        ("the bottle leaves at once", [], ["gap: lost"]),
        ("the tip jumps", [], ["jump"]),
        ("bigger after the drop", [], ["size 1.12"]),
        ("a little bigger after the drop", [500], []),
        ("one frame before the drop looks smaller", [500], []),
        ("the bottle moves across the picture", [], ["moving 13 mm"]),
        ("starts afresh in the gap", [], []),
    ],
)
def test_the_file_says_what_was_drawn(stored, name, want, stopped):
    got = [d for c in stored[name]["calls"] for d in c.get("drops", [])]
    assert [d["release_ns"] / 1e6 - 7000 for d in got] == pytest.approx(want, abs=25)
    assert [why for _, why in stored[name]["stopped"]] == stopped
