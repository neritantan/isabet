"""Trace finder (events/drop_trace.py) on drawn strips, with a small stand-in network."""

import base64
import importlib.util
import json
import sys
from pathlib import Path

import numpy as np
import pytest
from isabet.events.drop_trace import LOOK_H, LOOK_W, HangModel

TOOLS = Path(__file__).resolve().parents[2] / "tools"


@pytest.fixture(scope="module")
def fx():
    sys.path.insert(0, str(TOOLS))  # it uses the drawings of make_drop_fixture.py
    try:
        name = "make_trace_fixture"
        spec = importlib.util.spec_from_file_location(name, TOOLS / f"{name}.py")
        mod = importlib.util.module_from_spec(spec)
        spec.loader.exec_module(mod)
    finally:
        sys.path.remove(str(TOOLS))
    return mod


@pytest.fixture(scope="module")
def stored(fx):
    return json.loads(fx.OUT.read_text())


def test_fixture_is_up_to_date(fx):
    """The Kotlin port is tested on this file: python tools/make_trace_fixture.py."""
    assert fx.check() is None


@pytest.mark.parametrize(
    ("name", "want"),
    [
        ("falls", [(400, True)]),
        ("falls, faint, head and hand move", [(400, True)]),
        ("drawn back at once", [(None, False)]),
        ("drawn back at once, head and hand move", [(None, False)]),
        ("drawn back slowly", []),
        ("falls without having hung", []),
        ("two drops", [(350, True), (1000, True)]),
        ("three in one sign, the last the longest", [(960, True)]),
        ("bottle upside down", []),
        ("50 fps", [(400, True)]),
        ("ends before the sign is over", [(400, True)]),
        ("starts afresh after the drop", []),
    ],
)
def test_drawn_drops(stored, name, want):
    """The file says what was drawn: a fall within 25 ms, or a drop that did not fall."""
    case = next(c for c in stored["cases"] if c["name"] == name)
    got = [s for c in case["calls"] for s in c.get("signs", [])]
    assert [s["drop"] for s in got] == [drop for _, drop in want]
    for s, (release, _) in zip(got, want, strict=True):
        if release is not None:
            assert s["release_ns"] / 1e6 - 7000 == pytest.approx(release, abs=25)


def test_report_comes_after_the_quiet_time(stored):
    """A sign is over 0.5 s after its last frame, so the report is that late."""
    case = next(c for c in stored["cases"] if c["name"] == "falls")
    now = 0
    for c in case["calls"]:
        now = c["strip"][0] if "strip" in c else now
        for s in c.get("signs", []):
            assert 0.55e9 < now - s["release_ns"] < 0.9e9


def test_model_file(fx, stored, tmp_path):
    data = base64.b64decode(stored["model"])
    path = tmp_path / "model.bin"
    path.write_bytes(data)
    model = HangModel.load(path)
    assert fx.packed(model.nets) == data
    # a drop of 4.5 mm and a bare nozzle, not seen when the network was fitted
    x, length = fx.pictures(300, 77)
    got = model.lengths(x)
    assert got[length > 4].min() > got[length == 0].mean() + 1.5
    one_by_one = [model.lengths(p[None])[0] for p in x]
    assert np.allclose(got, one_by_one, atol=1e-4)
    assert x.shape[1:] == (LOOK_H, LOOK_W)

    path.write_bytes(b"tip.ms, no such model")
    with pytest.raises(ValueError, match="not a hanging-drop model"):
        HangModel.load(path)
    path.write_bytes(data + bytes(4))
    with pytest.raises(ValueError, match="4 bytes left over"):
        HangModel.load(path)
