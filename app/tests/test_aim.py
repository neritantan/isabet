"""Tip-to-eye geometry (measures/aim.py) against rules.json aim.*."""

import math

import pytest
from isabet.contracts import Point
from isabet.measures.aim import (
    tip_distance_mm,
    tip_not_over_eye,
    tip_offsets_mm,
    tip_too_close,
)
from isabet.paths import load_rules

AIM = load_rules()["aim"]
CLOSE = AIM["tip_too_close_mm"]
TOL = AIM["tip_over_eye_tolerance_mm"]
EYE = Point(500.0, 400.0)
MM_PER_PX = 0.25  # 4 px per mm


def at(dx_mm: float, above_mm: float) -> tuple[float, float]:
    """(dx, gap) of a tip dx_mm to the side and above_mm above the eye."""
    tip = Point(EYE.x + dx_mm / MM_PER_PX, EYE.y - above_mm / MM_PER_PX)
    return tip_offsets_mm(tip, EYE, MM_PER_PX)


def alerts(dx_mm, above_mm):
    dx, gap = at(dx_mm, above_mm)
    out = []
    if tip_too_close(dx, gap, CLOSE):
        out.append("TIP_TOO_CLOSE")
    if tip_not_over_eye(dx, gap, TOL, CLOSE):
        out.append("TIP_NOT_OVER_EYE")
    return out


def test_offsets_and_distance_in_mm():
    dx, gap = tip_offsets_mm(Point(520.0, 300.0), EYE, MM_PER_PX)
    assert (dx, gap) == (pytest.approx(5.0), pytest.approx(25.0))
    assert tip_distance_mm(3.0, -4.0) == pytest.approx(5.0)


def test_the_live_trial_case_is_not_too_close():
    # Bottle about 90 mm aside and 60 mm below the eye: TIP_TOO_CLOSE fired
    # under the old "below the eye is always too close" rule.
    assert alerts(90, -60) == ["TIP_NOT_OVER_EYE"]
    assert alerts(-90, -60) == ["TIP_NOT_OVER_EYE"]


def test_just_below_the_eye_is_too_close():
    assert alerts(0, -5) == ["TIP_TOO_CLOSE"]


@pytest.mark.parametrize(
    ("dx_mm", "above_mm", "expected"),
    [
        (0, CLOSE + 20, []),  # well above: fine
        (0, CLOSE / 2, ["TIP_TOO_CLOSE"]),
        (CLOSE - 1, 0, ["TIP_TOO_CLOSE"]),  # beside, within the distance
        (TOL + 1, CLOSE + 20, ["TIP_NOT_OVER_EYE"]),  # above but aside
        (TOL, CLOSE + 20, []),  # at the tolerance
        (0, -CLOSE - 5, ["TIP_NOT_OVER_EYE"]),  # far below, centred
        (0, CLOSE, []),  # exactly at the limit: not too close
    ],
)
def test_regions(dx_mm, above_mm, expected):
    assert alerts(dx_mm, above_mm) == expected


def test_the_distance_is_euclidean():
    # 6 mm aside and 7 mm above: each under 10, together 9.2 < 10 too close;
    # 8 and 7: 10.6, not too close.
    assert alerts(6, 7) == ["TIP_TOO_CLOSE"]
    assert "TIP_TOO_CLOSE" not in alerts(8, 7)


def test_never_both():
    for dx in range(0, 120, 3):
        for above in range(-80, 80, 3):
            assert len(alerts(dx, above)) <= 1


def test_nan_raises_nothing():
    assert not tip_too_close(math.nan, 1.0, CLOSE)
    assert not tip_not_over_eye(1.0, math.nan, TOL, CLOSE)
