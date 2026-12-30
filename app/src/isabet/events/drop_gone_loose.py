"""The LOOSE form of `drop_gone`: candidate A of report 14. Not version 2, not frozen.

    drop_gone.py        tight form = version 2, frozen; the file equals the frozen one
    drop_gone_loose.py  loose form = candidate A, for comparison only

Both ask for the same two things at the same moment. They differ in what the trace may
add up. For every frame there are two changes: against the frame before, and against
the frame after.

- tight: the smaller of the two, and only where both have the same sign,
- loose: that, or the mean of the two (`mean`). The mean keeps more of a faint drop,
  and more of everything else that moves.

Candidate A is a rule and not one set of constants. For every environment that was
left out, the rule chose the settings anew from the others: among 108 for the loose
form, among the 54 of them without the mean for the tight one. On all recordings
together both choose the constants of version 2. These are the defaults here, so
without arguments this finder decides as version 2 does.
"""

from __future__ import annotations

from dataclasses import dataclass

import cv2
import numpy as np

from isabet.events import drop_gone as tight
from isabet.events.drop_fall import G_MM_S2, TIP_X, TIP_Y, background


@dataclass(frozen=True)
class LooseParams(tight.GoneParams):
    mean: bool = False  # add up the mean of the two changes, not the smaller one
    scales: tuple[float, ...] = tight.SCALES  # up to 1.4 or 2.0: slower falls as well


class LooseGoneFinder(tight.GoneFinder):
    """Fed and read like `drop_gone.GoneFinder`; `_trace` and `_new` are its own
    with `mean` and `scales` put in."""

    p: LooseParams

    def __init__(self, params: LooseParams | None = None):
        super().__init__(params or LooseParams())

    def _trace(self, i: int, t0: float) -> float:
        p, f = self.p, self._frames[i]
        q = np.array(p.scales)[:, None, None, None]
        y0 = np.array(tight.HANG_MM)[:, None, None]
        x0 = np.array(tight.SIDE_MM)[:, None]
        slope = np.array(tight.SLOPES)
        shape = np.broadcast_shapes(q.shape, y0.shape, x0.shape, slope.shape)
        light, dark = np.zeros(shape), np.zeros(shape)
        seen = np.zeros(shape, int)
        best, n = 0.0, 0
        for j in range(i + 1, min(i + 1 + p.frames, len(self._frames))):
            g = self._frames[j]
            dt = g.t_ms - t0
            if not p.from_ms <= dt < p.to_ms:
                continue
            n += 1
            if not g.judged:
                continue
            s = dt / 1e3
            y = (y0 + G_MM_S2 / 2 * s**2) / q  # under the tip, mm
            x = x0 + slope * (y - y0 / q)
            row = np.rint(f.oy + TIP_Y + y / f.mm - g.oy - tight.AREA_Y).astype(int)
            col = np.rint(f.ox + TIP_X + x / f.mm - g.ox - tight.AREA_X).astype(int)
            streak = 3 + G_MM_S2 * s / q * 0.010  # its length in 10 ms, mm
            m = abs(np.log(streak[..., None] / np.array(tight.SMEAR_MM))).argmin(-1)
            inside = (
                (row >= 0) & (row < tight.AREA_H) & (col >= 0) & (col < tight.AREA_W)
            )
            m, row, col = np.broadcast_arrays(m, row, col)
            z = np.zeros(shape)
            z[inside] = self._new(j)[m[inside], row[inside], col[inside]]
            light += np.minimum(z, p.cap)
            dark += np.minimum(-z, p.cap)
            seen += inside
            end = inside & (seen >= p.need) & (y <= p.len_mm)
            if end.any():
                best = max(best, float(np.maximum(light, dark)[end].max()) / n**0.5)
        return best

    def _new(self, j: int) -> np.ndarray:
        if not self.p.mean:
            return super()._new(j)
        f = self._frames[j]
        if f.new is None:
            rows = slice(tight.AREA_Y, tight.AREA_Y + tight.AREA_H)
            cols = slice(tight.AREA_X, tight.AREA_X + tight.AREA_W)
            a = tight._smooth(f.grey)
            d = np.zeros((tight.AREA_H, tight.AREA_W), np.float32)
            for o in (self._frames[j - 1], self._frames[j + 1]):
                b = background(a, tight._smooth(o.grey), o.ox - f.ox, o.oy - f.oy)
                d += (a.astype(np.float32) - b)[rows, cols] / 2
            wide = max(3, round(3 / f.mm))
            size = min(255, 2 * round(7.5 / f.mm) + 1)
            f.new = np.empty((len(tight.SMEAR_MM), *d.shape), np.float32)
            for i, h in enumerate(tight.SMEAR_MM):
                v = cv2.blur(d, (wide, max(3, round(h / f.mm))))
                noise = cv2.medianBlur(cv2.convertScaleAbs(v, alpha=16), size)
                b = noise.astype(np.float32) * (1.4826 / 16)
                f.new[i] = v / np.sqrt(b * b + self.p.floor**2)
        return f.new
