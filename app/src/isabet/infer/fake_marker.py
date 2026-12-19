"""Fake tip model: a brightly coloured sticker next to the bottle tip (WP6).

`--tip-model fake-marker[:<settings.json> | :<preset>]`, e.g. `fake-marker:red`
(infer/presets/<preset>.json; an existing file of that name wins). Finds the sticker with an OpenCV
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

Each blob of the colour must also look like the sticker, or it is not taken:
- size: with a scale (mm_per_px), its area must be within
  area_ratio_min..area_ratio_max x the sticker's (marker_size_mm, length x the
  width seen); without one only min_area_px applies. Session passes the
  calibrated scale, mm_per_px_calib x face_width_calib / face_width, and none
  before calibration: the frame's iris mm_per_px is not used, since the iris
  shrinks as the head tilts back (T1, 60 deg: -38%) and the expected area would
  come out ~2.6x too small;
- shape: in its smallest rotated box (so a tilted strip passes), the long/short
  side ratio is within aspect_min..aspect_max (a strip, not a square only),
  and the blob fills at least fill_min of that box (a plant's leaves do not).
The largest blob that passes is the tip; score is its fill.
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

PRESETS = Path(__file__).parent / "presets"


def presets() -> list[str]:
    return sorted(p.stem for p in PRESETS.glob("*.json"))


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
    # Size and shape of the sticker, all [Tahmin]:
    marker_size_mm: tuple[float, float] = (5.0, 3.0)  # length x width seen
    area_ratio_min: float = 0.4  # blob area / expected area, with mm_per_px
    area_ratio_max: float = 3.0  # the bottle may be a little nearer than the face
    aspect_min: float = 1.0  # long / short side of the rotated box
    aspect_max: float = 3.0
    fill_min: float = 0.6  # blob area / rotated box area

    def __post_init__(self):
        object.__setattr__(
            self, "marker_size_mm", tuple(float(v) for v in self.marker_size_mm)
        )
        if len(self.marker_size_mm) != 2 or min(self.marker_size_mm) <= 0:
            raise ValueError("marker_size_mm must be two sizes > 0 (length, width)")
        if not 0 < self.area_ratio_min <= self.area_ratio_max:
            raise ValueError("need 0 < area_ratio_min <= area_ratio_max")
        if not 1 <= self.aspect_min <= self.aspect_max:
            raise ValueError("need 1 <= aspect_min <= aspect_max")
        if not 0 <= self.fill_min <= 1:
            raise ValueError("fill_min must be in 0..1")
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
        """A settings file, or a preset name (`red`) if no such file exists."""
        path = Path(path)
        preset = PRESETS / f"{path.name}.json"
        if not path.exists() and path.name == str(path) and preset.is_file():
            path = preset
        return cls.from_mapping(load_json(path))

    def expected_area_px(self, mm_per_px: float | None) -> float | None:
        if mm_per_px is None or not np.isfinite(mm_per_px) or mm_per_px <= 0:
            return None
        length, width = self.marker_size_mm
        return length * width / mm_per_px**2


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

    def shape(self, component: np.ndarray, area: int) -> tuple[float, float]:
        """(aspect, fill) of a blob in its smallest rotated box. Pixel centres
        span one pixel less than the pixels, hence the +1."""
        pts = cv2.findNonZero(component)
        (_, _), (w, h), _ = cv2.minAreaRect(pts)
        w, h = w + 1, h + 1
        return max(w, h) / min(w, h), min(1.0, area / (w * h))

    def accepts(
        self, component: np.ndarray, area: int, expected: float | None
    ) -> float | None:
        """The blob's fill if it looks like the sticker, else None."""
        s = self.s
        if area < s.min_area_px:
            return None
        if expected is not None and not (
            s.area_ratio_min <= area / expected <= s.area_ratio_max
        ):
            return None
        aspect, fill = self.shape(component, area)
        if not s.aspect_min <= aspect <= s.aspect_max or fill < s.fill_min:
            return None
        return fill

    def detect(
        self,
        frame: Frame,
        face: np.ndarray | None = None,
        mm_per_px: float | None = None,
    ) -> list[Box]:
        """`face`: landmark pixels (N, >=2) of this frame; None: no search.
        `mm_per_px`: the scale for the size check (Session: the calibrated
        one); None: only min_area_px."""
        if face is None:
            return []
        h, w = frame.bgr.shape[:2]
        region = self.search_region(face, w, h)
        if region is None:
            return []
        x0, y0, x1, y1 = region
        n, labels, stats, _ = cv2.connectedComponentsWithStats(
            self.mask(frame.bgr[y0:y1, x0:x1]), connectivity=8
        )
        expected = self.s.expected_area_px(mm_per_px)
        best = None
        for i in range(1, n):  # 0 is the background
            x, y, w, h, area = (int(v) for v in stats[i])
            if area < self.s.min_area_px or (best and area <= best[4]):
                continue
            blob = (labels[y : y + h, x : x + w] == i).astype(np.uint8)
            fill = self.accepts(blob, area, expected)
            if fill is not None:
                best = (x, y, w, h, area, fill)
        if best is None:
            return []
        x, y, bw, bh, _, fill = best
        x, y = x + x0, y + y0  # back to frame pixels
        return [Box(float(x), float(y), float(x + bw), float(y + bh), fill, "tip")]
