"""Write mobile/core/src/test/resources/drop_fixture.json: drawn grey strips and
tips with what the Python drop finder (isabet.events.drop_finder) says about
them. The Kotlin port in :core must say the same (DropFixtureTest): the same
decisions on the same frames, spots within 0.1 mm, release within 1 ms.

Drawn on purpose: AGENTS.md rule 1 keeps pictures of real people out of the
repo. The file holds the recipe of each strip (whole numbers only) and its
checksum, not its pixels; `draw` here and Drawing in DropFixtureTest.kt must
give the same bytes.

Usage: uv run --project app python tools/make_drop_fixture.py [--check]
"""

from __future__ import annotations

import argparse
import json
import math
import sys
import zlib
from pathlib import Path

import cv2
import numpy as np
from isabet.contracts import Box
from isabet.events import drop_finder as df
from isabet.events.drop_fall import G_MM_S2, STRIP_W, flow

OUT = (
    Path(__file__).resolve().parents[1]
    / "mobile/core/src/test/resources/drop_fixture.json"
)
MS = 1_000_000
W, H = df.CUT_W, df.CUT_H
TIP = (360.0, 400.0)
SIDE = 100  # bottle box width, px: 0.22 mm per px
MM = 22 / SIDE


def tri(v: np.ndarray, p: int) -> np.ndarray:
    return np.abs(v % (2 * p) - p)


def draw(w: int, h: int, x0: int, y0: int, scene: dict) -> np.ndarray:
    """A patterned background, moved by `shift` and leaning by `lean`, with ellipses.

    shapes: [centre x, centre y, half width, half height (1/16 px), grey levels].
    """
    y, x = np.mgrid[y0 : y0 + h, x0 : x0 + w].astype(np.int64)
    a = x + scene["shift"][0] + (y * scene["lean"] >> 8)
    b = y + scene["shift"][1]
    v = 90 + tri((a * 5 + b * 3) >> 2, 40) + tri((a * 2 - b * 7) >> 3, 24)
    v += ((a >> 1) * 7919 + (b >> 1) * 104729 >> 3) & 3
    for cx, cy, rx, ry, level in scene["shapes"]:
        d = ((x * 16 - cx) * ry) ** 2 + ((y * 16 - cy) * rx) ** 2
        v += np.where(d <= (rx * ry) ** 2, level, 0)
    return np.clip(v, 0, 255).astype(np.uint8)


def drop_at(t_ms: float, release_ms: float, tip, level=45, g=G_MM_S2) -> list:
    """The falling drop at t_ms as a shape, longer the faster it falls."""
    s = (t_ms - release_ms) / 1000
    if s <= 0:
        return []
    y, v = g * s * s / 2, g * s
    if y > 60:
        return []
    cy = tip[1] + y / MM
    ry = (1.3 + v * 0.004) / MM
    return [[round(tip[0] * 16), round(cy * 16), 96, round(ry * 16), level]]


def case(
    name: str,
    *,
    period_ms: float = 1000 / 60,
    n: int = 36,
    releases=(300.0,),
    scene=lambda t: ([0, 0], 0),
    tip=lambda t: TIP,
    shapes=None,
    hide=(),
    skip_frames=(),
    skip_tips=(),
    box_dy: float = -80,
    min_fps: float = 45.0,
) -> dict:
    """Frames every period_ms; a tip for every ~40 ms, 100 ms after its frame."""
    finder = df.DropFinder(df.FinderParams(min_fps=min_fps))
    calls, spots, waiting = [], {}, []
    next_tip = 0.0
    for i in range(n):
        # sensor timestamps are not perfectly even
        t_ns = 7_000_000_000 + round((i * period_ms + (i * 7 % 5) * 0.07) * MS)
        t = (t_ns - 7_000_000_000) / MS
        if i in skip_frames:
            continue
        while waiting and waiting[0][0] <= t:
            tip_ns, p = waiting.pop(0)[1:]
            cy = p[1] + box_dy
            box = Box(p[0] - 50, cy - 90, p[0] + 50, cy + 90, 1.0, "bottle")
            d = finder.on_tip(tip_ns, p, box, (p[0], p[1] + 150))
            calls.append(
                {
                    "tip": [tip_ns, *p],
                    "bottle": [box.x1, box.y1, box.x2, box.y2],
                    "found": d
                    and {
                        "release_ns": d.release_ns,
                        "first_ns": d.first_ns,
                        "last_ns": d.last_ns,
                        "spots": d.spots,
                        "fit_mm": round(d.fit_mm, 4),
                    },
                    "fps": round(finder.fps(), 3),
                }
            )
            for ns, row in zip(finder._row_ns, finder._rows, strict=True):
                if row.spots:
                    spots[str(ns)] = [
                        [round(v, 4) for v in (s.y_mm, s.x_mm, s.contrast)]
                        for s in row.spots
                    ]
        p = tip(t)
        shift, lean = scene(t)
        drawn = [] if i in hide else [s for r in releases for s in drop_at(t, r, p)]
        sc = {
            "shift": shift,
            "lean": lean,
            "shapes": drawn + (shapes(t, p) if shapes else []),
        }
        x0, y0 = round(p[0]) - W // 2, round(p[1]) - 90
        grey = draw(W, H, x0, y0, sc)
        finder.on_strip(df.GreyStrip(t_ns, x0, y0, grey))
        calls.append({"strip": [t_ns, x0, y0], **sc, "crc": zlib.crc32(grey.tobytes())})
        if t >= next_tip:
            next_tip = t + 38
            if i not in skip_tips:
                waiting.append((t + 100, t_ns, p))
    return {"name": name, "min_fps": min_fps, "calls": calls, "spots": spots}


def head(t: float):
    """A head that nods and turns."""
    return (
        [round(14 * math.sin(t / 90)), round(9 * math.sin(t / 130))],
        round(20 * math.sin(t / 160)),
    )


def hand(t: float):
    return (TIP[0] + 6 * math.sin(t / 110), TIP[1] + 4 * math.sin(t / 170))


def mover(t: float, p, mm_per_ms: float) -> list:
    """Goes down at one speed."""
    y = mm_per_ms * (t - 250)
    if not 2 < y < 45:
        return []
    return [[round(p[0] * 16), round((p[1] + y / MM) * 16), 96, 110, 45]]


def cases() -> list[dict]:
    return [
        case("still"),
        case("dark drop", shapes=lambda t, p: drop_at(t, 280, p, -40), releases=()),
        case("moving head and hand", scene=head, tip=hand),
        case("moving head, no drop", scene=head, tip=hand, releases=()),
        case("two drops", n=80, releases=(250.0, 1050.0), scene=head),
        case("one drop hidden in one frame", hide=(20,)),
        case("one drop hidden in two frames", hide=(20, 21)),
        case("camera skipped a frame", skip_frames=(20,)),
        case("no tip while it falls", skip_tips=range(17, 27)),
        case("slow mover", releases=(), shapes=lambda t, p: mover(t, p, 0.06)),
        # As fast as a drop: three spots cannot tell it from a fall.
        case("fast mover", releases=(), shapes=lambda t, p: mover(t, p, 0.25)),
        case("bottle upside down", box_dy=80),
        case("30 fps, off", period_ms=1000 / 30, n=20),
        case("30 fps, allowed", period_ms=1000 / 30, n=20, min_fps=0.0),
        case("50 fps", period_ms=20, n=32),
    ]


def flow_case() -> dict:
    """The smoothed optical flow alone, on the 8 px grid."""
    scenes = [
        {"shift": [0, 0], "lean": 0, "shapes": [[1280, 1600, 320, 320, 30]]},
        {"shift": [-4, 3], "lean": 9, "shapes": [[1350, 1650, 320, 320, 30]]},
    ]
    size = [STRIP_W, 203]
    a, b = (cv2.GaussianBlur(draw(*size, 0, 0, s), (3, 3), 0) for s in scenes)
    f = flow(a, b)
    grid = [[round(float(v), 4) for v in f[..., i].ravel()] for i in (0, 1)]
    return {"size": size, "scenes": scenes, "u": grid[0], "v": grid[1]}


def cut_cases() -> dict:
    """A small colour frame and the strips cut from it, also over its edges."""
    w, h = 300, 260
    scenes = [
        {"shift": [40 * c, 25 * c], "lean": 30 * c, "shapes": []} for c in range(3)
    ]
    rgb = [draw(w, h, 0, 0, s) for s in scenes]
    grey = cv2.cvtColor(np.dstack(rgb[::-1]), cv2.COLOR_BGR2GRAY)
    tips = [(150.0, 100.0), (2.5, 3.5), (299.0, 259.0), (-400.0, 900.0)]
    out = []
    for t in tips:
        s = df.cut_strip(grey, t, 0)
        out.append(
            {"tip": t, "x0": s.x0, "y0": s.y0, "crc": zlib.crc32(s.grey.tobytes())}
        )
    return {"size": [w, h], "scenes": scenes, "strips": out}


def build() -> dict:
    return {"cut": cut_cases(), "flow": flow_case(), "cases": cases()}


def differs(a, b, path: str = "$") -> str | None:
    """The first difference; measured numbers may differ by float rounding."""
    if isinstance(a, dict) and isinstance(b, dict):
        if a.keys() != b.keys():
            return f"{path}: keys"
        items = ((a[k], b[k], f"{path}.{k}") for k in a)
    elif isinstance(a, list) and isinstance(b, list):
        if len(a) != len(b):
            return f"{path}: {len(a)} items, {len(b)} in the file"
        items = ((x, y, f"{path}[{i}]") for i, (x, y) in enumerate(zip(a, b)))
    elif isinstance(a, float) or isinstance(b, float):
        return None if abs(a - b) <= 0.002 else f"{path}: {a}, {b} in the file"
    elif path.endswith("release_ns"):
        return None if abs(a - b) <= MS // 100 else f"{path}: {a}, {b} in the file"
    else:
        return None if a == b else f"{path}: {a}, {b} in the file"
    return next((d for d in (differs(*i) for i in items) if d), None)


def main() -> int:
    ap = argparse.ArgumentParser(description=__doc__)
    ap.add_argument("--check", action="store_true", help="fail if the file is stale")
    args = ap.parse_args()
    data = json.loads(json.dumps(build()))
    if args.check:
        d = differs(data, json.loads(OUT.read_text()))
        print(f"{OUT.name}: {d or 'up to date'}")
        return 1 if d else 0
    # one call per line, so a change shows as a readable diff
    text = json.dumps(data, separators=(",", ":"))
    text = text.replace('{"strip"', '\n{"strip"').replace('{"tip"', '\n{"tip"')
    text = text.replace('{"name"', '\n{"name"')
    OUT.write_text(text + "\n")
    for c in data["cases"]:
        found = [k["found"] for k in c["calls"] if k.get("found")]
        print(f"{c['name']}: {len(found)} found, {len(c['spots'])} frames with spots")
    print(f"wrote {OUT} ({OUT.stat().st_size // 1024} KB)")
    return 0


if __name__ == "__main__":
    sys.exit(main())
