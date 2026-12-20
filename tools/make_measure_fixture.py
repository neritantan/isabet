"""Write mobile/core/src/test/resources/measures_fixture.json: synthetic
landmarks, blendshapes and transformation matrices with the Python measures
(isabet.measures.frame.frame_measures) for each frame. The Kotlin port in
:core must give the same values (MeasuresTest, within 1e-6).

Synthetic on purpose: AGENTS.md rule 1 keeps measurements of real people out
of the repo. The frames cover the normal range (scale, in-plane rotation,
head pose, open and closed eyes) and the degenerate cases the Python code
guards against (coincident corners, zero iris pair, a non-finite point,
reflected or rank-deficient matrices, gimbal lock, missing or out-of-range
blendshapes, no face).

Usage: uv run --project app python tools/make_measure_fixture.py [--check]
"""

from __future__ import annotations

import argparse
import json
import math
import sys
from pathlib import Path

import numpy as np
from isabet.measures import landmarks as lm
from isabet.measures.frame import frame_measures
from isabet.measures.pose import rotation_from_pose
from isabet.paths import load_rules

OUT = (
    Path(__file__).resolve().parents[1]
    / "mobile/core/src/test/resources/measures_fixture.json"
)
IRIS_MM = load_rules()["measures"]["iris_diameter_mm"]
N = 200
SHAPES = (lm.LEFT_BLINK, lm.RIGHT_BLINK, lm.LEFT_SQUINT, lm.RIGHT_SQUINT)
FIELDS = (
    "ear_l", "ear_r", "pitch_deg", "yaw_deg", "roll_deg", "iris_px", "mm_per_px",
    "dist_mm", "eye_l", "eye_r", "blink_score_l", "blink_score_r",
    "squint_score_l", "squint_score_r", "face_width_px",
)  # fmt: skip

# Face template in pixels, centred on 0 (x right, y down), about 300 px wide.
# Image left is the person's right.
EYE_R = {33: (-95, 0), 160: (-75, -12), 158: (-45, -12), 133: (-25, 0),
         153: (-45, 10), 144: (-75, 10)}  # fmt: skip
EYE_L = {362: (25, 0), 385: (45, -12), 387: (75, -12), 263: (95, 0),
         373: (75, 10), 380: (45, 10)}  # fmt: skip
CENTRES = {lm.RIGHT_IRIS_CENTER: (-60, 0), lm.LEFT_IRIS_CENTER: (60, 0)}
EDGES = {lm.RIGHT_FACE_EDGE: (-150, 40), lm.LEFT_FACE_EDGE: (150, 40)}


def face_points(rng, k: int) -> dict[int, list[float]]:
    s = rng.uniform(0.4, 2.5)
    th = math.radians(rng.uniform(-25, 25))
    c, sn = math.cos(th), math.sin(th)
    t = rng.uniform([150, 200], [330, 440])
    lid = rng.uniform(0.05, 1.3)  # eye opening factor
    pts: dict[int, tuple[float, float]] = {}
    for d in (EYE_R, EYE_L):
        for idx, (x, y) in d.items():
            pts[idx] = (x, y * lid)
    pts.update(CENTRES)
    pts.update(EDGES)
    r = rng.uniform(5, 9)
    phase = rng.uniform(0, 2 * math.pi)
    for centre, ring in (
        (lm.RIGHT_IRIS_CENTER, lm.RIGHT_IRIS_BOUNDARY),
        (lm.LEFT_IRIS_CENTER, lm.LEFT_IRIS_BOUNDARY),
    ):
        cx, cy = pts[centre]
        squash = rng.uniform(0.5, 1.0)  # eyelids clip the vertical pair
        for j, idx in enumerate(ring):
            a = phase + j * math.pi / 2
            pts[idx] = (cx + r * math.cos(a), cy + r * squash * math.sin(a))
    out = {}
    for idx, (x, y) in pts.items():
        x, y = x + rng.normal(0, 0.8), y + rng.normal(0, 0.8)
        out[idx] = [
            float(t[0] + s * (c * x - sn * y)),
            float(t[1] + s * (sn * x + c * y)),
        ]
    # degenerate geometry
    if k % 23 == 5:  # right eye corners coincide: ear_r and its iris are None
        out[133] = list(out[33])
    if k % 29 == 7:  # one iris pair has zero length
        out[471] = list(out[469])
    if k % 31 == 11:  # cheek points coincide: no face width
        out[454] = list(out[234])
    return out


def matrix(rng, k: int):
    if k % 17 == 3:
        return None
    pitch, yaw, roll = rng.uniform(-75, 75), rng.uniform(-60, 60), rng.uniform(-40, 40)
    if k % 37 == 9:
        pitch = 90.0  # gimbal lock
    if k % 41 == 13:
        pitch = -90.0
    r = rotation_from_pose(pitch, yaw, roll) * rng.uniform(0.8, 1.2)
    noise = rng.normal(0, 2e-3, (3, 3))
    if abs(pitch) != 90.0:  # exact at gimbal lock, so that branch is taken
        r = r + noise  # scale and noise, as MediaPipe's
    if k % 43 == 17:
        r[:, 0] *= -1  # a reflection
    if k % 47 == 19:
        r[:, 2] = r[:, 0] + r[:, 1]  # rank-deficient
    if k % 13 == 6:
        return r.tolist()  # 3x3
    m = np.eye(4)
    m[:3, :3] = r
    m[:3, 3] = rng.uniform(-10, 10, 3)
    return m.tolist()


def blendshapes(rng, k: int):
    if k % 19 == 4:
        return None
    out = {name: float(rng.uniform(-0.1, 1.1)) for name in SHAPES}
    if k % 7 == 2:
        del out[lm.RIGHT_SQUINT]
    return out


def build() -> dict:
    rng = np.random.default_rng(20261219)
    frames = []
    for k in range(N):
        face = k % 53 != 0  # a few frames without a face
        f_px = None if k % 11 == 10 else float(rng.uniform(300, 1500))
        pts = face_points(rng, k) if face else None
        extra = {"0": [float("nan"), 0.0]} if k % 59 == 30 else {}
        shapes = blendshapes(rng, k) if face else None
        mat = matrix(rng, k) if face else None
        arr = None
        if pts is not None:
            arr = np.zeros((lm.NUM_LANDMARKS, 2))
            for idx, xy in {**pts, **extra}.items():
                arr[int(idx)] = xy
        m = frame_measures(
            33 * k, k, arr, shapes, None if mat is None else np.array(mat),
            iris_mm=IRIS_MM, f_px=f_px,
        )  # fmt: skip
        expected = {}
        for name in FIELDS:
            v = getattr(m, name)
            expected[name] = [v.x, v.y] if hasattr(v, "x") else v
        frames.append(
            {
                "t_ms": 33 * k,
                "i": k,
                "points": None if pts is None else {**pts, **extra},
                "blendshapes": shapes,
                "matrix": mat,
                "f_px": f_px,
                "expected": {"face": m.face, **expected},
            }
        )
    return {
        "description": __doc__.splitlines()[0],
        "iris_mm": IRIS_MM,
        "num_landmarks": lm.NUM_LANDMARKS,
        "frames": frames,
    }


TOL = 1e-9


def compare(old, new, path="$"):
    """(first differing path or None, largest number difference seen)."""
    if (
        isinstance(old, bool)
        or isinstance(new, bool)
        or old is None
        or new is None
        or isinstance(old, str)
    ):
        return (None if old == new else path), 0.0
    if isinstance(old, (int, float)) and isinstance(new, (int, float)):
        d = abs(old - new)
        ok = d <= TOL * max(1.0, abs(old), abs(new)) or (
            math.isnan(old) and math.isnan(new)
        )
        return (None if ok else path), (0.0 if math.isnan(d) else d)
    if isinstance(old, dict) and isinstance(new, dict):
        if old.keys() != new.keys():
            return path, 0.0
        items = [(old[k], new[k], f"{path}.{k}") for k in old]
    elif isinstance(old, list) and isinstance(new, list):
        if len(old) != len(new):
            return path, 0.0
        items = [
            (o, n, f"{path}[{i}]")
            for i, (o, n) in enumerate(zip(old, new, strict=True))
        ]
    else:
        return path, 0.0
    worst = 0.0
    for o, n, p in items:
        where, d = compare(o, n, p)
        worst = max(worst, d)
        if where is not None:
            return where, worst
    return None, worst


def main(argv=None) -> int:
    ap = argparse.ArgumentParser(description=__doc__.splitlines()[0])
    ap.add_argument("--check", action="store_true", help="exit 1 if the file differs")
    a = ap.parse_args(argv)
    text = json.dumps(build(), separators=(",", ":")) + "\n"
    if a.check:
        if not OUT.is_file():
            print(f"missing: {OUT}", file=sys.stderr)
            return 1
        # Numbers compare within TOL: the last digits of float results differ
        # between CPUs (numpy/BLAS code paths); MeasuresTest allows 1e-6.
        where, dev = compare(json.loads(OUT.read_text()), json.loads(text))
        if where is not None:
            print(f"differs: {OUT} at {where}", file=sys.stderr)
            return 1
        print(f"measures fixture current (largest number difference {dev:.1e})")
        return 0
    OUT.parent.mkdir(parents=True, exist_ok=True)
    OUT.write_text(text)
    print(f"wrote {OUT} ({len(text) // 1024} KiB)")
    return 0


if __name__ == "__main__":
    sys.exit(main())
