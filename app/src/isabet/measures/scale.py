"""Millimetre/pixel scale and distance to the camera from the iris (plan §11).

iris_mm comes from rules.json (measures.iris_diameter_mm); f_px is the focal
length in pixels at the same resolution the iris was measured at.
"""

from __future__ import annotations

import math


def _positive(x: float | None) -> bool:
    return x is not None and math.isfinite(x) and x > 0


def mm_per_px(iris_px: float | None, iris_mm: float) -> float | None:
    """Scale: iris_mm / iris_px. None if the iris diameter is unknown or <= 0."""
    if not (_positive(iris_px) and _positive(iris_mm)):
        return None
    return iris_mm / iris_px


def distance_mm(
    iris_px: float | None, iris_mm: float, f_px: float | None
) -> float | None:
    """Distance to the camera: f_px * iris_mm / iris_px. None if f is unknown."""
    if not (_positive(iris_px) and _positive(iris_mm) and _positive(f_px)):
        return None
    return f_px * iris_mm / iris_px


def focal_px(width_px: float, distance: float, real_width: float) -> float | None:
    """Focal length in pixels from a calibration object: w * D / W."""
    if not (_positive(width_px) and _positive(distance) and _positive(real_width)):
        return None
    return width_px * distance / real_width


def scale_focal(f_px: float | None, from_width: float, to_width: float) -> float | None:
    """f at another image width: f scales with the image width."""
    if not (_positive(f_px) and _positive(from_width) and _positive(to_width)):
        return None
    return f_px * to_width / from_width


def scaled_mm_per_px(
    mm_per_px_calib: float | None,
    face_width_calib: float | None,
    face_width: float | None,
) -> float | None:
    """Guidance scale: mm_per_px_calib x face_width_calib / face_width.

    [Estimate] The calibration scale (iris, looking straight) follows the face
    size instead of the iris, which looks smaller than the face scale says when
    the head is tilted back (T1). To be validated on T3. None if any is unknown.
    """
    if not (
        _positive(mm_per_px_calib)
        and _positive(face_width_calib)
        and _positive(face_width)
    ):
        return None
    return mm_per_px_calib * face_width_calib / face_width
