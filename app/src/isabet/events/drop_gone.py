"""Finds a drop by two things at the same moment, without a trained model (reference
of the Kotlin port).

1. Gone: something the size of a drop was under the nozzle just before, and is not
   there just after. The frames before and the frames after are laid on the nozzle
   and averaged; what changed in a small box under the tip must stand out from what
   changed beside it and further down.
2. The trace: at that moment something faint starts down a free-fall path. What
   changed against both neighbour frames is divided by the noise around it and
   added up along the path, so no single frame has to stand out.

A drop that is drawn back into the bottle is gone as well: only the trace tells the
two apart. This is version 2: its constants are frozen together. Results depend on
timestamps only.

Like `drop_finder` it looks back when a tip arrives. The first step is cheap and runs
on every frame; the trace is worked out only where the first step says yes, which
changes the work and not the decision.
"""

from __future__ import annotations

import math
from collections import deque
from dataclasses import dataclass

import cv2
import numpy as np

from isabet.contracts import Box
from isabet.events.drop_fall import (
    G_MM_S2,
    STRIP_H,
    STRIP_W,
    TIP_X,
    TIP_Y,
    background,
)
from isabet.events.drop_finder import MS, GreyStrip

# The surroundings of the tip kept from every frame with a known tip, px. The tip is
# NEAR_UP under the top and NEAR_LEFT from the left.
NEAR_H, NEAR_W, NEAR_UP, NEAR_LEFT = 130, 90, 50, 45
SHIFT = 5  # the nozzle is looked for this far from where the tip should be, px

# The part of the search strip the trace is looked for in, px of the strip.
AREA_Y, AREA_H, AREA_X, AREA_W = TIP_Y - 16, 236, TIP_X - 40, 81
FLOW_H = AREA_Y + AREA_H + 24  # rows the motion is taken from


@dataclass(frozen=True)
class GoneParams:
    """Version 2, frozen 2026-12-30."""

    ring_ms: float = 500.0  # how far back strips are kept
    tip_gap_ms: float = 70.0  # two tips this close are joined by a straight line
    min_fps: float = 45.0
    bottle_mm: float = 20.0  # width of the bottle box, gives the scale

    # Gone. The frames before and after a moment, ms from it.
    before_from_ms: float = -135.0
    before_to_ms: float = -12.0
    after_from_ms: float = 70.0
    after_to_ms: float = 170.0
    each: int = 3  # at least this many before, and as many after
    grey: float = 2.0  # grey levels added to the change round the box
    gone: float = 1.25  # change under the tip / change round it must exceed this
    round_ms: float = 34.0  # the strongest of the frames this close counts

    # The trace.
    frame_ms: float = 16.65  # starts are tried every quarter of this
    from_ms: float = 17.5  # frames after the start that count
    to_ms: float = 175.0
    frames: int = 10
    len_mm: float = 60.0
    floor: float = 0.5  # grey levels added to the noise
    cap: float = 5.0  # one frame counts at most this much
    need: int = 3
    score: float = 4.134564399719238  # the sum must exceed this

    quiet_ms: float = 500.0  # moments this close are one drop


# The nozzle the frames are laid on: this high above the tip, this far to each side.
NOZZLE_UP_MM, NOZZLE_SIDE_MM = 11.0, 5.0
# Boxes, mm from the tip: top, bottom (down is positive), left, right.
UNDER = (2.0, 4.5, -1.5, 1.5)
ROUND = ((2.0, 4.5, -4.8, -2.5), (2.0, 4.5, 2.5, 4.8), (6.0, 8.5, -1.5, 1.5))

SCALES = (0.9, 1.0, 1.1)  # the mm scale is uncertain
HANG_MM = (2.0, 3.0, 4.0, 5.0, 6.0)  # height the fall starts from
SIDE_MM = (-2.0, -1.0, 0.0, 1.0, 2.0)
SLOPES = (-0.08, 0.0, 0.08)
SMEAR_MM = (4.5, 6.0, 8.0, 10.5, 13.5)  # a faster drop leaves a longer streak
STARTS = 4  # per frame


@dataclass(frozen=True)
class DropGone:
    """A drop that left the nozzle. Not a probability, not "entered the eye"."""

    release_ns: int  # start of the first trace that was strong enough
    gone: float  # change under the tip / change round it
    score: float  # of the trace


@dataclass
class _Frame:
    """One camera frame up to the newest tip."""

    t_ns: int
    t_ms: float
    mm: float = 0.0  # mm per px; 0: the tip is not known
    ox: int = 0  # search strip origin in the frame, px
    oy: int = 0
    down: bool = False  # the tip is in the lower half of the bottle box
    grey: np.ndarray | None = None  # the search strip
    near: np.ndarray | None = None  # the surroundings of the tip, if it points down
    judged: bool = False  # can be compared with both neighbours
    gone: float = 0.0  # see GoneFinder._gone
    new: np.ndarray | None = None  # see GoneFinder._new


class GoneFinder:
    KEEP_MS = 600.0  # frames this much older than the newest tip are let go

    def __init__(self, params: GoneParams | None = None):
        self.p = params or GoneParams()
        self.reset()

    def reset(self) -> None:
        self._ring: deque[GreyStrip] = deque()
        self._frames: list[_Frame] = []
        self._measured = 0  # frames before this one have their `gone`
        self._decided = 0  # frames before this one are decided
        self._last: tuple[int, tuple[float, float]] | None = None
        self._quiet_ms = -math.inf  # the last moment that was a drop

    def on_strip(self, s: GreyStrip) -> None:
        """Every camera frame, in time order."""
        if self._ring and s.t_ns <= self._ring[-1].t_ns:
            return
        while self._ring and s.t_ns - self._ring[0].t_ns > self.p.ring_ms * MS:
            self._ring.popleft()
        self._ring.append(s)

    def fps(self) -> float:
        t = [s.t_ns for s in self._ring]
        return 1e9 / float(np.median(np.diff(t))) if len(t) > 1 else 0.0

    def on_tip(
        self, t_ns: int, tip: tuple[float, float], bottle: Box
    ) -> list[DropGone]:
        """A filtered tip for the frame at t_ns, with the bottle box it used.

        Returns the drops decided with it: nearly always none.
        """
        last = self._last
        if not self._ring or (last is not None and t_ns <= last[0]):
            return []
        new = self._add(t_ns, tip, bottle)
        self._last = (t_ns, tip)
        fr, now = self._frames, self._ring[-1].t_ns
        if self.fps() >= self.p.min_fps:
            for i in range(max(1, len(fr) - new - 1), len(fr) - 1):
                around = fr[i - 1 : i + 2]
                fr[i].judged = (
                    fr[i].down
                    and all(f.grey is not None for f in around)
                    and now - around[0].t_ns <= self.p.ring_ms * MS
                )
        return self._advance(t_ns / MS)

    def flush(self) -> list[DropGone]:
        """The recording is over: what is still undecided."""
        return self._advance(math.inf)

    def _add(self, t_ns: int, tip: tuple[float, float], bottle: Box) -> int:
        """One frame per waiting strip up to t_ns; between two tips a straight line."""
        last = self._last
        join = last is not None and t_ns - last[0] <= self.p.tip_gap_ms * MS
        middle = (bottle.y1 + bottle.y2) / 2
        side = max(20.0, min(bottle.x2 - bottle.x1, bottle.y2 - bottle.y1))
        new = 0
        for s in self._ring:
            if s.t_ns > t_ns or (last is not None and s.t_ns <= last[0]):
                continue
            f = _Frame(s.t_ns, s.t_ns / MS)
            if join or s.t_ns == t_ns:
                x, y = tip
                if s.t_ns != t_ns:
                    k = (s.t_ns - last[0]) / (t_ns - last[0])
                    x = last[1][0] + k * (tip[0] - last[1][0])
                    y = last[1][1] + k * (tip[1] - last[1][1])
                f.mm = self.p.bottle_mm / side
                f.down = y > middle
                f.ox, f.oy = round(x) - TIP_X, round(y) - TIP_Y
                cx, cy = f.ox - s.x0, f.oy - s.y0
                h, w = s.grey.shape
                if 0 <= cx <= w - STRIP_W and 0 <= cy <= h - STRIP_H:
                    f.grey = s.grey[cy : cy + STRIP_H, cx : cx + STRIP_W]
                if tip[1] > middle:
                    f.near = near(s, round(x), round(y))
            self._frames.append(f)
            new += 1
        return new

    def _advance(self, now: float) -> list[DropGone]:
        """All frames up to now (ms) are there: what they decide."""
        p, fr, out = self.p, self._frames, []
        while self._measured < len(fr):
            f = fr[self._measured]
            if f.t_ms + p.after_to_ms > now:
                break
            f.gone = self._gone(self._measured)
            self._measured += 1
        while self._decided < len(fr):
            f = fr[self._decided]
            if f.t_ms + p.round_ms + p.after_to_ms > now:
                break
            for j in reversed(range(STARTS)):
                t0 = f.t_ms - j / STARTS * p.frame_ms
                gone = max(
                    (g.gone for g in fr if abs(g.t_ms - t0) <= p.round_ms), default=0
                )
                if not f.mm or gone <= p.gone:
                    continue
                score = self._trace(self._decided, t0)
                if score <= p.score:
                    continue
                if t0 - self._quiet_ms > p.quiet_ms:
                    out.append(DropGone(round(t0 * MS), gone, score))
                self._quiet_ms = t0
            self._decided += 1
        while self._decided and fr[0].t_ms < now - self.KEEP_MS:
            del fr[0]
            self._measured -= 1
            self._decided -= 1
        return out

    def _gone(self, j: int) -> float:
        """How much more changed under the tip than round it, from before frame j to
        after it; 0 when it cannot be measured. Whole numbers up to the last step."""
        p, f = self.p, self._frames[j]
        if f.near is None:
            return 0.0
        old, late = [], []
        for g in self._frames:
            if g.near is None:
                continue
            if p.before_from_ms <= g.t_ms - f.t_ms <= p.before_to_ms:
                old.append(g.near)
            elif p.after_from_ms <= g.t_ms - f.t_ms <= p.after_to_ms:
                late.append(g.near)
        if min(len(old), len(late)) < p.each:
            return 0.0
        up = min(NEAR_UP - SHIFT - 1, round(NOZZLE_UP_MM / f.mm))
        side = min(NEAR_LEFT - SHIFT - 1, round(NOZZLE_SIDE_MM / f.mm))
        by = shifts(f.near, old + late, up, side)
        a, b = (
            np.sum([moved(g, dx, dy) for g, (dx, dy) in zip(s, d, strict=True)], 0)
            for s, d in ((old, by[: len(old)]), (late, by[len(old) :]))
        )
        change = abs(a * len(late) - b * len(old))
        x = NEAR_LEFT + round(float(np.median([-dx for dx, _ in by])))
        y = NEAR_UP + round(float(np.median([-dy for _, dy in by])))

        def mean(box: tuple[float, float, float, float]) -> float | None:
            y0, y1, x0, x1 = (round(v / f.mm) for v in box)
            c = change[y + y0 : y + y1 + 1, max(0, x + x0) : max(0, x + x1 + 1)]
            return int(c.sum()) / (c.size * len(old) * len(late)) if c.size else None

        about = [mean(box) for box in ROUND]
        under = mean(UNDER)
        if under is None or None in about:
            return 0.0
        return under / (max(about) + p.grey)

    def _trace(self, i: int, t0: float) -> float:
        """The best sum along a fall that starts at t0 (ms) at the tip of frame i."""
        p, f = self.p, self._frames[i]
        q = np.array(SCALES)[:, None, None, None]
        y0 = np.array(HANG_MM)[:, None, None]
        x0 = np.array(SIDE_MM)[:, None]
        slope = np.array(SLOPES)
        shape = (len(SCALES), len(HANG_MM), len(SIDE_MM), len(SLOPES))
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
            row = np.rint(f.oy + TIP_Y + y / f.mm - g.oy - AREA_Y).astype(int)
            col = np.rint(f.ox + TIP_X + x / f.mm - g.ox - AREA_X).astype(int)
            streak = 3 + G_MM_S2 * s / q * 0.010  # its length in 10 ms, mm
            m = abs(np.log(streak[..., None] / np.array(SMEAR_MM))).argmin(-1)
            inside = (row >= 0) & (row < AREA_H) & (col >= 0) & (col < AREA_W)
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
        """What is in frame j and in neither neighbour, against the noise round it.

        SMEAR_MM x AREA_H x AREA_W: smoothed over a streak of each length.
        """
        f = self._frames[j]
        if f.new is None:
            a = _smooth(f.grey)
            d1, d2 = (
                (
                    a.astype(np.int16)
                    - background(a, _smooth(o.grey), o.ox - f.ox, o.oy - f.oy)
                )[AREA_Y : AREA_Y + AREA_H, AREA_X : AREA_X + AREA_W]
                for o in (self._frames[j - 1], self._frames[j + 1])
            )
            low = np.sign(d1) * np.minimum(abs(d1), abs(d2))
            d = np.where(d1 * d2 > 0, low, 0).astype(np.float32)
            wide = max(3, round(3 / f.mm))
            size = min(255, 2 * round(7.5 / f.mm) + 1)
            f.new = np.empty((len(SMEAR_MM), AREA_H, AREA_W), np.float32)
            for i, h in enumerate(SMEAR_MM):
                v = cv2.blur(d, (wide, max(3, round(h / f.mm))))
                noise = cv2.medianBlur(cv2.convertScaleAbs(v, alpha=16), size)
                b = noise.astype(np.float32) * (1.4826 / 16)
                f.new[i] = v / np.sqrt(b * b + self.p.floor**2)
        return f.new


def near(s: GreyStrip, x: int, y: int) -> np.ndarray | None:
    """The surroundings of a tip at (x, y) in the frame, black where the strip ends;
    None: too much of them is cut off."""
    left, top = x - NEAR_LEFT - s.x0, y - NEAR_UP - s.y0
    h, w = s.grey.shape
    r0, r1 = max(0, -top), min(NEAR_H, h - top)
    c0, c1 = max(0, -left), min(NEAR_W, w - left)
    if r1 - r0 <= 100 or c1 - c0 <= 60:
        return None
    out = np.zeros((NEAR_H, NEAR_W), np.uint8)
    out[r0:r1, c0:c1] = s.grey[top + r0 : top + r1, left + c0 : left + c1]
    return out


def shifts(
    ref: np.ndarray, others: list[np.ndarray], up: int, side: int
) -> list[tuple[int, int]]:
    """How far (dx, dy) the nozzle of `ref` has moved in each of the others.

    The part of `ref` that is `up` px above the tip and `side` px to both sides is
    looked for up to SHIFT px away: the normalized cross-correlation, first best row
    by row. In whole numbers, so every platform finds the same place.
    """
    part = ref[NEAR_UP - up : NEAR_UP, NEAR_LEFT - side : NEAR_LEFT + side + 1]
    t = part.ravel().astype(np.float64)
    out = []
    for o in others:
        area = o[
            NEAR_UP - up - SHIFT : NEAR_UP + SHIFT,
            NEAR_LEFT - side - SHIFT : NEAR_LEFT + side + 1 + SHIFT,
        ].astype(np.float64)
        v = np.lib.stride_tricks.sliding_window_view(area, part.shape)
        v = v.reshape(-1, t.size)
        total = v.sum(1)
        spread = t.size * (v * v).sum(1) - total * total
        like = t.size * (v @ t) - total * t.sum()
        like = np.divide(like, np.sqrt(spread), out=np.zeros(len(v)), where=spread > 0)
        dy, dx = divmod(int(like.argmax()), 2 * SHIFT + 1)
        out.append((dx - SHIFT, dy - SHIFT))
    return out


def moved(im: np.ndarray, dx: int, dy: int) -> np.ndarray:
    """im, taken back by (dx, dy); the edge is repeated."""
    ys = np.clip(np.arange(NEAR_H) + dy, 0, NEAR_H - 1)
    xs = np.clip(np.arange(NEAR_W) + dx, 0, NEAR_W - 1)
    return im[ys[:, None], xs].astype(np.int64)


def _smooth(grey: np.ndarray) -> np.ndarray:
    return cv2.GaussianBlur(np.ascontiguousarray(grey[:FLOW_H]), (3, 3), 0)
