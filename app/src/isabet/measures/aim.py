"""Tip-to-eye geometry for the aiming alerts (alerts.json TIP_NOT_OVER_EYE, TIP_TOO_CLOSE).

2D approximation [Estimate]: both offsets are image distances converted with the
eye's mm_per_px, as if tip and eye were at the same depth. They may not be; the
approximation is validated on T3 recordings.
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


def tip_too_close(gap_mm: float, tip_too_close_mm: float) -> bool:
    """TIP_TOO_CLOSE: the gap is below the limit; a tip below the eye (gap < 0) always is."""
    return not math.isnan(gap_mm) and (gap_mm < 0 or gap_mm < tip_too_close_mm)


def tip_not_over_eye(dx_mm: float, tolerance_mm: float) -> bool:
    """TIP_NOT_OVER_EYE: the horizontal offset is above the tolerance."""
    return dx_mm > tolerance_mm
