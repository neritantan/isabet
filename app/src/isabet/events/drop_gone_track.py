"""Version 3 of the gone finder: version 2 (`drop_gone`) unchanged, fed through the
tip gaps by following the bottle itself.

The phone does not hand every frame's tip to the drop finder. The tip filter holds tips
back while it settles, and a late bottle box means no tip at all. Version 2 knows
nothing about the frames in such a gap. In exam2, all six drops it missed fell in a gap.
With the true nozzle in those frames, the same frozen code found all six.

So when no tip has come for longer than version 2 joins (`tip_gap_ms`), the nozzle is
followed through the strips, frame by frame:

- The patch followed is the bottle `patch_up_mm` above the last tip and `patch_side_mm`
  to each side, so a hanging drop is never in it. It ends a frame's step below the top
  of the strip; at least `patch_min_mm` of it must fit.
- In every frame the match must be clearly good (`good`). It must also be unique: no
  other peak within `unique` of it, unless that peak is closer than `agree_side_mm`. And
  it must be at most `step_mm` from the last place. Otherwise there is no tip, and the
  finder hears nothing more until the next real tip. The same happens when the nozzle
  leaves the strip: in a long gap the strips stay round the last raw tip.
- The tip moves with the patch. The tip model sometimes puts the tip on a hanging drop.
  So the tip's place on the bottle is the median of the tips in the `median_ms` before
  the gap.

What happens after a drop never takes it back. Version 2 reports a drop as soon as it
has the frames it needs, real or followed. What can stop a drop is only in those frames,
from `before_ms` before the release to `after_ms` after it:

- **Lost:** the following stopped in them, after it had given a tip there.
- **Disagree:** the next real tip is not where the bottle was followed: more than
  `agree_side_mm` sideways or `agree_along_mm` along the bottle (a tip may move onto or
  off a hanging drop). It stops the drops not reported yet.
- **Jump:** between two real tips that version 2 joins, the tip moved against the bottle
  by more than the same limits. A tip that jumps while the picture under it does not move
  is not "something is gone".
- **Same spot:** in the frames version 2 looks at after the release, the nozzle patch of
  every frame before it must be found clearly (`good`), where the tip says (the same
  limits); the median over all of them must be the same size within `size`, and at most
  `still_mm` away in the picture. A bottle that
  moves towards the camera makes a hanging drop look changed (exam2, recording B,
  120.9 s), and so does a bottle moving across the background (B, 119.4 and 120.3 s).

Known gaps, both without an example in the recordings:

- A drop stopped here still counts inside version 2, which then stays quiet for
  `quiet_ms` (500 ms). A real drop in that half second is not reported.
- A drop reported with followed tips is not taken back when the next real tip
  disagrees with the followed place.

The timer: `on_no_tip`, for a frame that was looked at and has no tip, as in the
Android version 2. Without it a drop would wait for the next tip. A caller without it
gets the same drops, only later: the next tip then follows the frames before it.

Every match and size is worked out with whole numbers, and the rest in one fixed order,
so that the Android port gives the same decisions to the last bit. Results depend on
timestamps only.
"""

from __future__ import annotations

import math
from collections import deque
from dataclasses import dataclass, field

import numpy as np
from numpy.lib.stride_tricks import sliding_window_view

from isabet.contracts import Box
from isabet.events.drop_finder import MS, GreyStrip
from isabet.events.drop_gone import DropGone, GoneFinder, GoneParams


@dataclass(frozen=True)
class TrackParams:
    """Version 3: version 2 and these. From the exam2 proof and the tip delays measured
    on the phone; `still_mm` from exam2 recording B."""

    keep_ms: float = 1500.0  # strips and tips kept for following and checking
    # A frame this much older than the newest one has had its tip, if any: the camera
    # clock follows and times from here. Phone tips are 33-67 ms late, 99 % within 200.
    late_ms: float = 150.0
    patch_up_mm: tuple[float, float] = (7.0, 22.0)  # the bottle followed, above the tip
    patch_side_mm: float = 5.0
    patch_min_mm: float = 2.0  # less of it than this fits in the strip: no patch
    step_mm: float = 3.0  # the nozzle moves at most this much in one frame
    good: float = 0.8  # normalized cross-correlation of a match, at least
    unique: float = 0.1  # any other peak is lower by at least this
    median_ms: float = (
        300.0  # tips this long before a gap: the tip's place on the bottle
    )
    agree_side_mm: float = 2.0  # a real tip against the followed one or the bottle
    agree_along_mm: float = 8.0  # along the bottle: a tip on or off a hanging drop
    size: float = 0.04  # the nozzle after against before: at most this much bigger
    # And at most this far in the picture (None: no limit). A bottle moving across the
    # background changes what is seen through a hanging drop.
    still_mm: float | None = 8.0
    # Version 2 judges a release t from the frames t - after_ms ... t + before_ms.
    before_ms: float = 175.0  # = GoneParams.to_ms (the trace's last frame)
    after_ms: float = 135.0  # = -GoneParams.before_from_ms


Judged = tuple[DropGone, str | None]  # a drop of version 2, and why not (None: fine)


@dataclass
class _Gap:
    """A stretch without real tips, being followed."""

    start_ns: int  # the last real tip before it
    box: Box  # its bottle box
    templ: np.ndarray | None = None  # the patch, grey
    anchor: tuple[float, float] = (0.0, 0.0)  # the patch's top left, frame px
    anchor0: tuple[float, float] = (0.0, 0.0)  # the same at start_ns
    at_ns: int = 0  # the frame `anchor` is for
    offset: tuple[float, float] = (0.0, 0.0)  # tip = anchor + offset
    failed: bool = False
    tips: dict[int, tuple[float, float]] = field(default_factory=dict)  # followed
    first_ns: int | None = None  # the first and last followed tip given to version 2
    last_ns: int | None = None


def rnd(v: float) -> int:
    """Rounding half up, the same in Kotlin."""
    return math.floor(v + 0.5)


def ncc(area: np.ndarray, templ: np.ndarray) -> np.ndarray:
    """Normalized cross-correlation of templ at every place in area (as OpenCV's
    TM_CCOEFF_NORMED), from whole-number sums. 0 where either is flat."""
    h, w = templ.shape
    n = h * w
    t = templ.astype(np.int64)
    a = area.astype(np.int64)
    st, stt = int(t.sum()), int((t * t).sum())
    cross = np.einsum("ijkl,kl->ij", sliding_window_view(a, (h, w)), t)
    ii = np.zeros((a.shape[0] + 1, a.shape[1] + 1), np.int64)
    ii[1:, 1:] = a.cumsum(0).cumsum(1)
    i2 = np.zeros_like(ii)
    i2[1:, 1:] = (a * a).cumsum(0).cumsum(1)

    def box(s: np.ndarray) -> np.ndarray:
        return s[h:, w:] - s[:-h, w:] - s[h:, :-w] + s[:-h, :-w]

    sa, saa = box(ii), box(i2)
    num = (n * cross - sa * st).astype(np.float64)
    va = (n * saa - sa * sa).astype(np.float64)
    vt = float(n * stt - st * st)
    den = np.sqrt(va) * math.sqrt(vt)
    with np.errstate(divide="ignore", invalid="ignore"):
        return np.where(den > 0, num / den, 0.0)


def resize(grey: np.ndarray, f: float) -> np.ndarray:
    """Bilinear, f times the size, with 8-bit weights: the same in Kotlin."""
    h, w = grey.shape
    oh, ow = rnd(h * f), rnd(w * f)

    def taps(n_out: int, n_in: int) -> tuple[np.ndarray, np.ndarray, np.ndarray]:
        lo, hi, wt = [], [], []
        for i in range(n_out):
            v = min(max((i + 0.5) / f - 0.5, 0.0), n_in - 1.0)
            k = math.floor(v)
            lo.append(k)
            hi.append(min(k + 1, n_in - 1))
            wt.append(rnd((v - k) * 256))
        return np.array(lo), np.array(hi), np.array(wt, np.int64)

    y0, y1, wy = taps(oh, h)
    x0, x1, wx = taps(ow, w)
    g = grey.astype(np.int64)
    top = g[y0][:, x0] * (256 - wx) + g[y0][:, x1] * wx
    bottom = g[y1][:, x0] * (256 - wx) + g[y1][:, x1] * wx
    v = top * (256 - wy)[:, None] + bottom * wy[:, None]
    return ((v + 32768) >> 16).astype(np.uint8)


def peak(m: np.ndarray) -> tuple[int, int]:
    """The first highest place, row by row."""
    i = int(np.argmax(m))
    return i % m.shape[1], i // m.shape[1]


def sub(a: float, b: float, c: float) -> float:
    """Where a parabola through three values has its top, -0.5 ... 0.5."""
    d = a - 2 * b + c
    return 0.0 if d >= 0 else 0.5 * (a - c) / d


def median(v: list[float]) -> float:
    s = sorted(v)
    k = len(s) // 2
    return s[k] if len(s) % 2 else (s[k - 1] + s[k]) / 2


class TrackedGoneFinder:
    """Same calls as `GoneFinder`: on_strip for every frame, on_tip for every filtered
    tip, on_no_tip for a frame without one (the timer, optional), flush at the end."""

    def __init__(
        self, params: TrackParams | None = None, gone: GoneParams | None = None
    ):
        self.p = params or TrackParams()
        self.gp = gone or GoneParams()
        self.reset()

    def reset(self) -> None:
        self.inner = GoneFinder(self.gp)
        self._strips: deque[GreyStrip] = deque()
        self._tips: deque[tuple[int, tuple[float, float], Box]] = deque()  # real
        self._fed: dict[int, tuple[float, float, Box]] = {}  # what version 2 got
        self._fed_ns = -1
        self._gap: _Gap | None = None
        self._blocked: list[tuple[float, float, str]] = []  # release ms, why
        self.followed = 0  # frames given a followed tip
        self.dropped: list[tuple[float, str]] = []  # version 2's drops not passed on

    # ---- the calls ------------------------------------------------------------------

    def on_strip(self, s: GreyStrip) -> list[DropGone]:
        """Every camera frame, in time order. The camera clock: it moves the following
        and the timer on to `late_ms` before it, so a drop comes in time even when no
        tip comes again."""
        if self._strips and s.t_ns <= self._strips[-1].t_ns:
            return []
        self.inner.on_strip(s)
        self._strips.append(s)
        while s.t_ns - self._strips[0].t_ns > self.p.keep_ms * MS:
            self._strips.popleft()
        return self._pass(self._no_tip_until(s.t_ns - int(self.p.late_ms * MS)))

    def on_tip(
        self, t_ns: int, tip: tuple[float, float], bottle: Box
    ) -> list[DropGone]:
        """A filtered tip for the frame at t_ns, with the bottle box it used."""
        last = self._tips[-1] if self._tips else None
        if last is not None and t_ns <= last[0]:
            return []
        out = self._follow(t_ns, check=True)  # the frames before it had no tip
        gap = self._gap
        if gap is not None:
            if gap.last_ns is not None and not gap.failed:
                seen = gap.tips.get(t_ns)
                if seen is None or not self._agree(tip, seen, bottle):
                    self._block(gap.first_ns, gap.last_ns, "gap: disagree")
            self._gap = None
        elif last is not None and self._jumped(last, (t_ns, tip, bottle)):
            self._block(last[0], t_ns, "jump")
        if t_ns > self._fed_ns and self.inner._ring:
            out += self._feed(t_ns, tip, bottle)
        self._tips.append((t_ns, tip, bottle))
        while t_ns - self._tips[0][0] > self.p.keep_ms * MS:
            self._tips.popleft()
        return self._pass(out)

    def on_no_tip(self, t_ns: int) -> list[DropGone]:
        """The timer: the frame at t_ns was looked at and has no tip. Call it in the
        order of the frames, between on_tip."""
        return self._pass(self._no_tip_until(t_ns))

    def flush(self) -> list[DropGone]:
        """The recording is over: what is still undecided. Frames after the last tip
        had none."""
        out = self._follow(self._strips[-1].t_ns) if self._strips else []
        self._gap = None
        return self._pass(out + self._judge(self.inner.flush()))

    def _no_tip_until(self, t_ns: int) -> list[Judged]:
        """The frames after the last real tip, up to t_ns, have none: follow, and
        where that gives no tip, let version 2's time move on."""
        if not self._tips or t_ns <= self._tips[-1][0]:
            return []
        out = self._follow(t_ns)
        if self._fed_ns < t_ns:
            out += self._judge(self._timer(t_ns))
        return out

    # ---- feeding the version 2 finder -----------------------------------------------

    def _feed(self, t_ns: int, tip: tuple[float, float], bottle: Box) -> list[Judged]:
        self._fed_ns = t_ns
        self._fed[t_ns] = (tip[0], tip[1], bottle)
        for k in [k for k in self._fed if t_ns - k > self.p.keep_ms * MS]:
            del self._fed[k]
        return self._judge(self.inner.on_tip(t_ns, tip, bottle))

    def _timer(self, t_ns: int) -> list[DropGone]:
        """Version 2's time moves on to t_ns, as in its Android `onNoTip`: not while the
        next tip could still be joined to the last one, and not before a camera frame
        came after the last tip."""
        g, last = self.inner, self.inner._last
        if last is None or t_ns <= last[0]:
            return []
        gap = t_ns - last[0]
        still = gap <= self.gp.tip_gap_ms * MS or (
            gap <= self.gp.ring_ms * MS
            and not any(last[0] < s.t_ns <= t_ns for s in g._ring)
        )
        return g._advance((last[0] if still else t_ns) / MS)

    def _judge(self, found: list[DropGone]) -> list[Judged]:
        """The same spot check, while the frames are still here."""
        return [(d, self._same_spot(d.release_ns / MS)) for d in found]

    def _pass(self, found: list[Judged]) -> list[DropGone]:
        out = []
        for d, why in found:
            t = d.release_ns / MS
            why = next((w for a, b, w in self._blocked if a <= t <= b), why)
            if why:
                self.dropped.append((t, why))
                continue
            out.append(d)
        return out

    def _block(self, a_ns: int, b_ns: int, why: str) -> None:
        """Drops not reported yet whose frames reach from a_ns to b_ns."""
        self._blocked.append(
            (a_ns / MS - self.p.before_ms, b_ns / MS + self.p.after_ms, why)
        )
        newest = self._strips[-1].t_ns / MS if self._strips else 0.0
        self._blocked = [w for w in self._blocked if w[1] > newest - 2 * self.p.keep_ms]

    # ---- following the bottle ---------------------------------------------------------

    def _mm(self, box: Box) -> float:
        return self.gp.bottle_mm / max(20.0, min(box.x2 - box.x1, box.y2 - box.y1))

    def _strip(self, t_ns: int) -> GreyStrip | None:
        for s in reversed(self._strips):
            if s.t_ns == t_ns:
                return s
            if s.t_ns < t_ns:
                return None
        return None

    def _patch(
        self, s: GreyStrip | None, x: float, y: float, mm: float
    ) -> tuple[tuple[int, int, int, int], np.ndarray] | None:
        """The patch above a tip at (x, y) in s: left, top, width, height (frame px) and
        the grey. It ends a frame's step below the top of the strip; None if too little
        of it is left, or it is flat."""
        if s is None:
            return None
        lo, hi = self.p.patch_up_mm
        side = rnd(self.p.patch_side_mm / mm)
        top = max(rnd(y - hi / mm), s.y0 + math.ceil(self.p.step_mm / mm))
        bottom = rnd(y - lo / mm)
        if bottom - top < max(8.0, self.p.patch_min_mm / mm):
            return None
        rect = (rnd(x) - side, top, 2 * side + 1, bottom - top)
        grey = self._cut(s, *rect)
        if grey is None:
            return None
        v = grey.astype(np.int64)
        if v.size * int((v * v).sum()) - int(v.sum()) ** 2 < v.size**2:
            return None  # flat: a standard deviation under 1
        return rect, grey

    def _cut(
        self, s: GreyStrip, left: int, top: int, w: int, h: int
    ) -> np.ndarray | None:
        lx, ly = left - s.x0, top - s.y0
        if lx < 0 or ly < 0 or lx + w > s.grey.shape[1] or ly + h > s.grey.shape[0]:
            return None
        return s.grey[ly : ly + h, lx : lx + w]

    def _search(
        self, s: GreyStrip, templ: np.ndarray, left: int, top: int, rx: int, ry: int
    ) -> tuple[np.ndarray, int, int] | None:
        """The match of templ in s, its top left placed at left - rx ... left + rx and
        top - ry ... top + ry, as far as s holds it; with the place of m[0, 0]."""
        h, w = templ.shape
        x1, y1 = max(left - rx, s.x0), max(top - ry, s.y0)
        x2 = min(left + rx + w, s.x0 + s.grey.shape[1])
        y2 = min(top + ry + h, s.y0 + s.grey.shape[0])
        if x2 - x1 < w + 2 or y2 - y1 < h + 2:
            return None  # the strip holds too little of it
        area = s.grey[y1 - s.y0 : y2 - s.y0, x1 - s.x0 : x2 - s.x0]
        return ncc(area, templ), x1, y1

    def _match(
        self,
        s: GreyStrip,
        templ: np.ndarray,
        near: tuple[float, float],
        r: int,
        same_px: float,
    ) -> tuple[float, float] | None:
        """Where the patch's top left is in s, searched r px round `near`; None if the
        match is weak, not unique, on the edge of the search or out of the strip."""
        found = self._search(s, templ, rnd(near[0]), rnd(near[1]), r, r)
        if found is None:
            return None
        m, left, top = found
        bx, by = peak(m)
        if bx in (0, m.shape[1] - 1) or by in (0, m.shape[0] - 1):
            return None  # it may be further: moved too far, or out of the strip
        best = float(m[by, bx])
        if not best >= self.p.good:
            return None
        # Other peaks; those closer than same_px are the same place.
        pad = np.pad(m, 1, constant_values=-np.inf)
        h, w = m.shape
        top_of = np.ones(m.shape, bool)
        for dy in (-1, 0, 1):
            for dx in (-1, 0, 1):
                if dy or dx:
                    top_of &= m >= pad[1 + dy : 1 + dy + h, 1 + dx : 1 + dx + w]
        yy, xx = np.ogrid[:h, :w]
        top_of &= (yy - by) ** 2 + (xx - bx) ** 2 > same_px * same_px
        if top_of.any() and float(m[top_of].max()) > best - self.p.unique:
            return None
        fx = sub(float(m[by, bx - 1]), best, float(m[by, bx + 1]))
        fy = sub(float(m[by - 1, bx]), best, float(m[by + 1, bx]))
        return left + bx + fx, top + by + fy

    def _same_px(self, mm: float) -> float:
        return self.p.agree_side_mm / mm

    def _start(self) -> _Gap:
        t_a, tip, box = self._tips[-1]
        mm = self._mm(box)
        patch = self._patch(self._strip(t_a), *tip, mm)
        if patch is None:
            return _Gap(t_a, box, failed=True)
        rect, templ = patch
        at = (float(rect[0]), float(rect[1]))
        gap = _Gap(t_a, box, templ, at, at, t_a, (tip[0] - at[0], tip[1] - at[1]))
        # The tip's place on the bottle: the median of the tips just before.
        r = math.ceil(self.p.step_mm / mm) * 3
        dx, dy = [0.0], [0.0]
        for t, q, _ in self._tips:
            if t == t_a or t_a - t > self.p.median_ms * MS:
                continue
            o = self._strip(t)
            near = (q[0] - gap.offset[0], q[1] - gap.offset[1])
            found = (
                None if o is None else self._match(o, templ, near, r, self._same_px(mm))
            )
            if found is not None:
                dx.append(q[0] - found[0] - gap.offset[0])
                dy.append(q[1] - found[1] - gap.offset[1])
        gap.offset = (gap.offset[0] + median(dx), gap.offset[1] + median(dy))
        return gap

    def _follow(self, limit_ns: int, check: bool = False) -> list[Judged]:
        """Follow the nozzle in every frame after the last real tip, up to limit_ns,
        and give version 2 the tips. With check, the frame at limit_ns has a real tip:
        it is only looked for."""
        if not self._tips:
            return []
        t_a = self._tips[-1][0]
        if self._gap is None:
            if limit_ns - t_a <= self.gp.tip_gap_ms * MS:
                return []  # the next tip may still be joined to the last one
            self._gap = self._start()
        gap, out = self._gap, []
        if gap.failed or gap.templ is None:
            return out
        mm = self._mm(gap.box)
        r = math.ceil(self.p.step_mm / mm)
        for s in self._strips:
            if s.t_ns <= gap.at_ns or s.t_ns > limit_ns:
                continue
            at = self._match(s, gap.templ, gap.anchor, r, self._same_px(mm))
            if at is None:
                gap.failed = True
                if gap.last_ns is not None:
                    self._block(s.t_ns, gap.last_ns, "gap: lost")
                return out
            gap.anchor, gap.at_ns = at, s.t_ns
            tip = (at[0] + gap.offset[0], at[1] + gap.offset[1])
            gap.tips[s.t_ns] = tip
            if check and s.t_ns == limit_ns:
                return out
            if s.t_ns > self._fed_ns:
                b, sx, sy = gap.box, at[0] - gap.anchor0[0], at[1] - gap.anchor0[1]
                box = Box(b.x1 + sx, b.y1 + sy, b.x2 + sx, b.y2 + sy, b.score, b.cls)
                self.followed += 1
                gap.first_ns = s.t_ns if gap.first_ns is None else gap.first_ns
                gap.last_ns = s.t_ns
                out += self._feed(s.t_ns, tip, box)
        return out

    def _agree(
        self, tip: tuple[float, float], seen: tuple[float, float], box: Box
    ) -> bool:
        mm = self._mm(box)
        return (
            abs(tip[0] - seen[0]) * mm <= self.p.agree_side_mm
            and abs(tip[1] - seen[1]) * mm <= self.p.agree_along_mm
        )

    def _jumped(
        self,
        a: tuple[int, tuple[float, float], Box],
        b: tuple[int, tuple[float, float], Box],
    ) -> bool:
        """The tip moved against the bottle between two real tips (unknown: no)."""
        (ta, pa, box), (tb, pb, _) = a, b
        if tb - ta > self.gp.tip_gap_ms * MS:
            return False  # not joined
        mm = self._mm(box)
        sa, sb = self._strip(ta), self._strip(tb)
        if sa is None or sb is None:
            return False
        patch = self._patch(sa, *pa, mm)
        if patch is None:
            return False
        rect, templ = patch
        frames = max(1.0, (tb - ta) / (1e3 / 60 * MS))
        r = math.ceil(self.p.step_mm / mm * frames)
        at = self._match(sb, templ, (rect[0], rect[1]), r, self._same_px(mm))
        if at is None:
            return False
        moved = (pb[0] - pa[0] - (at[0] - rect[0]), pb[1] - pa[1] - (at[1] - rect[1]))
        return not self._agree(moved, (0.0, 0.0), box)

    # ---- before and after: the same spot, the same size ------------------------------

    def _same_spot(self, t0: float) -> str | None:
        """In version 2's after frames for a release at t0 ms, the nozzle patch of every
        before frame is found clearly, where the tip says; the median over all of them
        is the same size and not far away. Returns why not, or None."""
        g, p = self.gp, self.p
        before = sorted(
            k for k in self._fed if g.before_from_ms <= k / MS - t0 <= g.before_to_ms
        )
        after = sorted(
            k for k in self._fed if g.after_from_ms <= k / MS - t0 <= g.after_to_ms
        )
        if not before or not after:
            return "same spot: no tips"
        ks = [1 + p.size * j / 2 for j in range(-6, 7)]
        sizes, moved = [], []
        for ref in before:
            x, y, box = self._fed[ref]
            mm = self._mm(box)
            patch = self._patch(self._strip(ref), x, y, mm)
            if patch is None:
                continue  # it cannot be one to compare with
            rect, templ = patch
            rx, ry = math.ceil(p.agree_side_mm / mm), math.ceil(p.agree_along_mm / mm)
            scaled = [resize(templ, f) for f in ks]
            for k in after:
                o = self._strip(k)
                if o is None:
                    return "same spot: no frame"
                ax, ay, _ = self._fed[k]
                q, at = [], []
                for f, tp in zip(ks, scaled, strict=True):
                    # the patch grows round the tip
                    left = rnd(ax - (x - rect[0]) * f)
                    top = rnd(ay - (y - rect[1]) * f)
                    found = self._search(o, tp, left, top, rx, ry)
                    if found is None:
                        return "same spot: out of strip"
                    m, mx, my = found
                    bx, by = peak(m)
                    edge = bx in (0, m.shape[1] - 1) or by in (0, m.shape[0] - 1)
                    q.append(-1.0 if edge else float(m[by, bx]))
                    # where this puts the tip of the before frame
                    at.append(
                        (mx + bx + (x - rect[0]) * f, my + by + (y - rect[1]) * f)
                    )
                i = int(np.argmax(q))
                if not q[i] >= p.good:
                    return "same spot: weak"
                d = sub(q[i - 1], q[i], q[i + 1]) if 0 < i < len(q) - 1 else 0.0
                sizes.append(ks[i] + d * p.size / 2)
                ex, ey = at[i][0] - x, at[i][1] - y
                moved.append(math.sqrt(ex * ex + ey * ey) * mm)
        if not sizes:
            return "same spot: no patch"
        size, far = median(sizes), median(moved)
        if abs(size - 1.0) > p.size:
            return f"size {size:.2f}"
        if p.still_mm is not None and far > p.still_mm:
            return f"moving {far:.0f} mm"
        return None
