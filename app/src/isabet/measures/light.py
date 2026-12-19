"""Face-region brightness for LOW_LIGHT (rules.json light.min_luma)."""

from __future__ import annotations

import numpy as np


def face_luma(bgr: np.ndarray, points: np.ndarray) -> float | None:
    """Mean BT.601 luma (0..255) inside the bounding box of the face points.

    `bgr` is a uint8 BGR image and `points` (N, >=2) pixel points in the same
    image. None if the box is empty after clipping to the image.
    """
    pts = np.asarray(points, dtype=np.float64)[:, :2]
    pts = pts[np.all(np.isfinite(pts), axis=1)]
    if bgr is None or bgr.ndim != 3 or len(pts) == 0:
        return None
    h, w = bgr.shape[:2]
    x1, y1 = np.clip(np.floor(pts.min(axis=0)).astype(int), 0, [w, h])
    x2, y2 = np.clip(np.ceil(pts.max(axis=0)).astype(int) + 1, 0, [w, h])
    if x2 <= x1 or y2 <= y1:
        return None
    roi = bgr[y1:y2, x1:x2].astype(np.float64)
    y = 0.114 * roi[..., 0] + 0.587 * roi[..., 1] + 0.299 * roi[..., 2]
    return float(min(255.0, max(0.0, y.mean())))
