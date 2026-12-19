"""Tip-to-eye geometry for the aiming alerts (alerts.json TIP_NOT_OVER_EYE, TIP_TOO_CLOSE).

2D approximation [Estimate]: the offsets are image distances converted with the
guidance mm_per_px (contracts README), as if tip and eye were at the same
depth. They may not be; the approximation is validated on T3 recordings.

- TIP_TOO_CLOSE: the straight-line (2D Euclidean) tip-to-eye distance is below
  aim.tip_too_close_mm, wherever the tip is: a tip just below the eye centre is
  too close, one far to the side and below is not.
- TIP_NOT_OVER_EYE: otherwise, the tip is off to the side by more than
  aim.tip_over_eye_tolerance_mm, or below the eye centre.
"""

from __future__ import annotations

import math

from isabet.contracts import Point


def tip_offsets_mm(tip: Point, eye: Point, mm_per_px: float) -> tuple[float, float]:
    """(dx_mm, gap_mm): horizontal |tip.x - eye.x| and vertical eye.y - tip.y in mm.

    Image y points down, so gap_mm > 0 when the tip is above the eye centre and
    < 0 when it has moved below it.
    """
    return abs(tip.x - eye.x) * mm_per_px, (eye.y - tip.y) * mm_per_px


def tip_distance_mm(dx_mm: float, gap_mm: float) -> float:
    """2D Euclidean tip-to-eye distance in mm."""
    return math.hypot(dx_mm, gap_mm)


def tip_too_close(dx_mm: float, gap_mm: float, tip_too_close_mm: float) -> bool:
    """TIP_TOO_CLOSE: the tip is within tip_too_close_mm of the eye centre."""
    d = tip_distance_mm(dx_mm, gap_mm)
    return not math.isnan(d) and d < tip_too_close_mm


def tip_not_over_eye(
    dx_mm: float, gap_mm: float, tolerance_mm: float, tip_too_close_mm: float
) -> bool:
    """TIP_NOT_OVER_EYE: not too close, and off to the side by more than the
    tolerance or below the eye centre."""
    if math.isnan(dx_mm) or math.isnan(gap_mm):
        return False
    if tip_too_close(dx_mm, gap_mm, tip_too_close_mm):
        return False
    return dx_mm > tolerance_mm or gap_mm < 0
