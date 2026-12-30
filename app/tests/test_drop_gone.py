"""Both forms of the gone finder on drawn strips: events/drop_gone.py (tight, version
2, frozen) and events/drop_gone_loose.py (loose, for comparison)."""

import hashlib
import importlib.util
from pathlib import Path

import pytest
from isabet.contracts import Box
from isabet.events import drop_gone, drop_gone_loose
from isabet.events.drop_finder import GreyStrip

TOOL = Path(__file__).resolve().parents[2] / "tools/make_drop_fixture.py"
MM = 0.2  # mm per px of the drawings: a bottle box 100 px wide
LET_GO = 700.0  # ms

LOOSE = drop_gone_loose.LooseParams(
    mean=True, cap=10.0, scales=(0.9, 1.0, 1.1, 1.25, 1.4), score=7.178683280944824
)


@pytest.fixture(scope="module")
def draw():
    spec = importlib.util.spec_from_file_location("make_drop_fixture", TOOL)
    mod = importlib.util.module_from_spec(spec)
    spec.loader.exec_module(mod)
    return mod.draw


def ellipse(tip, y, half_w, half_h, level):
    """Centre y mm under the tip."""
    at = (tip[0], tip[1] + y / MM, half_w / MM, half_h / MM)
    return [*(round(v * 16) for v in at), level]


def shapes(t, tip, falls, back):
    out = [ellipse(tip, -3.9, 2.4, 4, 60)]  # the nozzle
    length = min(4.5, max(0.0, (t - 250) / 60))
    if t > LET_GO:
        length *= max(0.0, 1 - (t - LET_GO) / 100) if back else 0.0
    if length > 0.3:
        out.append(ellipse(tip, length / 2, 1.4, length / 2, 45))
    s = (t - LET_GO) / 1000
    if falls and 0 < s < 0.12:
        out.append(ellipse(tip, 3 + 4905 * s * s, 1.3, 1.3 + 9810 * s * 0.004, 45))
    return out


def calls(draw, *, falls, back, moves):
    """70 frames at 60 fps; a tip for every second one, 100 ms after its frame."""
    out, waiting = [], []
    for i in range(70):
        t = i * 1000 / 60
        by = (round(t * 0.02), round(t * 0.01)) if moves else (0, 0)
        tip = (360.0 + by[0], 400.0 + by[1])
        x0, y0 = int(tip[0]) - 140, int(tip[1]) - 90
        scene = {"shift": [-2 * by[0], by[1]], "lean": 0}
        grey = draw(280, 430, x0, y0, scene | {"shapes": shapes(t, tip, falls, back)})
        ns = round((7000 + t) * 1e6)
        out.append(GreyStrip(ns, x0, y0, grey))
        if i % 2 == 0:
            waiting.append((t + 100, ns, tip))
        while waiting and waiting[0][0] <= t:
            _, ns, (x, y) = waiting.pop(0)
            out.append(
                (ns, (x, y), Box(x - 50, y - 170, x + 50, y + 10, 1.0, "bottle"))
            )
    return out


def play(finder, recording):
    out = []
    for c in recording:
        if isinstance(c, GreyStrip):
            finder.on_strip(c)
        else:
            out += finder.on_tip(*c)
    return out + finder.flush()


@pytest.fixture(scope="module")
def drawn(draw):
    return {
        "falls": calls(draw, falls=True, back=False, moves=False),
        "falls, moving": calls(draw, falls=True, back=False, moves=True),
        "drawn back": calls(draw, falls=False, back=True, moves=False),
        "gone, nothing fell": calls(draw, falls=False, back=False, moves=False),
    }


@pytest.mark.parametrize(
    ("make", "within"),
    [
        (drop_gone.GoneFinder, 25),
        (drop_gone_loose.LooseGoneFinder, 25),
        (lambda: drop_gone_loose.LooseGoneFinder(LOOSE), 60),  # the mean is less exact
    ],
    ids=["tight", "loose with the defaults", "loose with the mean"],
)
def test_drawn_drops(drawn, make, within):
    for name in ("falls", "falls, moving"):
        (drop,) = play(make(), drawn[name])
        assert drop.release_ns / 1e6 - 7000 == pytest.approx(LET_GO, abs=within)
    assert play(make(), drawn["drawn back"]) == []
    assert play(make(), drawn["gone, nothing fell"]) == []


def test_loose_with_the_defaults_is_the_tight_form(drawn):
    a, b = (
        play(f(), drawn["falls, moving"])
        for f in (drop_gone.GoneFinder, drop_gone_loose.LooseGoneFinder)
    )
    assert a == b


def test_the_tight_form_is_the_frozen_file():
    """Version 2 does not change: a new attempt is a new file."""
    frozen = "857fb6b530dbf42e383c839d2552e8792045e5157ab7f643f84cacfdf33965d8"
    code = Path(drop_gone.__file__).read_bytes()
    assert hashlib.sha256(code).hexdigest() == frozen
