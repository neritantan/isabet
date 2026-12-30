"""Version 3 of the gone finder (events/drop_gone_track.py) on drawn strips: version 2
fed through tip gaps by following the bottle."""

import hashlib
import importlib.util
import math
from pathlib import Path

import numpy as np
import pytest
from isabet.contracts import Box
from isabet.events import drop_gone, drop_gone_track
from isabet.events.drop_finder import GreyStrip

TOOL = Path(__file__).resolve().parents[2] / "tools/make_drop_fixture.py"
MM = 0.2  # mm per px of the drawings: a bottle box 100 px wide
LET_GO = 700.0  # ms
T0 = 7000.0  # ms of the first frame


@pytest.fixture(scope="module")
def draw():
    spec = importlib.util.spec_from_file_location("make_drop_fixture", TOOL)
    mod = importlib.util.module_from_spec(spec)
    spec.loader.exec_module(mod)
    return mod.draw


def ellipse(tip, y, half_w, half_h, level, size=1.0):
    """Centre y mm under the tip."""
    at = (tip[0], tip[1] + y * size / MM, half_w * size / MM, half_h * size / MM)
    return [*(round(v * 16) for v in at), level]


def shapes(t, tip, falls, back, size):
    out = [ellipse(tip, -3.9, 2.4, 4, 60, size)]  # the nozzle
    length = min(4.5, max(0.0, (t - 250) / 60))
    if t > LET_GO:
        length *= max(0.0, 1 - (t - LET_GO) / 100) if back else 0.0
    if length > 0.3:
        out.append(ellipse(tip, length / 2, 1.4, length / 2, 45))
    s = (t - LET_GO) / 1000
    if falls and 0 < s < 0.12:
        out.append(ellipse(tip, 3 + 4905 * s * s, 1.3, 1.3 + 9810 * s * 0.004, 45))
    return out


def paint_bottle(grey, x0, y0, tip, size):
    """The bottle above the nozzle, opaque: shaded, with one ring."""
    y, x = np.mgrid[y0 : y0 + grey.shape[0], x0 : x0 + grey.shape[1]]
    up = (tip[1] - y) * MM / size  # mm above the tip
    side = np.abs(x - tip[0]) * MM / size
    body = (up > 6) & (up < 40) & (side < np.minimum(6.0, 2.4 + (up - 6) * 0.4))
    ring = (up > 12) & (up < 13.5)
    shade = 150 - (x - tip[0]) * MM / size * 6 - np.where(ring, 70, 0)
    grey[body] = np.clip(shade[body], 0, 255).astype(np.uint8)
    return grey


def calls(
    draw,
    *,
    falls=True,
    back=False,
    moves=False,
    no_tips=(),
    size_after=1.0,
    tip_shift=None,
    rise_at=None,
):
    """70 frames at 60 fps; a tip for every second one, 100 ms after its frame.

    no_tips: ms when no tip reaches the finder (from, to); for those frames a
    ("no tip", ns) comes instead. size_after: the bottle at that size after LET_GO.
    tip_shift: (ms, mm sideways) for the tips from then on. rise_at: from then on the
    bottle rises 4 px a frame and the strips stay where they were.
    """
    out, waiting, fixed = [], [], None
    for i in range(70):
        t = i * 1000 / 60
        by = (round(t * 0.02), round(t * 0.01)) if moves else (0, 0)
        tip = (360.0 + by[0], 400.0 + by[1])
        if rise_at is not None and t > rise_at:
            tip = (tip[0], tip[1] - 4 * (i - math.floor(rise_at * 60 / 1000)))
        size = size_after if t > LET_GO else 1.0
        x0, y0 = int(tip[0]) - 140, int(tip[1]) - 90
        if rise_at is not None and t > rise_at:
            fixed = fixed or (x0, y0)
            x0, y0 = fixed
        scene = {"shift": [-2 * by[0], by[1]], "lean": 0}
        grey = draw(
            280, 430, x0, y0, scene | {"shapes": shapes(t, tip, falls, back, size)}
        )
        grey = paint_bottle(grey, x0, y0, tip, size)
        ns = round((T0 + t) * 1e6)
        out.append(GreyStrip(ns, x0, y0, grey))
        hidden = any(a <= t <= b for a, b in no_tips)
        if i % 2 == 0:
            x = tip[0] + (tip_shift[1] / MM if tip_shift and t >= tip_shift[0] else 0.0)
            waiting.append((t + 100, ns, None if hidden else (x, tip[1])))
        while waiting and waiting[0][0] <= t:
            _, ns, at = waiting.pop(0)
            if at is None:
                out.append(("no tip", ns))
            else:
                x, y = at
                out.append(
                    (ns, (x, y), Box(x - 50, y - 170, x + 50, y + 10, 1.0, "bottle"))
                )
    return out


def play(finder, recording, timer=False):
    """The drops; with timer, on_no_tip for the frames without a tip, and the drops
    with the time of the newest frame when each came, ms after T0."""
    out, now = [], 0.0
    for c in recording:
        if isinstance(c, GreyStrip):
            now = c.t_ns / 1e6 - T0
            new = finder.on_strip(c) or []  # version 2 returns None
        elif c[0] == "no tip":
            new = finder.on_no_tip(c[1]) if timer else []
        else:
            new = finder.on_tip(*c)
        out += [(d, now) for d in new] if timer else new
    end = finder.flush()
    return out + ([(d, None) for d in end] if timer else end)


GAP = ((LET_GO - 150, LET_GO + 150),)


def released(found):
    return [d.release_ns / 1e6 - T0 for d in found]


def test_with_every_tip_it_is_version_2(draw):
    for moves in (False, True):
        rec = calls(draw, moves=moves)
        assert play(drop_gone_track.TrackedGoneFinder(), rec) == play(
            drop_gone.GoneFinder(), rec
        )
        (drop,) = released(play(drop_gone_track.TrackedGoneFinder(), rec))
        assert drop == pytest.approx(LET_GO, abs=25)


@pytest.mark.parametrize("moves", [False, True], ids=["still", "moving"])
def test_a_drop_in_a_tip_gap_is_found(draw, moves):
    rec = calls(draw, moves=moves, no_tips=GAP)
    assert play(drop_gone.GoneFinder(), rec) == []  # version 2 sees nothing
    f = drop_gone_track.TrackedGoneFinder()
    (drop,) = released(play(f, rec))
    assert drop == pytest.approx(LET_GO, abs=25)
    assert f.followed > 0


def test_a_drop_drawn_back_in_a_gap_is_not_a_drop(draw):
    rec = calls(draw, falls=False, back=True, no_tips=GAP)
    assert play(drop_gone_track.TrackedGoneFinder(), rec) == []


def test_after_a_gap_the_tip_must_be_where_the_bottle_was_followed(draw):
    """The first tip after the gap is 4 mm to the side: nothing in the gap counts."""
    rec = calls(draw, no_tips=GAP, tip_shift=(LET_GO + 150, 4.0))
    f = drop_gone_track.TrackedGoneFinder()
    assert play(f, rec) == []
    assert [w for _, w in f.dropped] == ["gap: disagree"]


def test_a_tip_that_jumps_on_a_still_bottle_decides_nothing(draw):
    rec = calls(draw, tip_shift=(LET_GO + 80, 4.0))
    f = drop_gone_track.TrackedGoneFinder()
    assert play(f, rec) == []
    assert {w for _, w in f.dropped} == {"jump"}


def test_a_tip_moving_onto_the_drop_is_not_a_jump(draw):
    """Along the bottle a tip may move by a hanging drop's length."""
    rec = [
        (c[0], (c[1][0], c[1][1] + 3.0 / MM), c[2])
        if isinstance(c, tuple) and c[0] / 1e6 - T0 < LET_GO - 100
        else c
        for c in calls(draw)
    ]
    (drop,) = released(play(drop_gone_track.TrackedGoneFinder(), rec))
    assert drop == pytest.approx(LET_GO, abs=25)


def test_the_nozzle_must_be_the_same_size_after(draw):
    """The bottle 10 % bigger after the release, as when it comes towards the camera."""
    f = drop_gone_track.TrackedGoneFinder()
    play(f, calls(draw, size_after=1.1))
    assert [w.split()[0] for _, w in f.dropped] == ["size"]
    f = drop_gone_track.TrackedGoneFinder()
    play(f, calls(draw, size_after=1.02))
    assert f.dropped == []


NO_TIP_AGAIN = ((LET_GO - 150, 2000),)


def test_the_timer_reports_without_a_next_tip(draw):
    """No tip comes back after the gap: the drop comes when its frames are there."""
    rec = calls(draw, no_tips=NO_TIP_AGAIN)
    late = play(drop_gone_track.TrackedGoneFinder(), rec)
    timed = play(drop_gone_track.TrackedGoneFinder(), rec, timer=True)
    assert [d for d, _ in timed] == late  # the same drop, only sooner
    ((drop, when),) = timed
    assert drop.release_ns / 1e6 - T0 == pytest.approx(LET_GO, abs=25)
    assert when is not None and when - LET_GO < 204 + 100 + 34
    # The camera clock alone: no on_no_tip at all.
    frames_only = [c for c in rec if not (isinstance(c, tuple) and c[0] == "no tip")]
    ((_, when),) = play(drop_gone_track.TrackedGoneFinder(), frames_only, timer=True)
    assert when is not None and when - LET_GO < 204 + 150 + 34


def test_the_timer_without_following_is_version_2s(draw):
    """With every tip there is nothing to follow; on_no_tip changes nothing."""
    rec = calls(draw, no_tips=((LET_GO + 210, 2000),))
    assert [d for d, _ in play(drop_gone_track.TrackedGoneFinder(), rec, True)] == (
        play(drop_gone.GoneFinder(), rec)
    )


def test_a_drop_followed_through_its_frames_stays_when_the_bottle_leaves(draw):
    """The bottle rises out of the strip after the drop was decided; no tip comes back."""
    rec = calls(draw, no_tips=NO_TIP_AGAIN, rise_at=LET_GO + 250)
    for timer in (False, True):
        f = drop_gone_track.TrackedGoneFinder()
        found = [d for d, _ in play(f, rec, True)] if timer else play(f, rec)
        (drop,) = released(found)
        assert drop == pytest.approx(LET_GO, abs=25)


def test_a_bottle_that_leaves_the_strip_before_the_drop_is_decided(draw):
    """It rises out 60 ms after the release: the frames the drop needs are not there."""
    rec = calls(draw, no_tips=NO_TIP_AGAIN, rise_at=LET_GO + 60)
    f = drop_gone_track.TrackedGoneFinder()
    assert play(f, rec) == []


def test_a_still_limit_stops_a_bottle_that_moves_across_the_background(draw):
    """The moving drawing moves about 1.2 mm between before and after."""
    rec = calls(draw, moves=True)
    loose = drop_gone_track.TrackParams(still_mm=8.0)
    (drop,) = released(play(drop_gone_track.TrackedGoneFinder(loose), rec))
    assert drop == pytest.approx(LET_GO, abs=25)
    f = drop_gone_track.TrackedGoneFinder(drop_gone_track.TrackParams(still_mm=0.5))
    assert play(f, rec) == []
    assert [w.split()[0] for _, w in f.dropped] == ["moving"]


def test_version_3_is_the_frozen_file():
    """Version 3 does not change: a new attempt is a new file."""
    frozen = "9ebad9e1cfce73eedd2c0e0f096253e46fe11ecfb7d1324c72a48eaa98437063"
    code = Path(drop_gone_track.__file__).read_bytes()
    assert hashlib.sha256(code).hexdigest() == frozen
