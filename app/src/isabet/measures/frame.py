"""All measures of one frame from one face (frames.jsonl fields)."""

from __future__ import annotations

import math
from collections.abc import Mapping

import numpy as np

from isabet.contracts import FrameMeasures, Point
from isabet.measures import landmarks as lm
from isabet.measures.eye import face_eyes, face_width_px
from isabet.measures.light import face_luma
from isabet.measures.pose import head_pose
from isabet.measures.scale import distance_mm, mm_per_px


def _point(pts: np.ndarray, idx: int) -> Point | None:
    x, y = float(pts[idx, 0]), float(pts[idx, 1])
    return Point(x, y) if math.isfinite(x) and math.isfinite(y) else None


def _score(shapes: Mapping[str, float], name: str) -> float | None:
    v = shapes.get(name)
    if v is None or not math.isfinite(v):
        return None
    return min(1.0, max(0.0, float(v)))


def frame_measures(
    t_ms: int,
    i: int,
    points: np.ndarray | None,
    blendshapes: Mapping[str, float] | None = None,
    matrix: np.ndarray | None = None,
    *,
    iris_mm: float,
    f_px: float | None,
    bgr: np.ndarray | None = None,
) -> FrameMeasures:
    """FrameMeasures from (478, >=2) pixel points of the full-resolution frame.

    `points` None means no face: every measure is None. `f_px` is the focal
    length at the same resolution as `points`; None leaves dist_mm None.
    `blink` stays None: it needs the person's calibrated open-eye EAR.
    `bgr` is the corrected frame the points belong to; None leaves face_luma None.
    """
    if points is None:
        return FrameMeasures(t_ms=t_ms, i=i, face=False)
    pts = np.asarray(points, dtype=np.float64)
    eyes = face_eyes(pts)
    pose = head_pose(matrix) if matrix is not None else None
    shapes = blendshapes or {}
    iris = eyes["iris_px"]
    return FrameMeasures(
        t_ms=t_ms,
        i=i,
        face=True,
        ear_l=eyes["ear_l"],
        ear_r=eyes["ear_r"],
        blink=None,
        pitch_deg=pose.pitch_deg if pose else None,
        yaw_deg=pose.yaw_deg if pose else None,
        roll_deg=pose.roll_deg if pose else None,
        iris_px=iris,
        mm_per_px=mm_per_px(iris, iris_mm),
        dist_mm=distance_mm(iris, iris_mm, f_px),
        eye_l=_point(pts, lm.LEFT_IRIS_CENTER),
        eye_r=_point(pts, lm.RIGHT_IRIS_CENTER),
        blink_score_l=_score(shapes, lm.LEFT_BLINK),
        blink_score_r=_score(shapes, lm.RIGHT_BLINK),
        squint_score_l=_score(shapes, lm.LEFT_SQUINT),
        squint_score_r=_score(shapes, lm.RIGHT_SQUINT),
        face_luma=face_luma(bgr, pts) if bgr is not None else None,
        face_width_px=face_width_px(pts),
    )
