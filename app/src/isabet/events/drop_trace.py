"""Finds a drop by two things that happen together (reference of the Kotlin port).

1. The sign: a drop hangs from the nozzle for a while and is gone a frame or two
   later. A small network (`HangModel`) reads the length of the hanging drop from
   every frame with a known tip.
2. The trace: at that moment something faint starts down a free-fall path. What
   changed against both neighbour frames is divided by the noise around it and
   added up along the path, so no single frame has to stand out.

A drop is reported only when the sign is there and the trace, looked for only
round that moment, is strong enough. This is version 1: its constants and its
weights are frozen together. Results depend on timestamps only.

Like `drop_finder` it looks back when a tip arrives. A sign is over 0.5 s after
its last frame, so a report comes more than half a second after the drop fell.
"""

from __future__ import annotations

import math
import struct
from collections import deque
from dataclasses import dataclass
from pathlib import Path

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

# The picture the network sees: LOOK_H x LOOK_W px of LOOK_MM, from 4 mm above
# the tip to 9.2 mm under it.
LOOK_H, LOOK_W, LOOK_MM = 40, 30, 0.33
LOOK_UP_MM, LOOK_LEFT_MM = 4.0, 4.95
# It is cut from the strip in two steps: this many px round the tip first.
NEAR_H, NEAR_W, NEAR_UP, NEAR_LEFT = 130, 90, 50, 45

# The part of the search strip the trace is looked for in, px of the strip.
AREA_Y, AREA_H, AREA_X, AREA_W = TIP_Y - 16, 236, TIP_X - 40, 81
FLOW_H = AREA_Y + AREA_H + 24  # rows the motion is taken from


@dataclass(frozen=True)
class TraceParams:
    """Version 1, frozen 2026-12-30."""

    ring_ms: float = 500.0  # how far back strips are kept
    tip_gap_ms: float = 70.0  # two tips this close are joined by a straight line
    min_fps: float = 45.0
    bottle_mm: float = 20.0  # width of the bottle box, gives the scale

    # The sign. A length is the sum of four "longer than 1, 2, 3, 4 mm".
    before_ms: float = 101.0  # length before: the median back to here ...
    before_n: int = 5  # ... of at least this many frames
    after_from_ms: float = 24.0  # length after: the median from here ...
    after_to_ms: float = 76.0  # ... to here
    after_n: int = 2
    sign: float = 1.5841312501579523  # before less after must exceed this
    quiet_ms: float = 500.0  # frames this close are one sign; the strongest counts
    gone_from_ms: float = 85.0  # the moment it was gone is looked for from here ...
    gone_to_ms: float = 110.0  # ... to here round the strongest frame
    gone_ms: float = 8.0  # after the strongest frame, if it is not found

    # Where the trace may start, round the moment the drop was gone.
    start_ms: float = -32.825
    window_ms: float = 40.0

    # The trace.
    frame_ms: float = 16.65  # starts are tried every quarter of this
    from_ms: float = 17.5  # frames after the start that count
    to_ms: float = 175.0
    frames: int = 10
    len_mm: float = 45.0
    floor: float = 2.0  # grey levels added to the noise
    cap: float = 10.0  # one frame counts at most this much
    need: int = 3
    score: float = 0.9460142850875854  # the sum must exceed this


SCALES = (0.9, 1.0, 1.1)  # the mm scale is uncertain
HANG_MM = (2.0, 3.0, 4.0, 5.0, 6.0)  # height the fall starts from
SIDE_MM = (-2.0, -1.0, 0.0, 1.0, 2.0)
SLOPES = (-0.08, 0.0, 0.08)
SMEAR_MM = (4.5, 6.0, 8.0, 10.5, 13.5)  # a faster drop leaves a longer streak
STARTS = 4  # per frame


class HangModel:
    """Length of the drop at the nozzle: the mean of a few small networks.

    Each: 4 times (3 x 3 convolution, group norm, ReLU) with the size halved after
    the 1st, 2nd and 4th, then two full layers and four sigmoids.
    """

    MAGIC = b"ISDROP01"

    def __init__(self, nets: list[list[np.ndarray]]):
        self.nets = nets

    @classmethod
    def load(cls, path: Path | str) -> HangModel:
        """Little endian: MAGIC, number of networks, then per network its five
        widths and its float32 weights and offsets, layer by layer."""
        data = Path(path).read_bytes()
        if data[:8] != cls.MAGIC:
            raise ValueError(f"{path}: not a hanging-drop model")
        (count,) = struct.unpack_from("<i", data, 8)
        at, nets = 12, []
        for _ in range(count):
            widths = struct.unpack_from("<5i", data, at)
            at += 20
            net = []
            for shape in cls.shapes(widths):
                n = math.prod(shape)
                net.append(np.frombuffer(data, "<f4", n, at).reshape(shape))
                at += 4 * n
            nets.append(net)
        if at != len(data):
            raise ValueError(f"{path}: {len(data) - at} bytes left over")
        return cls(nets)

    @staticmethod
    def shapes(widths: tuple[int, ...]) -> list[tuple[int, ...]]:
        c1, c2, c3, c4, f = widths
        out: list[tuple[int, ...]] = []
        for a, b in ((1, c1), (c1, c2), (c2, c3), (c3, c4)):
            out += [(b, a, 3, 3), (b,), (b,), (b,)]
        flat = c4 * (LOOK_H // 8) * (LOOK_W // 8)
        return [*out, (f, flat), (f,), (4, f), (4,)]

    def lengths(self, looks: np.ndarray) -> np.ndarray:
        """n x LOOK_H x LOOK_W grey pictures -> n lengths, 0..4."""
        x = looks.astype(np.float32)
        mean = x.mean((1, 2), keepdims=True)
        x = (x - mean) / (x.std((1, 2), ddof=1, keepdims=True) + 6)
        out = np.zeros(len(x))
        for net in self.nets:
            y = x[:, None]
            for i in range(4):
                y = _relu_norm(
                    _conv(y, net[4 * i], net[4 * i + 1]), *net[4 * i + 2 : 4 * i + 4]
                )
                if i != 2:
                    y = _halve(y)
            y = np.maximum(y.reshape(len(y), -1) @ net[16].T + net[17], 0)
            z = (y @ net[18].T + net[19]).astype(np.float64)
            out += (1 / (1 + np.exp(-z))).sum(1)
        return out / len(self.nets)


def _conv(x: np.ndarray, w: np.ndarray, b: np.ndarray) -> np.ndarray:
    p = np.pad(x, ((0, 0), (0, 0), (1, 1), (1, 1)))
    v = np.lib.stride_tricks.sliding_window_view(p, (3, 3), axis=(2, 3))
    return np.moveaxis(np.tensordot(v, w, ((1, 4, 5), (1, 2, 3))) + b, 3, 1)


def _relu_norm(x: np.ndarray, gain: np.ndarray, offset: np.ndarray) -> np.ndarray:
    n, c, h, w = x.shape
    g = x.reshape(n, 4, -1)
    g = (g - g.mean(2, keepdims=True)) / np.sqrt(g.var(2, keepdims=True) + 1e-5)
    y = g.reshape(n, c, h, w) * gain[:, None, None] + offset[:, None, None]
    return np.maximum(y, 0)


def _halve(x: np.ndarray) -> np.ndarray:
    n, c, h, w = x.shape
    h, w = h // 2, w // 2
    return x[:, :, : 2 * h, : 2 * w].reshape(n, c, h, 2, w, 2).max((3, 5))


def look(s: GreyStrip, x: int, y: int, mm: float) -> np.ndarray | None:
    """The network's picture for a tip at (x, y) in the frame; None: cut off."""
    left, top = x - NEAR_LEFT - s.x0, y - NEAR_UP - s.y0
    h, w = s.grey.shape
    r0, r1 = max(0, -top), min(NEAR_H, h - top)
    c0, c1 = max(0, -left), min(NEAR_W, w - left)
    if r1 - r0 <= 100 or c1 - c0 <= 60:
        return None
    near = np.zeros((NEAR_H, NEAR_W), np.uint8)
    near[r0:r1, c0:c1] = s.grey[top + r0 : top + r1, left + c0 : left + c1]
    if mm <= 0.28:
        near = cv2.GaussianBlur(near, (0, 0), 0.45 * LOOK_MM / mm)
    ys = NEAR_UP + ((np.arange(LOOK_H) + 0.5) * LOOK_MM - LOOK_UP_MM) / mm
    xs = NEAR_LEFT + ((np.arange(LOOK_W) + 0.5) * LOOK_MM - LOOK_LEFT_MM) / mm
    return cv2.remap(
        near,
        np.tile(np.float32(xs), (LOOK_H, 1)),
        np.tile(np.float32(ys)[:, None], (1, LOOK_W)),
        cv2.INTER_LINEAR,
    )


@dataclass(frozen=True)
class Sign:
    """A hanging drop that was there and then was not. `drop` says if it fell.

    Not a probability, not "entered the eye".
    """

    gone_ns: int  # the moment it was gone
    release_ns: int  # start of the strongest trace round that moment
    before: float  # its length before, 0..4
    after: float
    score: float  # of the trace
    drop: bool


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
    judged: bool = False  # can be compared with both neighbours
    new: np.ndarray | None = None  # see TraceFinder._new


@dataclass
class _Look:
    """The hanging drop in one frame."""

    t_ms: float
    length: float
    down: bool
    before: float = 0.0
    after: float = 0.0

    @property
    def change(self) -> float:
        return self.before - self.after


class TraceFinder:
    KEEP_MS = 600.0  # frames this much older than any still in use are let go

    def __init__(self, model: HangModel, params: TraceParams | None = None):
        self.model = model
        self.p = params or TraceParams()
        self.reset()

    def reset(self) -> None:
        self._ring: deque[GreyStrip] = deque()
        self._frames: list[_Frame] = []
        self._looks: list[_Look] = []
        self._next = 0  # the first look without its `before` and `after`
        self._last: tuple[int, tuple[float, float]] | None = None
        self._peak: _Look | None = None  # the strongest look of the open sign
        self._over_ms = 0.0  # the last look of the open sign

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

    def on_tip(self, t_ns: int, tip: tuple[float, float], bottle: Box) -> list[Sign]:
        """A filtered tip for the frame at t_ns, with the bottle box it used.

        Returns the signs that are over with it: nearly always none.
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

    def flush(self) -> list[Sign]:
        """The recording is over: the signs still open."""
        return self._advance(math.inf)

    def _add(self, t_ns: int, tip: tuple[float, float], bottle: Box) -> int:
        """One frame per waiting strip up to t_ns; between two tips a straight line."""
        last = self._last
        join = last is not None and t_ns - last[0] <= self.p.tip_gap_ms * MS
        middle = (bottle.y1 + bottle.y2) / 2
        side = max(20.0, min(bottle.x2 - bottle.x1, bottle.y2 - bottle.y1))
        new, at, looks = 0, [], []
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
                picture = look(s, round(x), round(y), f.mm)
                if picture is not None:
                    at.append(f.t_ms)
                    looks.append(picture)
            self._frames.append(f)
            new += 1
        if looks:
            down = tip[1] > middle
            for t, v in zip(at, self.model.lengths(np.array(looks)), strict=True):
                self._looks.append(_Look(t, float(v), down))
        return new

    def _advance(self, now: float) -> list[Sign]:
        """All frames up to now (ms) are there: the signs that are over."""
        p, out = self.p, []
        while self._next < len(self._looks):
            k = self._looks[self._next]
            if k.t_ms + p.after_to_ms > now:
                break
            self._next += 1
            if not self._measure(k) or k.change <= p.sign:
                continue
            if self._peak and k.t_ms - self._over_ms > p.quiet_ms:
                out.append(self._end())
            if self._peak is None or k.change > self._peak.change:
                self._peak = k
            self._over_ms = k.t_ms
        if self._peak and self._over_ms + p.quiet_ms + p.after_to_ms <= now:
            out.append(self._end())
        self._let_go(now)
        return out

    def _measure(self, k: _Look) -> bool:
        """The hanging drop's length before and after k."""
        p = self.p
        old, late = [], []
        for o in self._looks:
            if not o.down:
                continue
            if k.t_ms - p.before_ms <= o.t_ms <= k.t_ms:
                old.append(o.length)
            elif k.t_ms + p.after_from_ms <= o.t_ms < k.t_ms + p.after_to_ms:
                late.append(o.length)
        if len(old) < p.before_n or len(late) < p.after_n:
            return False
        k.before, k.after = float(np.median(old)), float(np.median(late))
        return True

    def _end(self) -> Sign:
        """The open sign is over: was there a trace?"""
        p, k = self.p, self._peak
        self._peak = None
        gone = self._gone(k)
        middle = gone + p.start_ms
        score, release = 0.0, gone
        for i, f in enumerate(self._frames):
            for j in range(STARTS):
                t0 = f.t_ms - j / STARTS * p.frame_ms
                if f.mm and middle - p.window_ms <= t0 <= middle + p.window_ms:
                    s = self._trace(i, t0)
                    if s > score:
                        score, release = s, t0
        return Sign(
            round(gone * MS),
            round(release * MS),
            k.before,
            k.after,
            score,
            score > p.score,
        )

    def _gone(self, k: _Look) -> float:
        """When the length fell through the middle, and stayed under it (ms)."""
        p, half = self.p, (k.before + k.after) / 2
        near = [
            o
            for o in self._looks
            if k.t_ms - p.gone_from_ms < o.t_ms < k.t_ms + p.gone_to_ms
        ]
        for a, b, c in zip(near, near[1:], near[2:], strict=False):
            if a.length > half and b.length <= half and c.length <= half:
                return (a.t_ms + b.t_ms) / 2
        return k.t_ms + p.gone_ms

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

    def _let_go(self, now: float) -> None:
        old = min(now, self._peak.t_ms if self._peak else now) - self.KEEP_MS
        while len(self._frames) > 2 and self._frames[0].t_ms < old:
            del self._frames[0]
        while self._next and self._looks[0].t_ms < old:
            del self._looks[0]
            self._next -= 1


def _smooth(grey: np.ndarray) -> np.ndarray:
    return cv2.GaussianBlur(np.ascontiguousarray(grey[:FLOW_H]), (3, 3), 0)
