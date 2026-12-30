"""Write mobile/core/src/test/resources/track_fixture.json: drawn grey strips and tips
with what the Python gone finder, version 3 (isabet.events.drop_gone_track), says about
them, call by call. The Kotlin port in :core must say the same (TrackFixtureTest): every
followed tip and every measured size to the last bit, the same tips blocked, the same
drops stopped and why, the same drops at the same calls.

Drawn on purpose, with the recipes of make_drop_fixture.py and a bottle above the nozzle:
AGENTS.md rule 1 keeps pictures of real people out of the repo.

Usage: uv run --project app python tools/make_track_fixture.py [--check]
"""

from __future__ import annotations

import argparse
import json
import sys
import zlib
from pathlib import Path

import cv2
import numpy as np
from isabet.contracts import Box
from isabet.events import drop_gone_track as dt
from isabet.events.drop_finder import CUT_H, CUT_W, GreyStrip
from make_drop_fixture import MS, TIP, differs, draw
from make_gone_fixture import falling, grows, hanging, nozzle

OUT = (
    Path(__file__).resolve().parents[1]
    / "mobile/core/src/test/resources/track_fixture.json"
)
START = 7_000_000_000  # ns
SIDE = 100  # bottle box width, px: 0.2 mm per px
LET_GO = 500.0  # ms


def paint_bottle(grey: np.ndarray, x0: int, y0: int, bottle: list[int]) -> np.ndarray:
    """An opaque bottle above the nozzle, shaded sideways, with one dark ring.

    bottle: [tip x, tip y (1/16 px), length of a mm (1/256 px)]. Whole numbers only:
    `bottle` in Drawing.kt must give the same bytes.
    """
    cx, cy, mm = bottle
    y, x = np.mgrid[y0 : y0 + grey.shape[0], x0 : x0 + grey.shape[1]].astype(np.int64)
    up, side = (cy - y * 16) * 16, (x * 16 - cx) * 16  # in 1/mm of a mm
    wide = np.minimum(60 * mm, 24 * mm + 4 * (up - 6 * mm))
    body = (up > 6 * mm) & (up < 40 * mm) & (np.abs(side) * 10 < wide)
    ring = (up * 2 > 24 * mm) & (up * 2 < 27 * mm)
    shade = np.clip(150 - side * 6 // mm - np.where(ring, 70, 0), 0, 255)
    return np.where(body, shade, grey).astype(np.uint8)


class Watched(dt.TrackedGoneFinder):
    """Notes what it follows, blocks and measures."""

    def reset(self) -> None:
        super().reset()
        self.said: dict[str, list] = {"followed": [], "blocks": [], "spots": []}

    def _follow(self, limit_ns: int, check: bool = False) -> list:
        before = self._gap
        known = set(before.tips) if before else set()
        out = super()._follow(limit_ns, check)
        if self._gap is not None:
            new = known if self._gap is before else set()
            for t, p in self._gap.tips.items():
                if t not in new:
                    self.said["followed"].append([t, *p])
        return out

    def _block(self, a_ns: int, b_ns: int, why: str) -> None:
        self.said["blocks"].append([a_ns, b_ns, why])
        super()._block(a_ns, b_ns, why)

    def _same_spot(self, t0: float) -> str | None:
        medians, real = [], dt.median
        dt.median = lambda v: medians.append(real(v)) or medians[-1]
        try:
            why = super()._same_spot(t0)
        finally:
            dt.median = real
        # the size and the distance, when it got that far
        self.said["spots"].append([round(t0 * MS), why, *medians])
        return why


def case(
    name: str,
    *,
    drops=(LET_GO,),
    length=lambda t: grows(t, LET_GO),
    n: int = 60,
    side: float = SIDE,
    move=lambda t: (0.0, 0.0),
    size=lambda t: 1.0,
    tip_off=lambda t: (0.0, 0.0),
    no_tips=(),
    timer: bool = False,
    late=lambda t: 100.0,
    skip_frames=(),
    strip_from: float | None = None,
    reset_at: int | None = None,
) -> dict:
    """Frames at 60 fps; a tip for every second one, `late` ms after its frame.

    `move`: where the bottle has moved to (px) at t ms, `size`: how big it is, `tip_off`:
    how far (px) the tips are off. `no_tips`: ms (from, to) without tips; `timer`: these
    frames then come as frames without a tip. `strip_from`: from then on the strips stay
    where they were cut.
    """
    finder = Watched()
    mm = 20 / side
    calls: list[dict] = []
    waiting: list[tuple] = []
    fixed = None

    def said(got: list) -> dict:
        drops = [{"release_ns": d.release_ns, "gone": d.gone} for d in got]
        return {"drops": drops} if drops else {}

    for i in range(n):
        # sensor timestamps are not perfectly even
        t_ns = START + round((i * 1000 / 60 + (i * 7 % 5) * 0.07) * MS)
        t = (t_ns - START) / MS
        if i == reset_at:
            finder.reset()
            waiting.clear()
            calls.append({"reset": True})
        for w in sorted(w for w in waiting if w[0] <= t):
            waiting.remove(w)
            tip_ns, x, y, there = w[1:]
            if not there:
                if timer:
                    got = finder.on_no_tip(tip_ns)
                    calls.append({"no_tip": tip_ns, **said(got)})
                continue
            b = [x - side / 2, y - 1.7 * side, x + side / 2, y + 0.1 * side]
            got = finder.on_tip(tip_ns, (x, y), Box(*b, 1.0, "bottle"))
            calls.append({"tip": [tip_ns, x, y], "bottle": b, **said(got)})
        dx, dy = move(t)
        p = (TIP[0] + dx, TIP[1] + dy)
        k = mm / size(t)  # the drawing's mm per px
        shapes = [nozzle(p, k), *hanging(p, k, length(t))]
        for r in drops:
            shapes += falling(p, k, t - r)
        sc = {
            "shift": [0, 0],
            "lean": 0,
            "shapes": shapes,
            "paint": [round(p[0] * 16), round(p[1] * 16), round(256 / k)],
        }
        x0, y0 = round(p[0]) - CUT_W // 2, round(p[1]) - 90
        if strip_from is not None and t > strip_from:
            fixed = fixed or (x0, y0)
            x0, y0 = fixed
        grey = paint_bottle(draw(CUT_W, CUT_H, x0, y0, sc), x0, y0, sc["paint"])
        if i not in skip_frames:
            got = finder.on_strip(GreyStrip(t_ns, x0, y0, grey))
            crc = zlib.crc32(grey.tobytes())
            calls.append({"strip": [t_ns, x0, y0], **sc, "crc": crc, **said(got)})
        if i % 2 == 0:
            ox, oy = tip_off(t)
            there = not any(a <= t <= b for a, b in no_tips)
            waiting.append((t + late(t), t_ns, p[0] + ox, p[1] + oy, there))
    calls.append({"end": True, **said(finder.flush())})
    stopped = [[round(t * MS), why] for t, why in finder.dropped]
    return {"name": name, "calls": calls, "stopped": stopped, **finder.said}


def cases() -> list[dict]:
    gap = ((LET_GO - 150, LET_GO + 150),)
    never = ((LET_GO - 150, 5000),)

    def hand(t: float) -> tuple[float, float]:
        return t * 0.02, t * 0.013

    def rises(since: float):
        return lambda t: (0.0, -0.25 * max(0.0, t - since))

    def two(t: float) -> float:
        a, b = LET_GO, LET_GO + 600
        return grows(t, a) if t < a else grows(t, b, since=200)

    def from_then(at: float, v):
        return lambda t: v if t >= at else type(v)(0 for _ in v)

    return [
        case("every tip"),
        case("every tip, the hand moves", move=hand),
        case("no tip for a while", no_tips=gap),
        case("no tip for a while, the hand moves", no_tips=gap, move=hand),
        case("no tip for a while, far", no_tips=gap, side=60),
        case("no tip for a while, near", no_tips=gap, side=150),
        case("no tip for a while, camera skips frames", no_tips=gap, skip_frames=(27,)),
        case(
            "no tip for a while, drawn back",
            no_tips=gap,
            drops=(),
            length=lambda t: 4.5 * min(1.0, t / 200, max(0.0, 6 - t / 100)),
        ),
        case(
            "no tip for a while, then it is elsewhere",
            no_tips=gap,
            tip_off=from_then(LET_GO + 150, (20.0, 0.0)),
        ),
        case(
            "two gaps, two drops",
            no_tips=(*gap, (950, 1250)),
            drops=(500, 1100),
            length=two,
            n=92,
        ),
        case("no tip again", no_tips=never),
        case("no tip again, with the timer", no_tips=never, timer=True),
        case("the timer, before the drop too", no_tips=((60, 200), *gap), timer=True),
        case(
            "the bottle leaves after the drop",
            no_tips=((LET_GO + 30, 5000),),
            move=rises(LET_GO + 210),
            strip_from=LET_GO + 210,
            timer=True,
        ),
        case(
            "the bottle leaves at once",
            no_tips=never,
            move=rises(LET_GO + 60),
            strip_from=LET_GO + 60,
        ),
        case("the tip jumps", tip_off=from_then(LET_GO + 80, (20.0, 0.0))),
        case(
            "the tip was on the drop", tip_off=lambda t: (0.0, 15.0 if t < 400 else 0.0)
        ),
        case("bigger after the drop", size=lambda t: 1.1 if t > LET_GO else 1.0),
        case(
            "a little bigger after the drop", size=lambda t: 1.02 if t > LET_GO else 1.0
        ),
        case(
            "one frame before the drop looks smaller",
            size=lambda t: 0.94 if abs(t - 400) < 9 else 1.0,
        ),
        case(
            "the bottle moves across the picture",
            move=lambda t: (0.45 * min(200.0, max(0.0, t - LET_GO + 40)), 0.0),
        ),
        case(
            "a tip comes late", no_tips=gap, late=lambda t: 320.0 if t > 600 else 100.0
        ),
        case("starts afresh in the gap", no_tips=gap, reset_at=33),
        case("ends in the gap", no_tips=never, n=40),
    ]


def build() -> dict:
    threads = cv2.getNumThreads()
    cv2.setNumThreads(1)  # faster: the pictures are small
    try:
        return {"cases": cases()}
    finally:
        cv2.setNumThreads(threads)


def check() -> str | None:
    """The first difference between the file and what Python says now, if any."""
    return differs(json.loads(json.dumps(build())), json.loads(OUT.read_text()))


def main() -> int:
    ap = argparse.ArgumentParser(description=__doc__)
    ap.add_argument("--check", action="store_true", help="fail if the file is stale")
    args = ap.parse_args()
    if args.check:
        d = check()
        print(f"{OUT.name}: {d or 'up to date'}")
        return 1 if d else 0
    data = json.loads(json.dumps(build()))
    # one call per line, so a change shows as a readable diff
    text = json.dumps(data, separators=(",", ":"))
    for k in ("strip", "tip", "no_tip", "name", "end", "reset", "stopped"):
        start = f'"{k}"' if k == "stopped" else f'{{"{k}"'
        text = text.replace(start, "\n" + start)
    OUT.write_text(text + "\n")
    for c in data["cases"]:
        got = [d for k in c["calls"] for d in k.get("drops", [])]
        said = [f"{d['release_ns'] / MS - 7000:.0f} ms" for d in got]
        print(
            f"{c['name']}: {', '.join(said) or 'no drop'}; {len(c['followed'])} followed, "
            f"{len(c['spots'])} checks, stopped {[w for _, w in c['stopped']]}, "
            f"blocks {[w for *_, w in c['blocks']]}"
        )
    print(f"wrote {OUT} ({OUT.stat().st_size // 1024} KB)")
    return 0


if __name__ == "__main__":
    sys.exit(main())
