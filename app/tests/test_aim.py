"""Tip-to-eye geometry (measures/aim.py) against rules.json aim.*."""

import pytest
from isabet.contracts import Point
from isabet.measures.aim import tip_not_over_eye, tip_offsets_mm, tip_too_close
from isabet.paths import load_rules

AIM = load_rules()["aim"]
EYE = Point(500.0, 400.0)
MM_PER_PX = 0.25  # 4 px per mm


def _gap(tip_y: float) -> float:
    return tip_offsets_mm(Point(EYE.x, tip_y), EYE, MM_PER_PX)[1]


def test_offsets_in_mm():
    dx, gap = tip_offsets_mm(Point(520.0, 300.0), EYE, MM_PER_PX)
    assert dx == pytest.approx(5.0)
    assert gap == pytest.approx(25.0)


def test_far_above_is_not_too_close():
    gap = _gap(EYE.y - 4 * (AIM["tip_too_close_mm"] + 5))
    assert gap > AIM["tip_too_close_mm"]
    assert not tip_too_close(gap, AIM["tip_too_close_mm"])


def test_just_above_is_too_close():
    gap = _gap(EYE.y - 4 * (AIM["tip_too_close_mm"] / 2))
    assert 0 < gap < AIM["tip_too_close_mm"]
    assert tip_too_close(gap, AIM["tip_too_close_mm"])


@pytest.mark.parametrize("below_px", [1.0, 40.0, 400.0])
def test_tip_below_eye_is_too_close(below_px):
    gap = _gap(EYE.y + below_px)
    assert gap < 0
    assert tip_too_close(gap, AIM["tip_too_close_mm"])
    assert tip_too_close(gap, 0.0)  # even with a zero limit


def test_tip_not_over_eye():
    tol = AIM["tip_over_eye_tolerance_mm"]
    assert not tip_not_over_eye(tol, tol)
    assert tip_not_over_eye(tol + 0.1, tol)
