"""Eye openness (EAR), iris diameter and face width, in pixels."""

from __future__ import annotations

import math
from collections.abc import Sequence

import numpy as np

from isabet.measures import landmarks as lm

# Numerical guard for "length is zero", in pixels. Not a tuning threshold:
# it only keeps degenerate input (coincident points) from dividing by ~0.
_EPS_PX = 1e-6


def _points(points: Sequence | np.ndarray, n: int) -> np.ndarray | None:
    try:
        arr = np.asarray(points, dtype=np.float64)
    except (TypeError, ValueError):
        return None
    if arr.ndim != 2 or arr.shape[0] != n or arr.shape[1] < 2:
        return None
    arr = arr[:, :2]
    if not np.all(np.isfinite(arr)):
        return None
    return arr


def ear(points: Sequence | np.ndarray) -> float | None:
    """Eye aspect ratio of six points p1..p6 (Soukupová & Čech, 2016).

    EAR = (|p2 - p6| + |p3 - p5|) / (2 |p1 - p4|).
    Returns None for malformed input or when the eye width is ~0.
    """
    p = _points(points, 6)
    if p is None:
        return None
    width = float(np.linalg.norm(p[0] - p[3]))
    if width < _EPS_PX:
        return None
    vertical = float(np.linalg.norm(p[1] - p[5]) + np.linalg.norm(p[2] - p[4]))
    return vertical / (2.0 * width)


def iris_diameter_px(
    boundary: Sequence | np.ndarray, corners: Sequence | np.ndarray
) -> float | None:
    """Horizontal iris diameter in pixels.

    `boundary` holds four iris boundary points where items 0/2 and 1/3 are
    opposite. `corners` holds the two eye corners (p1, p4). Of the two pairs,
    the one more parallel to the corner line is used: the 11.7 mm reference is
    the horizontal visible iris diameter, and the eyelids clip the vertical one.
    Returns None for malformed or degenerate input.
    """
    b = _points(boundary, 4)
    c = _points(corners, 2)
    if b is None or c is None:
        return None
    axis = c[1] - c[0]
    axis_len = float(np.linalg.norm(axis))
    if axis_len < _EPS_PX:
        return None
    axis /= axis_len
    best_len, best_cos = None, -1.0
    for i, j in ((0, 2), (1, 3)):
        v = b[j] - b[i]
        length = float(np.linalg.norm(v))
        if length < _EPS_PX:
            continue
        cos = abs(float(np.dot(v, axis))) / length
        if cos > best_cos:
            best_len, best_cos = length, cos
    return best_len


def mean_valid(values: Sequence[float | None]) -> float | None:
    """Mean of the values that are not None; None if there are none."""
    valid = [v for v in values if v is not None]
    return sum(valid) / len(valid) if valid else None


def face_eyes(pts: np.ndarray) -> dict[str, float | None]:
    """EAR per eye and the frame's iris diameter from (478, >=2) pixel points.

    The frame iris diameter is the mean of both eyes' valid diameters.
    """
    p = _points(pts, lm.NUM_LANDMARKS)
    if p is None:
        return {"ear_l": None, "ear_r": None, "iris_px": None}
    right = p[list(lm.RIGHT_EYE_EAR)]
    left = p[list(lm.LEFT_EYE_EAR)]
    iris_r = iris_diameter_px(p[list(lm.RIGHT_IRIS_BOUNDARY)], right[[0, 3]])
    iris_l = iris_diameter_px(p[list(lm.LEFT_IRIS_BOUNDARY)], left[[0, 3]])
    return {
        "ear_l": ear(left),
        "ear_r": ear(right),
        "iris_px": mean_valid([iris_l, iris_r]),
    }


def face_width_px(pts: np.ndarray) -> float | None:
    """Face width: distance between the cheek points 234 and 454, from (478, >=2)
    pixel points; None if unknown or degenerate."""
    p = _points(pts, lm.NUM_LANDMARKS)
    if p is None:
        return None
    w = float(np.linalg.norm(p[lm.LEFT_FACE_EDGE] - p[lm.RIGHT_FACE_EDGE]))
    return w if math.isfinite(w) and w >= _EPS_PX else None


def eye_width_px(pts: np.ndarray) -> float | None:
    """Mean eye width (corner p1 to p4) of both eyes from (478, >=2) pixel points.

    The same corners as EAR and the iris axis use; None if no eye has a width.
    """
    p = _points(pts, lm.NUM_LANDMARKS)
    if p is None:
        return None
    widths = []
    for idx in (lm.LEFT_EYE_EAR, lm.RIGHT_EYE_EAR):
        w = float(np.linalg.norm(p[idx[0]] - p[idx[3]]))
        widths.append(w if w >= _EPS_PX else None)
    return mean_valid(widths)
