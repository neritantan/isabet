"""Looks back for a falling drop when a tip arrives (reference of the Kotlin port).

The camera leaves one grey strip per frame, with its timestamp; the tip of the
same moment comes ~100 ms later. So strips wait in a ring, and `on_tip` looks at
the frames up to the tip's own frame. Results depend on timestamps only.
"""

from __future__ import annotations

from collections import deque
from dataclasses import dataclass, field

import numpy as np

from isabet.contracts import Box
from isabet.events.drop_fall import (
    STRIP_H,
    STRIP_W,
    TIP_X,
    TIP_Y,
    FallParams,
    Row,
    falls,
    scale_mm,
    spots,
)

MS = 1_000_000  # ns
# The camera strip is the search strip with room for the hand to move while the
# tip result is on its way.
MARGIN = 60
CUT_W, CUT_H = STRIP_W + 2 * MARGIN, STRIP_H + 2 * MARGIN


@dataclass(frozen=True)
class FinderParams:
    ring_ms: float = 500.0  # how far back strips are kept
    tip_gap_ms: float = 70.0  # two tips this close are joined by a straight line
    quiet_ms: float = 500.0  # one report per fall
    # Automatic detection is off below this frame rate (30 fps: button only).
    min_fps: float = 45.0
    fall: FallParams = field(default_factory=FallParams)


@dataclass(frozen=True)
class GreyStrip:
    t_ns: int  # sensor timestamp
    x0: int  # top left corner in the upright frame, px; may be outside it
    y0: int
    grey: np.ndarray  # uint8, height x width


@dataclass(frozen=True)
class DropFound:
    """A fall seen under the tip. Not a probability, not "entered the eye"."""

    release_ns: int  # fitted start of the fall
    first_ns: int  # frames of the first and last spot
    last_ns: int
    spots: int
    fit_mm: float
    tip: tuple[float, float]  # the tip that completed it, frame px
    mm_per_px: float
    fps: float


def cut_strip(grey: np.ndarray, tip: tuple[float, float], t_ns: int) -> GreyStrip:
    """The strip to keep for a frame, round the newest known tip (frame px).

    Outside the frame the nearest frame pixel is repeated.
    """
    x0 = round(tip[0]) - TIP_X - MARGIN
    y0 = round(tip[1]) - TIP_Y - MARGIN
    h, w = grey.shape
    ys = np.clip(np.arange(y0, y0 + CUT_H), 0, h - 1)
    xs = np.clip(np.arange(x0, x0 + CUT_W), 0, w - 1)
    return GreyStrip(t_ns, x0, y0, grey[np.ix_(ys, xs)])


class DropFinder:
    def __init__(self, params: FinderParams | None = None):
        self.p = params or FinderParams()
        self.reset()

    def reset(self) -> None:
        self._ring: deque[GreyStrip] = deque()
        self._rows: list[Row] = []
        self._row_ns: list[int] = []
        self._last: tuple[int, tuple[float, float]] | None = None
        self._quiet_ns: int | None = None

    def on_strip(self, s: GreyStrip) -> None:
        """Every camera frame, in time order."""
        if self._ring and s.t_ns <= self._ring[-1].t_ns:
            return
        while self._ring and s.t_ns - self._ring[0].t_ns > self.p.ring_ms * MS:
            self._ring.popleft()
        self._ring.append(s)

    def fps(self) -> float:
        """The camera's rate, from the median time between the strips kept."""
        t = [s.t_ns for s in self._ring]
        if len(t) < 2:
            return 0.0
        return 1e9 / float(np.median(np.diff(t)))

    def on_tip(
        self,
        t_ns: int,
        tip: tuple[float, float],
        bottle: Box,
        eye: tuple[float, float] | None = None,
    ) -> DropFound | None:
        """A filtered tip for the frame at t_ns, with the bottle box it used.

        `eye` is not used by the decision (kept for a later rule).
        """
        last = self._last
        if not self._ring or (last is not None and t_ns <= last[0]):
            return None
        now = self._ring[-1].t_ns
        new = self._add_rows(t_ns, tip, bottle)
        self._last = (t_ns, tip)
        drop = 0
        while drop < len(self._rows) and (
            now - self._row_ns[drop] > self.p.ring_ms * MS
        ):
            drop += 1
        del self._rows[:drop], self._row_ns[:drop]
        fps = self.fps()
        if fps < self.p.min_fps:
            return None
        rows = self._rows
        for i in range(max(1, len(rows) - new - 1), len(rows) - 1):
            around = rows[i - 1 : i + 2]
            if rows[i].down and all(r.grey is not None for r in around):
                rows[i].spots = spots(rows[i], rows[i - 1], rows[i + 1], self.p.fall)
        found = falls(rows, self.p.fall)
        if not found:
            return None
        best = max(found, key=lambda f: f.n)
        end = self._row_ns[max(f.last for f in found)]
        quiet, self._quiet_ns = self._quiet_ns, max(end, self._quiet_ns or end)
        if quiet is not None and end - quiet <= self.p.quiet_ms * MS:
            return None
        return DropFound(
            release_ns=round(best.release_ms * MS),
            first_ns=self._row_ns[best.first],
            last_ns=self._row_ns[best.last],
            spots=best.n,
            fit_mm=best.fit_mm,
            tip=tip,
            mm_per_px=scale_mm(bottle, self.p.fall),
            fps=fps,
        )

    def _add_rows(self, t_ns: int, tip: tuple[float, float], bottle: Box) -> int:
        """One row per waiting frame up to t_ns; between two tips a straight line."""
        last = self._last
        join = last is not None and t_ns - last[0] <= self.p.tip_gap_ms * MS
        new = 0
        for s in self._ring:
            if s.t_ns > t_ns or (last is not None and s.t_ns <= last[0]):
                continue
            row = Row(s.t_ns / MS)
            if join or s.t_ns == t_ns:
                x, y = tip
                if s.t_ns != t_ns:
                    f = (s.t_ns - last[0]) / (t_ns - last[0])
                    x = last[1][0] + f * (tip[0] - last[1][0])
                    y = last[1][1] + f * (tip[1] - last[1][1])
                row.mm = scale_mm(bottle, self.p.fall)
                row.down = y > (bottle.y1 + bottle.y2) / 2
                row.ox, row.oy = round(x) - TIP_X, round(y) - TIP_Y
                cx, cy = row.ox - s.x0, row.oy - s.y0
                h, w = s.grey.shape
                if 0 <= cx <= w - STRIP_W and 0 <= cy <= h - STRIP_H:
                    row.grey = s.grey[cy : cy + STRIP_H, cx : cx + STRIP_W]
            self._rows.append(row)
            self._row_ns.append(s.t_ns)
            new += 1
        return new
