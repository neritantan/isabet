"""Write mobile/core/src/test/resources/gone_fixture.json: drawn grey strips and
tips with what the Python gone finder (isabet.events.drop_gone, version 2) says
about them. The Kotlin port in :core must say the same (GoneFixtureTest): the same
change under the tip for every frame, the same traces looked at, the same drops.

Drawn on purpose, with the recipes of make_drop_fixture.py: AGENTS.md rule 1 keeps
pictures of real people out of the repo.

Usage: uv run --project app python tools/make_gone_fixture.py [--check]
"""

from __future__ import annotations

import argparse
import json
import sys
import zlib
from pathlib import Path

import cv2
from isabet.contracts import Box
from isabet.events import drop_gone as dg
from isabet.events.drop_fall import G_MM_S2
from isabet.events.drop_finder import CUT_H, CUT_W, GreyStrip
from make_drop_fixture import MS, TIP, differs, draw, hand, head

OUT = (
    Path(__file__).resolve().parents[1]
    / "mobile/core/src/test/resources/gone_fixture.json"
)
START = 7_000_000_000  # ns
SIDE = 100  # bottle box width, px: 0.2 mm per px


def ellipse(p, mm: float, y: float, half_w: float, half_h: float, level: int) -> list:
    """Centre y mm under the tip p; one shape for `draw`."""
    cy = round((p[1] + y / mm) * 16)
    return [
        round(p[0] * 16),
        cy,
        round(half_w / mm * 16),
        round(half_h / mm * 16),
        level,
    ]


def nozzle(p, mm: float) -> list:
    return ellipse(p, mm, -3.9, 2.4, 4, 60)


def hanging(p, mm: float, length: float, level: int = 45) -> list:
    if length < 0.3:
        return []
    return [ellipse(p, mm, length / 2, min(1.4, 0.5 + length / 3), length / 2, level)]


def falling(p, mm: float, since_ms: float, level: int = 45) -> list:
    """Let go since_ms ago from 3 mm under the tip; longer the faster it falls."""
    s = since_ms / 1000
    y, v = 3 + G_MM_S2 / 2 * s * s, G_MM_S2 * s
    if s <= 0 or y > 60:
        return []
    return [ellipse(p, mm, y, 1.3, 1.3 + v * 0.004, level)]


def grows(t: float, let_go: float, longest: float = 4.5, since: float = 300) -> float:
    """Length of the drop at t ms: grows for `since` ms, then is gone."""
    return longest * min(1.0, (t - let_go + since) / since * 1.3) if t < let_go else 0.0


def jump(t: float, at: float, px: float) -> float:
    """px for the three frames from `at` ms on, else 0."""
    return px if at <= t < at + 50 else 0


class Watched(dg.GoneFinder):
    """Notes every frame's change under the tip and every trace that was looked at."""

    def __init__(self, params: dg.GoneParams):
        super().__init__(params)
        self.gone: dict[str, float] = {}
        self.traces: dict[str, float] = {}

    def _gone(self, j: int) -> float:
        v = super()._gone(j)
        if self._frames[j].near is not None:
            self.gone[str(self._frames[j].t_ns)] = v  # every digit: whole numbers
        return v

    def _trace(self, i: int, t0: float) -> float:
        v = super()._trace(i, t0)
        self.traces[str(round(t0 * MS))] = round(v, 4)
        return v


def case(
    name: str,
    *,
    drops=(300.0,),
    length=lambda t: grows(t, 300.0),
    n: int = 48,
    level: int = 45,
    faint: int | None = None,
    side: float = SIDE,
    period_ms: float = 1000 / 60,
    scene=lambda t: ([0, 0], 0),
    tip=lambda t: TIP,
    late=lambda t: 0,
    skip_frames=(),
    skip_tips=(),
    reset_at: int | None = None,
    upside_down: bool = False,
    min_fps: float = 45.0,
) -> dict:
    """Frames every period_ms; a tip for every ~40 ms, 100 ms after its frame.

    `drops`: when a drop is let go; `length`: of the hanging one, mm. `faint`: grey
    levels of the falling one, when not `level` too. `late`: how far below the tip
    (px) the place is that a strip was cut for.
    """
    finder = Watched(dg.GoneParams(min_fps=min_fps))
    mm = 20 / side
    calls, waiting = [], []
    next_tip = 0.0

    def said(got: list[dg.DropGone]) -> list[dict]:
        return [
            {"release_ns": d.release_ns, "gone": d.gone, "score": round(d.score, 4)}
            for d in got
        ]

    for i in range(n):
        # sensor timestamps are not perfectly even
        t_ns = START + round((i * period_ms + (i * 7 % 5) * 0.07) * MS)
        t = (t_ns - START) / MS
        if i in skip_frames:
            continue
        if i == reset_at:
            finder.reset()
            waiting.clear()
            calls.append({"reset": True})
        while waiting and waiting[0][0] <= t:
            tip_ns, p = waiting.pop(0)[1:]
            cy = p[1] + (0.8 if upside_down else -0.8) * side
            x1, y1 = p[0] - side / 2, cy - 0.9 * side
            box = Box(x1, y1, x1 + side, y1 + 1.8 * side, 1.0, "bottle")
            got = finder.on_tip(tip_ns, p, box)
            calls.append(
                {
                    "tip": [tip_ns, *p],
                    "bottle": [box.x1, box.y1, box.x2, box.y2],
                    "fps": round(finder.fps(), 3),
                    "drops": said(got),
                }
            )
        p = tip(t)
        shift, lean = scene(t)
        shapes = [nozzle(p, mm), *hanging(p, mm, length(t), level)]
        for r in drops:
            shapes += falling(p, mm, t - r, level if faint is None else faint)
        sc = {"shift": shift, "lean": lean, "shapes": shapes}
        x0, y0 = round(p[0]) - CUT_W // 2, round(p[1] + late(t)) - 90
        grey = draw(CUT_W, CUT_H, x0, y0, sc)
        finder.on_strip(GreyStrip(t_ns, x0, y0, grey))
        calls.append({"strip": [t_ns, x0, y0], **sc, "crc": zlib.crc32(grey.tobytes())})
        if t >= next_tip:
            next_tip = t + 38
            if i not in skip_tips:
                waiting.append((t + 100, t_ns, p))
    calls.append({"end": True, "drops": said(finder.flush())})
    return {
        "name": name,
        "min_fps": min_fps,
        "calls": calls,
        "gone": finder.gone,
        "traces": finder.traces,
    }


def cases() -> list[dict]:
    moving = {"scene": head, "tip": hand}

    def two(a: float, b: float):
        return lambda t: grows(t, a) if t < a else grows(t, b, since=200)

    return [
        case("falls"),
        case("falls, dark, head and hand move", level=-45, **moving),
        case("falls, faint", faint=6),
        case("falls, faint, head and hand move", faint=-8, **moving),
        case("falls, hardly visible, head and hand move", faint=2, **moving),
        case("drawn back at once", drops=()),
        case("drawn back at once, head and hand move", drops=(), **moving),
        case("drawn back slowly", drops=(), length=lambda t: max(0, 4.5 - t / 90)),
        case("falls without having hung", length=lambda t: 0),
        case("two drops", drops=(300, 860), length=two(300, 860), n=82),
        case("two within half a second", drops=(300, 640), length=two(300, 640), n=68),
        case("camera skipped frames", skip_frames=(20, 21, 24)),
        case("no tip while it falls", skip_tips=range(16, 28)),
        case("no tip for a moment", skip_tips=(14, 17)),
        case(
            "strips cut for an old tip",
            late=lambda t: jump(t, 100, 75) + jump(t, 290, -75),
        ),
        case("bottle upside down", upside_down=True),
        case("near", side=150),
        case("far", side=64, scene=head),
        case("50 fps", period_ms=20, n=42),
        case("slower than allowed", min_fps=70.0),
        case("ends before it is decided", n=33),
        case("ends too soon", n=26),
        case("starts afresh while a drop hangs", reset_at=14),
        case("starts afresh after the drop", reset_at=28),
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
    for k in ("strip", "tip", "name", "end", "reset"):
        start = f'{{"{k}"'
        text = text.replace(start, "\n" + start)
    OUT.write_text(text + "\n")
    for c in data["cases"]:
        got = [d for k in c["calls"] for d in k.get("drops", [])]
        said = [f"{d['release_ns'] / MS - 7000:.0f} ms, {d['score']}" for d in got]
        most = max(c["traces"].values(), default=0)
        print(
            f"{c['name']}: {'; '.join(said) or 'no drop'} "
            f"({len(c['traces'])} traces, the strongest {most})"
        )
    print(f"wrote {OUT} ({OUT.stat().st_size // 1024} KB)")
    return 0


if __name__ == "__main__":
    sys.exit(main())
