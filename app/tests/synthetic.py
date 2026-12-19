"""Synthetic inputs for tests: no real person, no model."""

from __future__ import annotations

from pathlib import Path

import cv2
import numpy as np
from isabet.measures import landmarks as lm


def write_video(path: Path, n: int = 12, size=(64, 48), fps: float = 30.0) -> Path:
    """An MJPG .avi whose frame k has brightness 10 * k."""
    w = cv2.VideoWriter(str(path), cv2.VideoWriter_fourcc(*"MJPG"), fps, size)
    assert w.isOpened()
    for k in range(n):
        w.write(np.full((size[1], size[0], 3), 10 * k % 256, np.uint8))
    w.release()
    return path


def _eye(pts, ear_idx, iris_c, iris_b, cx, cy, width=30.0, gap=9.0, iris_d=40.0):
    """Six EAR points with EAR = gap / width, and a round iris."""
    h = gap / 2
    p1, p2, p3, p4, p5, p6 = ear_idx
    pts[p1] = (cx - width / 2, cy, 0)
    pts[p4] = (cx + width / 2, cy, 0)
    pts[p2] = (cx - width / 6, cy - h, 0)
    pts[p3] = (cx + width / 6, cy - h, 0)
    pts[p6] = (cx - width / 6, cy + h, 0)
    pts[p5] = (cx + width / 6, cy + h, 0)
    r = iris_d / 2
    pts[iris_c] = (cx, cy, 0)
    for k, (dx, dy) in zip(iris_b, ((r, 0), (0, -r), (-r, 0), (0, r)), strict=True):
        pts[k] = (cx + dx, cy + dy, 0)


def face_points(gap_l=9.0, gap_r=9.0, iris_d=40.0) -> np.ndarray:
    """(478, 3) points of an un-mirrored frontal face: the person's right eye
    on the image's left (x=300), left eye on the right (x=500)."""
    pts = np.zeros((lm.NUM_LANDMARKS, 3))
    _eye(
        pts,
        lm.RIGHT_EYE_EAR,
        lm.RIGHT_IRIS_CENTER,
        lm.RIGHT_IRIS_BOUNDARY,
        300,
        400,
        gap=gap_r,
        iris_d=iris_d,
    )
    _eye(
        pts,
        lm.LEFT_EYE_EAR,
        lm.LEFT_IRIS_CENTER,
        lm.LEFT_IRIS_BOUNDARY,
        500,
        400,
        gap=gap_l,
        iris_d=iris_d,
    )
    pts[lm.RIGHT_FACE_EDGE, :2] = (300 - 100, 400)  # face width 400 px
    pts[lm.LEFT_FACE_EDGE, :2] = (500 + 100, 400)
    return pts
