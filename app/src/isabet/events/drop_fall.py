"""Falling-drop spots and the free-fall fit, without a trained model.

`spots` removes the local head and background motion between neighbouring
frames and returns the small spots that are in the middle frame only; `falls`
keeps the spots that follow ONE free-fall curve starting at the bottle tip. All
times come from timestamps, never from frame counts.

This is the reference for the Kotlin port (mobile/core, package drop); the two
are held together by tools/make_drop_fixture.py and DropFixtureTest.

A probability is never produced here: a fall seen under the tip does not say
that the drop entered the eye.
"""

from __future__ import annotations

import math
from collections.abc import Sequence
from dataclasses import dataclass, field

import cv2
import numpy as np

from isabet.contracts import Box

G_MM_S2 = 9810.0
# A search strip is STRIP_W wide with the tip at (TIP_X, TIP_Y), upright frame px.
TIP_X, TIP_Y = 80, 30
STRIP_W, STRIP_H = 160, 310


@dataclass(frozen=True)
class FallParams:
    """The method's own constants, measured on recordings and frozen."""

    len_mm: float = 45.0  # searched length under the tip
    half_mm: float = 5.0  # searched half width
    bottle_mm: float = 22.0  # width of the bottle box, gives the scale
    thr: float = 5.0  # grey levels above the motion-compensated background
    edge: float = 0.35  # extra threshold per grey level/px of background gradient
    x_mm: float = 1.5  # sideways scatter around the drop's own vertical
    fit_mm: float = 1.2  # largest distance from the free-fall curve
    need: int = 3  # spots on the curve
    span_ms: float = 160.0  # longest fall looked at
    gap_ms: float = 40.0  # longest time between two spots of one fall
    g_lo: float = 0.65  # the mm scale is uncertain, so is the apparent g
    g_hi: float = 1.45
    many: int = 8  # more spots than this in one frame: something large moves
    busy: float = 0.25  # share of changed pixels above which a frame is not judged


@dataclass(frozen=True)
class Spot:
    y_mm: float  # under the tip
    x_mm: float  # beside the tip
    contrast: float
    frame_y_mm: float  # in the frame
    frame_x_mm: float


@dataclass
class Row:
    """One camera frame with a known tip, or a frame without one (grey is None)."""

    t_ms: float
    mm: float = 0.0  # mm per px
    ox: int = 0  # strip origin in the frame, px
    oy: int = 0
    down: bool = False  # the tip is in the lower half of the bottle box
    grey: np.ndarray | None = None
    spots: list[Spot] = field(default_factory=list)


@dataclass(frozen=True)
class Fall:
    first: int  # row indices
    last: int
    release_ms: float
    fit_mm: float
    n: int


_dis = None


def flow(a: np.ndarray, c: np.ndarray) -> np.ndarray:
    """Smooth motion from a to c: DIS optical flow, then a coarse median (8 px grid)."""
    global _dis
    if _dis is None:
        _dis = cv2.DISOpticalFlow_create(cv2.DISOPTICAL_FLOW_PRESET_FAST)
    h, w = a.shape
    f = cv2.resize(
        _dis.calc(a, c, None), (w // 8, h // 8), interpolation=cv2.INTER_AREA
    )
    return np.dstack([cv2.medianBlur(f[..., i].copy(), 5) for i in (0, 1)])


def background(a: np.ndarray, b: np.ndarray, dx: int, dy: int) -> np.ndarray:
    """Neighbour b as it would look from frame a. (dx, dy): b's origin less a's.

    Follows smooth local motion only; a drop is too small to steer it. The flow
    is used only where the wide surroundings (a median, so not the drop itself)
    need it: on a plain wall it would otherwise follow the drop and erase it.
    """
    h, w = a.shape
    shift = np.float32([[1, 0, dx], [0, 1, dy]])
    c = cv2.warpAffine(b, shift, (w, h), borderMode=cv2.BORDER_REPLICATE)
    f = cv2.resize(flow(a, c), (w, h), interpolation=cv2.INTER_LINEAR)
    yy, xx = np.mgrid[0:h, 0:w].astype(np.float32)
    v = cv2.remap(
        c,
        xx + f[..., 0],
        yy + f[..., 1],
        cv2.INTER_LINEAR,
        borderMode=cv2.BORDER_REPLICATE,
    )
    e0, e1 = (cv2.medianBlur(cv2.absdiff(a, x), 41) for x in (c, v))
    return np.where(e0 <= e1 + 1, c, v)


def spots(cur: Row, prev: Row, nxt: Row, p: FallParams) -> list[Spot]:
    """The spots present in `cur` but in neither neighbour."""
    k = cur.mm
    h = int(min(p.len_mm / k, STRIP_H - TIP_Y - 1))
    if h < 15:
        return []
    rows = min(STRIP_H, TIP_Y + h + 24)

    def smooth(s: np.ndarray) -> np.ndarray:
        return cv2.GaussianBlur(np.ascontiguousarray(s[:rows]), (3, 3), 0)

    a8 = smooth(cur.grey)
    bg = [
        background(a8, smooth(r.grey), r.ox - cur.ox, r.oy - cur.oy).astype(np.float32)
        for r in (prev, nxt)
    ]
    a = a8.astype(np.float32)
    d1, d2 = a - bg[0], a - bg[1]
    m = np.where(d1 * d2 > 0, np.minimum(abs(d1), abs(d2)), 0)
    grad = np.maximum.reduce(
        [
            np.hypot(
                cv2.Sobel(b, cv2.CV_32F, 1, 0, scale=0.125),
                cv2.Sobel(b, cv2.CV_32F, 0, 1, scale=0.125),
            )
            for b in bg
        ]
    )
    grad = cv2.dilate(grad, np.ones((3, 3), np.uint8))
    half = int(p.half_mm / k)
    x0 = max(0, TIP_X - half)
    m = m[TIP_Y : TIP_Y + h, x0 : TIP_X + half + 1]
    grad = grad[TIP_Y : TIP_Y + h, x0 : TIP_X + half + 1]
    on = m > np.maximum(p.thr, 4 * float(np.median(m))) + p.edge * grad
    if on.mean() > p.busy:
        return []
    n, _, st, ce = cv2.connectedComponentsWithStats(on.astype(np.uint8), connectivity=8)
    out = []
    for i in range(1, n):
        left, top, pw, ph, area = (int(v) for v in st[i])
        w, hh = pw * k, ph * k
        cx, cy = float(ce[i][0]), float(ce[i][1])
        y = cy * k
        # A faster drop leaves a longer streak.
        tallest = 6 + math.sqrt(2 * G_MM_S2 * max(y, 1)) * 0.034
        if (
            area >= 5
            and 0.7 <= w <= 6.5
            and 0.8 <= hh <= tallest
            and hh >= 0.5 * w
            and y > 1.5
        ):
            out.append(
                Spot(
                    y,
                    (cx + x0 - TIP_X) * k,
                    float(m[top : top + ph, left : left + pw].max()),
                    (cur.oy + TIP_Y + cy) * k,
                    (cur.ox + x0 + cx) * k,
                )
            )
    return out if len(out) <= p.many else []


def fit(pts: Sequence[tuple[float, float]], p: FallParams) -> tuple[float, float]:
    """Best y = g/2 (t - t0)^2 through (t s, y mm): (worst distance mm, t0 s)."""
    t = np.array([a for a, _ in pts])
    y = np.array([b for _, b in pts])
    best = (9e9, 0.0)
    for g in G_MM_S2 * (p.g_lo + (p.g_hi - p.g_lo) * np.linspace(0, 1, 9)):
        c = float(np.mean(t - np.sqrt(2 * np.maximum(y, 0.1) / g)))
        for t0 in c + np.arange(-0.006, 0.0061, 0.001):
            if t0 >= t[0]:
                continue
            e = float(np.max(abs(y - 0.5 * g * (t - t0) ** 2)))
            if e < best[0]:
                best = (e, float(t0))
    return best


def _longest(rows: Sequence[Row], i: int, p: FallParams) -> Fall | None:
    """The longest fall whose first spot is in row i; heights from row i's tip."""
    k = rows[i].mm
    tip_y = (rows[i].oy + TIP_Y) * k
    hit: Fall | None = None

    def height(n: int, s: Spot) -> float:
        return s.frame_y_mm / rows[n].mm * k - tip_y

    def follows(j: int, q: Spot, n: int, b: Spot, start: Spot) -> bool:
        """b in row n can come after q in row j on a fall that began at start."""
        dt = (rows[n].t_ms - rows[j].t_ms) / 1000
        y0, y1 = height(j, q), height(n, b)
        if y1 <= y0 + 1 or y0 <= 0:
            return False
        step = math.sqrt(2 * y1 / G_MM_S2) - math.sqrt(2 * y0 / G_MM_S2)
        return (
            0.65 * dt - 0.003 <= step <= 1.35 * dt + 0.003
            and abs(b.frame_x_mm / rows[n].mm * k - start.frame_x_mm) <= p.x_mm
            and 1 / 3.5 <= b.contrast / q.contrast <= 3.5
        )

    def go(tr: list[tuple[int, Spot]]) -> None:
        nonlocal hit
        j, q = tr[-1]
        if len(tr) >= p.need:
            e, t0 = fit([(rows[a].t_ms / 1000, height(a, b)) for a, b in tr], p)
            if e > p.fit_mm or rows[j].t_ms - t0 * 1000 > p.span_ms:
                return
            if hit is None or len(tr) > hit.n:
                hit = Fall(i, j, t0 * 1000, e, len(tr))
        for n in range(j + 1, len(rows)):
            if (rows[n].t_ms - rows[j].t_ms) / 1000 > p.gap_ms / 1000:
                break
            for b in rows[n].spots:
                if follows(j, q, n, b, tr[0][1]):
                    go([*tr, (n, b)])

    for b in rows[i].spots:
        go([(i, b)])
    return hit


def falls(rows: Sequence[Row], p: FallParams) -> list[Fall]:
    """The longest fall starting at each row that has one."""
    found = (_longest(rows, i, p) for i in range(len(rows)))
    return [f for f in found if f]


def scale_mm(bottle: Box, p: FallParams) -> float:
    """mm per px from the bottle box: its shorter side is the bottle's width."""
    w, h = bottle.x2 - bottle.x1, bottle.y2 - bottle.y1
    return p.bottle_mm / max(20.0, min(w, h))
