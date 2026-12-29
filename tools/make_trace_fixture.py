"""Write mobile/core/src/test/resources/trace_fixture.json: drawn grey strips and
tips with what the Python trace finder (isabet.events.drop_trace) says about
them. The Kotlin port in :core must say the same (TraceFixtureTest): the same
signs at the same tips, with the same decisions.

Drawn on purpose, with the recipes of make_drop_fixture.py: AGENTS.md rule 1 keeps
pictures of real people out of the repo. The weights of version 1 were learned
from such pictures, so they are not here either. The network in the file is a
small stand-in: random 3 x 3 weights, and full layers fitted here to drawn
nozzles with and without a drop.

Usage: uv run --project app python tools/make_trace_fixture.py [--check]
"""

from __future__ import annotations

import argparse
import base64
import json
import struct
import sys
import tempfile
import zlib
from pathlib import Path

import numpy as np
from isabet.contracts import Box
from isabet.events import drop_trace as dt
from isabet.events.drop_fall import G_MM_S2
from isabet.events.drop_finder import CUT_H, CUT_W, GreyStrip
from make_drop_fixture import MS, TIP, differs, draw, hand, head

OUT = (
    Path(__file__).resolve().parents[1]
    / "mobile/core/src/test/resources/trace_fixture.json"
)
START = 7_000_000_000  # ns
SIDE = 100  # bottle box width, px: 0.2 mm per px
WIDTHS = (4, 8, 12, 12, 12)  # a quarter of version 1's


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


# --- the stand-in network -----------------------------------------------------


def pictures(n: int, seed: int) -> tuple[np.ndarray, np.ndarray]:
    """n drawn looks and the length of the drop in each, mm."""
    r = np.random.default_rng(seed)
    x, y = [], []
    p = (float(dt.NEAR_LEFT), float(dt.NEAR_UP))
    for _ in range(n):
        mm = 20 / float(r.choice([64, 100, 150]))
        length = max(0.0, r.uniform(-2, 5.5))
        shapes = [nozzle(p, mm), *hanging(p, mm, length, int(r.choice([-45, 40, 50])))]
        if length == 0 and r.random() < 0.3:
            shapes += falling(p, mm, r.uniform(10, 40))
        shift = [int(v) for v in r.integers(-400, 400, 2)]
        scene = {"shift": shift, "lean": int(r.integers(-30, 30)), "shapes": shapes}
        grey = draw(dt.NEAR_W, dt.NEAR_H, 0, 0, scene)
        x.append(dt.look(GreyStrip(0, 0, 0, grey), dt.NEAR_LEFT, dt.NEAR_UP, mm))
        y.append(length)
    return np.array(x), np.array(y)


def network(seed: int, x: np.ndarray, length: np.ndarray) -> list[np.ndarray]:
    """Random planes; then "longer than 1, 2, 3, 4 mm" by least squares on them."""
    r = np.random.default_rng(seed)
    net = []
    for shape in dt.HangModel.shapes(WIDTHS)[:16]:
        kind = len(net) % 4  # weights, offsets, and the norm's gain and offset
        v = r.normal(0, 1, shape) if kind == 0 else np.full(shape, (0, 0, 1, 0.3)[kind])
        net.append(np.float32(np.round(v, 3)))
    p = x.astype(np.float32)
    p = (p - p.mean((1, 2), keepdims=True)) / (p.std((1, 2), ddof=1, keepdims=True) + 6)
    p = p[:, None]
    for i in range(4):
        p = dt._relu_norm(
            dt._conv(p, *net[4 * i : 4 * i + 2]), *net[4 * i + 2 : 4 * i + 4]
        )
        p = p if i == 2 else dt._halve(p)
    a = np.c_[p.reshape(len(p), -1), np.ones(len(p))].astype(np.float64)
    want = np.clip((length[:, None] - np.arange(1, 5)) * 2, -1, 1)
    w = np.linalg.solve(a.T @ a + 30 * np.eye(a.shape[1]), a.T @ want).T
    # through the ReLU between the full layers: x = max(x, 0) - max(-x, 0)
    zero = np.zeros((WIDTHS[4] - 8, a.shape[1]))
    first = np.r_[w, -w, zero]
    second = np.c_[4 * np.eye(4), -4 * np.eye(4), np.zeros((4, WIDTHS[4] - 8))]
    full = [first[:, :-1], first[:, -1], second, np.zeros(4)]
    return net + [np.float32(np.round(v, 5)) for v in full]


def packed(nets: list[list[np.ndarray]]) -> bytes:
    """The file format of HangModel.load."""
    out = dt.HangModel.MAGIC + struct.pack("<i", len(nets))
    for net in nets:
        out += struct.pack("<5i", *WIDTHS) + b"".join(
            w.astype("<f4").tobytes() for w in net
        )
    return out


# --- the cases ----------------------------------------------------------------


def grows(t: float, let_go: float, longest: float = 4.5, since: float = 450) -> float:
    """Length of the drop at t ms: grows for `since` ms, then is gone."""
    return longest * min(1.0, (t - let_go + since) / since * 1.3) if t < let_go else 0.0


def jump(t: float, at: float, px: float) -> float:
    """px for the three frames from `at` ms on, else 0."""
    return px if at <= t < at + 50 else 0


def case(
    name: str,
    model: dt.HangModel,
    *,
    drops=(400.0,),
    length=lambda t: max(grows(t, r) for r in (400.0,)),
    n: int = 68,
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
    finder = dt.TraceFinder(model, dt.TraceParams(min_fps=min_fps))
    mm = 20 / side
    calls, lengths, waiting = [], {}, []
    next_tip = 0.0

    def signs(got: list[dt.Sign]) -> list[dict]:
        return [
            {
                "gone_ns": s.gone_ns,
                "release_ns": s.release_ns,
                "before": round(s.before, 4),
                "after": round(s.after, 4),
                "score": round(s.score, 4),
                "drop": s.drop,
            }
            for s in got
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
                    "signs": signs(got),
                }
            )
            for o in finder._looks:
                lengths[str(round(o.t_ms * MS))] = round(o.length, 4)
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
    calls.append({"end": True, "signs": signs(finder.flush())})
    return {"name": name, "min_fps": min_fps, "calls": calls, "lengths": lengths}


def cases(model: dt.HangModel) -> list[dict]:
    def c(name: str, **k) -> dict:
        return case(name, model, **k)

    def one(at: float, longest: float = 4.5):
        return lambda t: grows(t, at, longest)

    return [
        c("falls"),
        c("falls, dark, head and hand move", level=-45, scene=head, tip=hand),
        c("falls, faint", faint=6),
        c("falls, faint, head and hand move", faint=-7, scene=head, tip=hand),
        c("falls, hardly visible, head and hand move", faint=3, scene=head, tip=hand),
        c("drawn back at once", drops=()),
        c("drawn back at once, head and hand move", drops=(), scene=head, tip=hand),
        c("drawn back slowly", drops=(), length=lambda t: max(0, 4.5 - t / 150)),
        c("falls without having hung", length=lambda t: 0),
        c(
            "two drops",
            drops=(350, 1000),
            length=lambda t: grows(t, 350 if t < 350 else 1000),
            n=104,
        ),
        c(
            "three in one sign, the last the longest",
            drops=(300, 620, 960),
            length=lambda t: next(
                (
                    grows(t, r, m, 250)
                    for r, m in ((300, 3.2), (620, 3.6), (960, 5))
                    if t < r
                ),
                0,
            ),
            n=100,
        ),
        c("camera skipped frames", skip_frames=(26, 27, 30)),
        c("no tip while it falls", skip_tips=range(22, 34)),
        c("no tip for a moment", skip_tips=(20, 23)),
        c(
            "strips cut for an old tip",
            late=lambda t: jump(t, 200, 75) + jump(t, 380, -75),
        ),
        c("bottle upside down", upside_down=True),
        c("near", side=150),
        c("far", side=64, scene=head),
        c("50 fps", period_ms=20, n=58),
        c("slower than allowed", min_fps=70.0),
        c("ends before the sign is over", n=44),
        c("starts afresh while a drop hangs", reset_at=22),
        c("starts afresh after the drop", reset_at=36),
    ]


def build(data: bytes | None = None) -> dict:
    """With the network in `data`; None: a new one, whose last digits depend on
    the machine."""
    if data is None:
        x, length = pictures(1200, 1)
        data = packed([network(seed, x, length) for seed in (2, 3)])
    with tempfile.NamedTemporaryFile() as f:  # through the file, as the app gets it
        f.write(data)
        f.flush()
        model = dt.HangModel.load(f.name)
    return {"model": base64.b64encode(data).decode(), "cases": cases(model)}


def check() -> str | None:
    """The first difference between the file and what Python says now, if any."""
    old = json.loads(OUT.read_text())
    new = build(base64.b64decode(old["model"]))
    return differs(json.loads(json.dumps(new)), old)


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
        got = [s for k in c["calls"] for s in k.get("signs", [])]
        said = [f"{'drop' if s['drop'] else 'no drop'} {s['score']}" for s in got]
        print(f"{c['name']}: {', '.join(said) or 'no sign'}")
    print(f"wrote {OUT} ({OUT.stat().st_size // 1024} KB)")
    return 0


if __name__ == "__main__":
    sys.exit(main())
