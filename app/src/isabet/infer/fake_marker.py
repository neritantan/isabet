"""Fake tip model: a brightly coloured sticker next to the bottle tip (WP6).

`--tip-model fake-marker[:<settings.json>]`. Finds the sticker with an OpenCV
colour threshold and returns its box as the tip (cls "tip"), so the live flow
runs end to end before Model 2 exists. The box is the sticker's, not the tip's:
put the sticker right at the tip.

The settings are the stand-in's own, not app rules, so they are not in
rules.json: defaults below, a JSON file may override any of them. Colours are
OpenCV HSV (H 0..179, S and V 0..255); hue_min > hue_max wraps around 0 (red).
Areas are in pixels of the frame given to `detect` (the corrected frame).

The colour is searched only near the face: in the face box (the landmarks'
extent) scaled by `face_region_scale` about its centre, clipped to the image.
Without a face nothing is searched, so a green object in the background is not
taken for the tip. `needs_face = True` tells Session to pass the landmarks. Box
edges are continuous pixel coordinates (pixel i spans i..i+1), like the
landmarks.
"""

from __future__ import annotations

import dataclasses
from collections.abc import Mapping
from dataclasses import dataclass
from pathlib import Path

import cv2
import numpy as np

from isabet.contracts import Box, Frame
from isabet.paths import load_json


@dataclass(frozen=True)
class MarkerSettings:
    """Defaults: a fluorescent green sticker. [Tahmin], tune on the real sticker."""

    hue_min: int = 40
    hue_max: int = 85
    sat_min: int = 120
    sat_max: int = 255
    val_min: int = 80
    val_max: int = 255
    min_area_px: int = 100  # smaller blobs are noise
    open_px: int = 3  # morphological opening kernel; 0 or 1: none
    face_region_scale: float = 2.0  # [Tahmin] search box = face box x this

    def __post_init__(self):
        for name in ("hue_min", "hue_max"):
            if not 0 <= getattr(self, name) <= 179:
                raise ValueError(f"{name} must be in 0..179")
        for name in ("sat_min", "sat_max", "val_min", "val_max"):
            if not 0 <= getattr(self, name) <= 255:
                raise ValueError(f"{name} must be in 0..255")
        if self.sat_min > self.sat_max or self.val_min > self.val_max:
            raise ValueError("sat/val min must not exceed max")
        if self.min_area_px < 1 or self.open_px < 0:
            raise ValueError("min_area_px must be >= 1 and open_px >= 0")
        if not self.face_region_scale >= 1:
            raise ValueError("face_region_scale must be >= 1")

    @classmethod
    def from_mapping(cls, values: Mapping) -> MarkerSettings:
        known = {f.name for f in dataclasses.fields(cls)}
        unknown = sorted(set(values) - known)
        if unknown:
            raise ValueError(f"unknown fake-marker setting(s): {', '.join(unknown)}")
        return cls(**values)

    @classmethod
    def from_file(cls, path: Path) -> MarkerSettings:
        return cls.from_mapping(load_json(path))


class FakeMarker:
    """contracts.TipDetector plus the face: the largest sticker-coloured blob
    near the face."""

    name = "fake-marker"
    needs_face = True  # Session passes the landmarks: detect(frame, face=points)

    def __init__(self, settings: MarkerSettings | None = None):
        self.s = settings or MarkerSettings()
        k = self.s.open_px
        self._kernel = np.ones((k, k), np.uint8) if k > 1 else None

    def mask(self, bgr: np.ndarray) -> np.ndarray:
        s = self.s
        hsv = cv2.cvtColor(bgr, cv2.COLOR_BGR2HSV)

        def band(h0: int, h1: int) -> np.ndarray:
            lo = np.array([h0, s.sat_min, s.val_min], np.uint8)
            hi = np.array([h1, s.sat_max, s.val_max], np.uint8)
            return cv2.inRange(hsv, lo, hi)

        if s.hue_min <= s.hue_max:
            m = band(s.hue_min, s.hue_max)
        else:  # wraps around 0
            m = cv2.bitwise_or(band(s.hue_min, 179), band(0, s.hue_max))
        if self._kernel is not None:
            m = cv2.morphologyEx(m, cv2.MORPH_OPEN, self._kernel)
        return m

    def search_region(
        self, face: np.ndarray, width: int, height: int
    ) -> tuple[int, int, int, int] | None:
        """(x0, y0, x1, y1) of the search box in pixels, or None if empty."""
        p = np.asarray(face, dtype=np.float64)[:, :2]
        p = p[np.isfinite(p).all(axis=1)]
        if len(p) == 0:
            return None
        (fx0, fy0), (fx1, fy1) = p.min(axis=0), p.max(axis=0)
        cx, cy = (fx0 + fx1) / 2, (fy0 + fy1) / 2
        hw = (fx1 - fx0) / 2 * self.s.face_region_scale
        hh = (fy1 - fy0) / 2 * self.s.face_region_scale
        x0, y0 = max(0, int(np.floor(cx - hw))), max(0, int(np.floor(cy - hh)))
        x1 = min(width, int(np.ceil(cx + hw)))
        y1 = min(height, int(np.ceil(cy + hh)))
        return (x0, y0, x1, y1) if x1 > x0 and y1 > y0 else None

    def detect(self, frame: Frame, face: np.ndarray | None = None) -> list[Box]:
        """`face`: landmark pixels (N, >=2) of this frame; None: no search."""
        if face is None:
            return []
        h, w = frame.bgr.shape[:2]
        region = self.search_region(face, w, h)
        if region is None:
            return []
        x0, y0, x1, y1 = region
        n, _, stats, _ = cv2.connectedComponentsWithStats(
            self.mask(frame.bgr[y0:y1, x0:x1]), connectivity=8
        )
        best = None
        for i in range(1, n):  # 0 is the background
            x, y, w, h, area = (int(v) for v in stats[i])
            if area >= self.s.min_area_px and (best is None or area > best[4]):
                best = (x, y, w, h, area)
        if best is None:
            return []
        x, y, bw, bh, area = best
        x, y = x + x0, y + y0  # back to frame pixels
        # score: how much of the box the colour fills (a solid sticker ~1)
        return [
            Box(
                float(x),
                float(y),
                float(x + bw),
                float(y + bh),
                area / (bw * bh),
                "tip",
            )
        ]
