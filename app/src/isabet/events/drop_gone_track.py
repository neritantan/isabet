"""Version 3 of the gone finder: version 2 (`drop_gone`) unchanged, fed through the
tip gaps by following the bottle itself.

The phone does not hand every frame's tip to the drop finder. The tip filter holds tips
back while it settles, and a late bottle box means no tip at all. Version 2 knows
nothing about the frames in such a gap. In exam2, all six drops it missed fell in a gap.
With the true nozzle in those frames, the same frozen code found all six.

So when no tip has come for longer than version 2 joins (`tip_gap_ms`), the nozzle is
followed through the strips:

- The patch followed is the bottle `patch_up_mm` above the last tip and `patch_side_mm`
  to each side, so a hanging drop is never in it. It ends a frame's step below the top
  of the strip; at least `patch_min_mm` of it must fit.
- In every frame the match must be clearly good (`good`). It must also be unique: no
  other peak within `unique` of it. And it must be at most `step_mm` from the last
  place. Otherwise there is no tip, and the finder hears nothing more until the next
  real tip. The same happens when the nozzle leaves the strip: in a long gap the strips
  stay round the last raw tip.
- The tip moves with the patch. The tip model sometimes puts the tip on a hanging drop.
  So the tip's place on the bottle is the median of the tips in the `median_ms` before
  the gap.
- Drops decided with followed tips are held back until the next real tip agrees with the
  followed place: at most `agree_side_mm` sideways and `agree_along_mm` along the bottle,
  since a tip may move onto or off a hanging drop. If it does not agree, or no tip comes,
  nothing is decided for the whole gap.

Two more checks on every drop, with real or followed tips:

- **Jump:** between two real tips that version 2 joins, the tip must not move against
  the bottle by more than the same limits. A tip that jumps while the picture under it
  does not move is not "something is gone".
- **Same spot:** in the frames version 2 looks at after the release, the nozzle patch
  of a frame before it must be found clearly (`good`), where the tip says (the same
  limits), and the same size, within `size`. A bottle that moves towards the camera makes
  a hanging drop look changed. Example: exam2, recording B at 120.9 s; with the true
  nozzle in every frame it is still a false alarm for version 2.

A check that fails blocks every drop judged from frames in that stretch. In version 2,
those are the drops whose release is `before_ms` before the stretch to `after_ms` after
it. Results depend on timestamps only.
"""

from __future__ import annotations

import math
from collections import deque
from dataclasses import dataclass, field

import cv2
import numpy as np

from isabet.contracts import Box
from isabet.events.drop_finder import MS, GreyStrip
from isabet.events.drop_gone import DropGone, GoneFinder, GoneParams


@dataclass(frozen=True)
class TrackParams:
    """Version 3: version 2 and these. From the exam2 proof and the tip delays measured
    on the phone; fixed before the other recordings were run."""

    late_ms: float = 150.0  # a tip reaches the finder at most this late (exam2: 116 ms)
    keep_ms: float = 1500.0  # strips kept for following and checking
    patch_up_mm: tuple[float, float] = (7.0, 22.0)  # the bottle followed, above the tip
    patch_side_mm: float = 5.0
    patch_min_mm: float = 2.0  # less of it than this fits in the strip: no patch
    step_mm: float = (
        3.0  # the nozzle moves at most this much from one frame to the next
    )
    good: float = 0.8  # normalized cross-correlation of the match, at least
    unique: float = 0.1  # any other peak of the match is lower by at least this,
    # unless it is closer than agree_side_mm: that is the same place
    median_ms: float = (
        300.0  # tips this long before a gap give the tip's place on the bottle
    )
    agree_side_mm: float = (
        2.0  # a real tip against the followed one, or against the bottle
    )
    agree_along_mm: float = 8.0  # along the bottle: a tip on or off a hanging drop
    # The nozzle after against before: at most this much bigger or smaller,
    size: float = 0.04
    # and at most this far in the picture (None: no limit). A bottle moving across the
    # background changes what is seen through a hanging drop.
    still_mm: float | None = None
    # Version 2 judges a release t from the frames t + before_from_ms ... t + to_ms.
    before_ms: float = 175.0  # = GoneParams.to_ms (the trace's last frame)
    after_ms: float = 135.0  # = -GoneParams.before_from_ms


_Judged = tuple[DropGone, str | None]  # a drop of version 2, and why not (None: fine)


@dataclass
class _Gap:
    """A stretch without real tips that is being followed."""

    start_ns: int  # the last real tip before it
    anchor: tuple[float, float]  # where the patch's reference point is, frame px
    at_ns: int  # the frame `anchor` is for
    templ: np.ndarray | None  # the patch, grey
    offset: tuple[float, float]  # tip = anchor + offset
    box: Box  # the bottle box at start_ns
    anchor0: tuple[float, float] = (0.0, 0.0)  # `anchor` at start_ns
    failed: bool = False
    tips: dict[int, tuple[float, float]] = field(default_factory=dict)  # followed
    held: list[_Judged] = field(default_factory=list)


class TrackedGoneFinder:
    """Same calls as `GoneFinder`: on_strip for every frame, on_tip for every filtered
    tip, flush at the end."""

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
        self._fed: dict[
            int, tuple[float, float, Box]
        ] = {}  # every tip the inner finder got
        self._fed_ns = -1
        self._gap: _Gap | None = None
        self._blocked: list[tuple[float, float, str]] = []  # release ms, why
        self.followed = 0  # frames given a followed tip (for the bench and the log)
        self.dropped: list[tuple[float, str]] = []  # version 2's drops not passed on

    # ---- the calls ------------------------------------------------------------------

    def on_strip(self, s: GreyStrip) -> list[DropGone]:
        if self._strips and s.t_ns <= self._strips[-1].t_ns:
            return []
        self.inner.on_strip(s)
        self._strips.append(s)
        while s.t_ns - self._strips[0].t_ns > self.p.keep_ms * MS:
            self._strips.popleft()
        self._follow(s.t_ns - round(self.p.late_ms * MS))
        return []  # drops decided with followed tips wait for the next real tip

    def on_tip(
        self, t_ns: int, tip: tuple[float, float], bottle: Box
    ) -> list[DropGone]:
        out: list[_Judged] = []
        gap, last = self._gap, self._tips[-1] if self._tips else None
        if (
            gap is None
            and last is not None
            and t_ns - last[0] > self.gp.tip_gap_ms * MS
        ):
            self._gap = gap = self._start()  # a short gap, not yet followed
        if gap is not None:
            self._follow(t_ns, upto=True)
            seen = gap.tips.get(t_ns)
            if not gap.failed and seen is not None and self._agree(tip, seen, bottle):
                out += gap.held
            else:
                why = "gap: lost" if gap.failed or seen is None else "gap: disagree"
                self._block(gap.start_ns, t_ns, why)
                out += gap.held  # filtered below
            self._gap = None
        elif last is not None and self._jumped(last, (t_ns, tip, bottle)):
            self._block(last[0], t_ns, "jump")
        if t_ns > self._fed_ns and self.inner._ring:
            out += self._feed(t_ns, tip, bottle)
        self._tips.append((t_ns, tip, bottle))
        while t_ns - self._tips[0][0] > self.p.keep_ms * MS:
            self._tips.popleft()
        return self._pass(out)

    def flush(self) -> list[DropGone]:
        out: list[_Judged] = []
        if self._gap is not None:
            self._block(self._gap.start_ns, math.inf, "gap: no tip after it")
            out += self._gap.held
            self._gap = None
        out += self._judge(self.inner.flush())
        return self._pass(out)

    # ---- feeding the version 2 finder -------------------------------------------------

    def _feed(self, t_ns: int, tip: tuple[float, float], bottle: Box) -> list[_Judged]:
        self._fed_ns = t_ns
        self._fed[t_ns] = (tip[0], tip[1], bottle)
        for k in [k for k in self._fed if t_ns - k > self.p.keep_ms * MS]:
            del self._fed[k]
        return self._judge(self.inner.on_tip(t_ns, tip, bottle))

    def _judge(self, found: list[DropGone]) -> list[_Judged]:
        """The same spot check, while the frames are still here."""
        return [(d, self._same_spot(d.release_ns / MS)) for d in found]

    def _pass(self, found: list[_Judged]) -> list[DropGone]:
        out = []
        for d, why in found:
            t = d.release_ns / MS
            why = next((w for a, b, w in self._blocked if a <= t <= b), why)
            if why:
                self.dropped.append((t, why))
                continue
            out.append(d)
        return out

    def _block(self, a_ns: float, b_ns: float, why: str) -> None:
        self._blocked.append(
            (a_ns / MS - self.p.before_ms, b_ns / MS + self.p.after_ms, why)
        )
        newest = self._strips[-1].t_ns / MS if self._strips else 0.0
        self._blocked = [w for w in self._blocked if w[1] > newest - 2 * self.p.keep_ms]

    # ---- following the bottle ------------------------------------------------------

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
        side = round(self.p.patch_side_mm / mm)
        top = max(round(y - hi / mm), s.y0 + math.ceil(self.p.step_mm / mm))
        bottom = round(y - lo / mm)
        if bottom - top < max(8, self.p.patch_min_mm / mm):
            return None
        rect = (round(x) - side, top, 2 * side + 1, bottom - top)
        grey = self._cut(s, *rect)
        if grey is None or float(grey.std()) < 1.0:
            return None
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
        return cv2.matchTemplate(area, templ, cv2.TM_CCOEFF_NORMED), x1, y1

    def _match(
        self,
        s: GreyStrip,
        templ: np.ndarray,
        near: tuple[float, float],
        r: int,
        same_px: float,
    ) -> tuple[float, float] | None:
        """Where the patch's reference point is in s, searched r px round `near`; None if
        the match is weak, not unique or out of the strip."""
        found = self._search(s, templ, round(near[0]), round(near[1]), r, r)
        if found is None:
            return None
        m, left, top = found
        _, best, _, (bx, by) = cv2.minMaxLoc(m)
        if bx in (0, m.shape[1] - 1) or by in (0, m.shape[0] - 1):
            return None  # it may be further: moved too far, or out of the strip
        if not best >= self.p.good:
            return None
        # Peaks closer than `same_px` are the same place.
        peaks = (m == cv2.dilate(m, np.ones((3, 3), np.uint8))) & (m > -1)
        yy, xx = np.ogrid[: m.shape[0], : m.shape[1]]
        peaks &= (yy - by) ** 2 + (xx - bx) ** 2 > same_px**2
        if peaks.any() and m[peaks].max() > best - self.p.unique:
            return None

        def sub(a: float, b: float, c: float) -> float:
            d = a - 2 * b + c
            return 0.0 if d >= 0 else 0.5 * (a - c) / d

        return left + bx + sub(*m[by, bx - 1 : bx + 2]), top + by + sub(
            *m[by - 1 : by + 2, bx]
        )

    def _same_px(self, mm: float) -> float:
        return self.p.agree_side_mm / mm

    def _start(self) -> _Gap | None:
        t_a, tip, box = self._tips[-1]
        mm, s = self._mm(box), self._strip(t_a)
        patch = self._patch(s, *tip, mm)
        if patch is None:
            return _Gap(t_a, tip, t_a, None, (0.0, 0.0), box, failed=True)
        rect, templ = patch
        offset = (tip[0] - rect[0], tip[1] - rect[1])
        gap = _Gap(t_a, (rect[0], rect[1]), t_a, templ, offset, box, (rect[0], rect[1]))
        # The tip's place on the bottle: the median of the tips just before.
        r = math.ceil(self.p.step_mm / mm) * 3
        dx, dy = [0.0], [0.0]
        for t, q, _ in self._tips:
            if t == t_a or t_a - t > self.p.median_ms * MS:
                continue
            o = self._strip(t)
            near = (q[0] - gap.offset[0], q[1] - gap.offset[1])
            at = (
                None if o is None else self._match(o, templ, near, r, self._same_px(mm))
            )
            if at is not None:
                dx.append(q[0] - at[0] - gap.offset[0])
                dy.append(q[1] - at[1] - gap.offset[1])
        gap.offset = (
            gap.offset[0] + float(np.median(dx)),
            gap.offset[1] + float(np.median(dy)),
        )
        return gap

    def _follow(self, limit_ns: int, upto: bool = False) -> None:
        """Follow the nozzle in every strip up to limit_ns. With upto, also for the frame
        of a real tip that has just come (checked, not fed)."""
        if not self._tips:
            return
        t_a = self._tips[-1][0]
        if self._gap is None:
            if limit_ns - t_a <= self.gp.tip_gap_ms * MS:
                return
            self._gap = self._start()
        gap = self._gap
        if gap.failed:
            return
        mm = self._mm(gap.box)
        r = math.ceil(self.p.step_mm / mm)
        for s in self._strips:
            if s.t_ns <= gap.at_ns or s.t_ns > limit_ns:
                continue
            at = self._match(s, gap.templ, gap.anchor, r, self._same_px(mm))
            if at is None:
                gap.failed = True
                return
            gap.anchor, gap.at_ns = at, s.t_ns
            tip = (at[0] + gap.offset[0], at[1] + gap.offset[1])
            gap.tips[s.t_ns] = tip
            if upto and s.t_ns == limit_ns:
                return
            if s.t_ns > self._fed_ns:
                b, sx, sy = gap.box, at[0] - gap.anchor0[0], at[1] - gap.anchor0[1]
                box = Box(b.x1 + sx, b.y1 + sy, b.x2 + sx, b.y2 + sy, b.score, b.cls)
                self.followed += 1
                gap.held += self._feed(s.t_ns, tip, box)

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

    # ---- before and after: the same spot, the same size ---------------------------------

    def _same_spot(self, t0: float) -> str | None:
        """In version 2's after frames for a release at t0 ms, the nozzle patch of a
        before frame is found clearly, where the tip says, at the same size. Returns
        why not, or None."""
        g, p = self.gp, self.p
        before = [
            k for k in self._fed if g.before_from_ms <= k / MS - t0 <= g.before_to_ms
        ]
        after = [
            k for k in self._fed if g.after_from_ms <= k / MS - t0 <= g.after_to_ms
        ]
        if not before or not after:
            return "same spot: no tips"
        mid = (g.before_from_ms + g.before_to_ms) / 2
        ref = min(before, key=lambda k: abs(k / MS - t0 - mid))
        x, y, box = self._fed[ref]
        s, mm = self._strip(ref), self._mm(box)
        patch = self._patch(s, x, y, mm)
        if patch is None:
            return "same spot: no patch"
        rect, templ = patch
        rx, ry = math.ceil(p.agree_side_mm / mm), math.ceil(p.agree_along_mm / mm)
        ks = [1 + p.size * j / 2 for j in range(-6, 7)]
        sizes, moved = [], []
        for k in after:
            o = self._strip(k)
            if o is None:
                return "same spot: no frame"
            ax, ay, _ = self._fed[k]
            q, at = [], []
            for f in ks:
                tp = cv2.resize(templ, None, fx=f, fy=f, interpolation=cv2.INTER_LINEAR)
                # the patch grows round the tip
                left, top = round(ax - (x - rect[0]) * f), round(ay - (y - rect[1]) * f)
                found = self._search(o, tp, left, top, rx, ry)
                if found is None:
                    return "same spot: out of strip"
                m, mx, my = found
                _, best, _, (bx, by) = cv2.minMaxLoc(m)
                edge = bx in (0, m.shape[1] - 1) or by in (0, m.shape[0] - 1)
                q.append(-1.0 if edge else best)
                # where this puts the tip of the before frame
                at.append((mx + bx + (x - rect[0]) * f, my + by + (y - rect[1]) * f))
            i = int(np.argmax(q))
            if not q[i] >= p.good:
                return "same spot: weak"
            moved.append(math.hypot(at[i][0] - x, at[i][1] - y) * mm)
            d = 0.0
            if 0 < i < len(q) - 1:
                den = q[i - 1] - 2 * q[i] + q[i + 1]
                d = 0.0 if den >= 0 else 0.5 * (q[i - 1] - q[i + 1]) / den
            sizes.append(ks[i] + d * p.size / 2)
        size, still = float(np.median(sizes)), float(np.median(moved))
        if abs(size - 1.0) > p.size:
            return f"size {size:.2f}"
        if p.still_mm is not None and still > p.still_mm:
            return f"moving {still:.0f} mm"
        return None
