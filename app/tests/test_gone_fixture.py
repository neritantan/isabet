"""The drawn strips the Kotlin gone finder is tested on: tools/make_gone_fixture.py."""

import importlib.util
import json
import sys
from pathlib import Path

import pytest

TOOLS = Path(__file__).resolve().parents[2] / "tools"


@pytest.fixture(scope="module")
def fx():
    sys.path.insert(0, str(TOOLS))  # it uses the drawings of make_drop_fixture.py
    try:
        name = "make_gone_fixture"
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
    """If this fails: python tools/make_gone_fixture.py, then review the diff."""
    assert fx.check() is None


@pytest.mark.parametrize(
    ("name", "want"),
    [
        ("falls", [300]),
        ("falls, faint, head and hand move", [300]),
        ("falls, hardly visible, head and hand move", []),
        ("drawn back at once", []),
        ("drawn back at once, head and hand move", []),
        ("drawn back slowly", []),
        ("two drops", [300, 860]),
        ("two within half a second", [300]),
        ("bottle upside down", []),
        ("50 fps", [300]),
        ("slower than allowed", []),
        ("ends too soon", []),
        ("starts afresh after the drop", []),
    ],
)
def test_the_file_says_what_was_drawn(stored, name, want):
    got = [d for c in stored[name]["calls"] for d in c.get("drops", [])]
    assert [d["release_ns"] / 1e6 - 7000 for d in got] == pytest.approx(want, abs=25)


def test_when_the_report_comes(stored):
    """0.2 s after the release, and the tips come 0.1 s after their frame."""
    now = 0
    for c in stored["falls"]["calls"]:
        now = c["strip"][0] if "strip" in c else now
        for d in c.get("drops", []):
            assert 0.29e9 < now - d["release_ns"] < 0.4e9
