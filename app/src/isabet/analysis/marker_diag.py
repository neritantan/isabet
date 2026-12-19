"""Fake-marker diagnostics on a saved live run (tools/marker_diag.py).

For each frame of the run's raw video (frame k = frames.jsonl line k), the
colour blobs in the marker's search region are measured once, with the same
mask, region and shape code as infer/fake_marker.py: area, aspect and fill in
the smallest rotated box, and the area over the expected one at the scale the
session gave the detector (the calibrated, face-width-corrected scale; none
before calibration). Every blob gets the first check it fails (min_area, size
ratio, aspect, fill) or "accepted"; blobs that appear only under a looser
colour range (and are at least min_area_px) count as "colour".

The run is read back from its compressed raw video, whose colours differ a
little from the frames the live run saw: H.264 halves the colour resolution,
so a small sticker comes out smaller and fainter. The report gives how often
the re-run agrees with the tip logged live.

Positive frames are AIMING (the bottle is held over the eye); negative frames
are CALIBRATION and SETUP while the log has no tip, except the last
NEGATIVE_MARGIN_MS before AIMING, when the bottle comes into view (no bottle
should be seen on them; the tool saves every false positive to check by eye). Any settings can then be scored on the cached blobs:
the share of AIMING frames with a tip, and the false positives on the
negative frames.
"""

from __future__ import annotations

import dataclasses
import itertools
import json
from collections import Counter
from collections.abc import Iterable, Mapping, Sequence
from dataclasses import dataclass
from pathlib import Path

import cv2
import numpy as np

from isabet.contracts import Event
from isabet.guidance.rules import GuidanceRules, merge_overrides
from isabet.guidance.scenario import measures_from, tip_from
from isabet.guidance.state import GuidanceMachine
from isabet.infer.fake_marker import FakeMarker, MarkerSettings
from isabet.paths import load_rules

REASONS = ("accepted", "min_area", "size_ratio", "aspect", "fill", "colour")
FLOOR_PX = 10  # blobs smaller than this are noise, not kept


def read_run(run_dir: Path) -> tuple[list[dict], dict]:
    """(frames.jsonl lines, run.json) of a run folder."""
    text = (run_dir / "frames.jsonl").read_text(encoding="utf-8")
    lines = [json.loads(t) for t in text.splitlines() if t.strip()]
    return lines, json.loads((run_dir / "run.json").read_text(encoding="utf-8"))


def run_rules(run: Mapping, base: Mapping | None = None) -> dict:
    """rules.json with the run's --rules-override values."""
    base = base if base is not None else load_rules()
    return merge_overrides(base, (run.get("rules_override") or {}).get("values"))


@dataclass(frozen=True)
class Blob:
    area: int
    aspect: float
    fill: float
    ratio: float | None  # area / expected area; None without a scale
    box: tuple[int, int, int, int]  # x, y, w, h in frame pixels
    strict: bool  # in the settings' colour range (False: only the loose one)


@dataclass
class FrameBlobs:
    k: int
    state: str
    logged_tip: bool
    scale: float | None
    blobs: list[Blob]
    negative: bool = False  # a frame where no bottle should be seen


NEGATIVE_MARGIN_MS = 2000


def parse_ranges(text: str) -> list[tuple[int, int]]:
    """Frame ranges "40-320,700" (inclusive) as [(40, 320), (700, 700)]."""
    out = []
    for part in text.split(","):
        a, _, b = part.strip().partition("-")
        lo, hi = int(a), int(b or a)
        if lo < 0 or hi < lo:
            raise ValueError(f"bad frame range: {part!r}")
        out.append((lo, hi))
    return out


def in_ranges(k: int, ranges: Sequence[tuple[int, int]]) -> bool:
    return any(lo <= k <= hi for lo, hi in ranges)


def mark_negatives(
    frames: Sequence[FrameBlobs],
    t_ms: Sequence[int],
    margin_ms: int = NEGATIVE_MARGIN_MS,
    ranges: Sequence[tuple[int, int]] | None = None,
) -> None:
    """Negative frames: with `ranges` (frames checked by eye to have no
    bottle), the non-AIMING frames in them. Without: CALIBRATION or SETUP, no
    tip in the log, and not within margin_ms before entering AIMING (the bottle
    comes into view then). The default fails on a run whose log had no tip
    model while the bottle was shown during SETUP: give ranges there."""
    if ranges is not None:
        for f in frames:
            f.negative = f.state != "AIMING" and in_ranges(f.k, ranges)
        return
    next_aiming = None
    for f in reversed(frames):
        if f.state == "AIMING":
            next_aiming = t_ms[f.k]
        f.negative = (
            f.state in ("CALIBRATION", "SETUP")
            and not f.logged_tip
            and (next_aiming is None or next_aiming - t_ms[f.k] > margin_ms)
        )


def calibrated_scales(lines: Sequence[Mapping], run: Mapping, rules: Mapping) -> list:
    """The scale Session passed to the detector on each frame: the machine's
    calibrated_mm_per_px before that frame's step (None before calibration)."""
    mirrored = (run.get("video") or {}).get("mirrored", False)
    g = GuidanceRules.from_rules(rules)

    def new():
        return GuidanceMachine(g, mirrored=mirrored, events_available=True)

    machine, prev, out = new(), None, []
    for line in lines:
        if line.get("state") == "CALIBRATION" and prev not in (None, "CALIBRATION"):
            machine = new()  # live restart
        prev = line.get("state")
        m = measures_from(line)
        out.append(machine.calibrated_mm_per_px(m))
        events = [Event(e["kind"], e["t_ms"], e.get("p")) for e in line["events"]]
        machine.step(m, tip_from(line), line.get("p_drop"), events)
    return out


def loose(s: MarkerSettings) -> MarkerSettings:
    """A wider colour range, to see blobs the settings' colour misses."""
    return dataclasses.replace(
        s,
        hue_min=(s.hue_min - 10) % 180,
        hue_max=(s.hue_max + 10) % 180,
        sat_min=max(0, s.sat_min - 60),
        val_min=max(0, s.val_min - 50),
    )


def frame_blobs(
    bgr: np.ndarray, face: np.ndarray, scale: float | None, s: MarkerSettings
) -> list[Blob]:
    fm, fl = FakeMarker(s), FakeMarker(loose(s))
    h, w = bgr.shape[:2]
    region = fm.search_region(face, w, h)
    if region is None:
        return []
    x0, y0, x1, y1 = region
    crop = bgr[y0:y1, x0:x1]
    expected = s.expected_area_px(scale)
    out = []
    strict_mask = fm.mask(crop)
    for mask, strict in ((strict_mask, True), (fl.mask(crop), False)):
        n, labels, stats, _ = cv2.connectedComponentsWithStats(mask, connectivity=8)
        for i in range(1, n):
            x, y, bw, bh, area = (int(v) for v in stats[i])
            if area < FLOOR_PX:
                continue
            comp = (labels[y : y + bh, x : x + bw] == i).astype(np.uint8)
            if not strict and (
                area < s.min_area_px
                or (strict_mask[y : y + bh, x : x + bw][comp > 0] > 0).sum() >= FLOOR_PX
            ):
                continue  # too small to matter, or already measured as strict
            aspect, fill = fm.shape(comp, area)
            out.append(
                Blob(
                    area,
                    round(aspect, 3),
                    round(fill, 3),
                    None if expected is None else round(area / expected, 3),
                    (x + x0, y + y0, bw, bh),
                    strict,
                )
            )
    return out


def reason(b: Blob, s: MarkerSettings) -> str:
    """The first check the blob fails under `s`, or "accepted"."""
    if not b.strict:
        return "colour"
    if b.area < s.min_area_px:
        return "min_area"
    if b.ratio is not None and not s.area_ratio_min <= b.ratio <= s.area_ratio_max:
        return "size_ratio"
    if not s.aspect_min <= b.aspect <= s.aspect_max:
        return "aspect"
    if b.fill < s.fill_min:
        return "fill"
    return "accepted"


def detected(f: FrameBlobs, s: MarkerSettings) -> Blob | None:
    """The blob the marker would return (the largest accepted), or None."""
    ok = [b for b in f.blobs if reason(b, s) == "accepted"]
    return max(ok, key=lambda b: b.area) if ok else None


def is_positive(f: FrameBlobs) -> bool:
    return f.state == "AIMING"


def is_negative(f: FrameBlobs) -> bool:
    return f.negative


@dataclass
class Score:
    aiming: int
    aiming_found: int
    negative: int
    false_pos: int
    false_pos_frames: list[int]

    @property
    def rate(self) -> float:
        return self.aiming_found / self.aiming if self.aiming else 0.0


def score(frames: Iterable[FrameBlobs], s: MarkerSettings) -> Score:
    sc = Score(0, 0, 0, 0, [])
    for f in frames:
        hit = detected(f, s) is not None
        if is_positive(f):
            sc.aiming += 1
            sc.aiming_found += hit
        elif is_negative(f):
            sc.negative += 1
            if hit:
                sc.false_pos += 1
                sc.false_pos_frames.append(f.k)
    return sc


def reason_counts(frames: Iterable[FrameBlobs], s: MarkerSettings, which) -> Counter:
    """Blobs per reason on the frames `which` selects."""
    return Counter(reason(b, s) for f in frames if which(f) for b in f.blobs)


def missed_reasons(frames: Iterable[FrameBlobs], s: MarkerSettings) -> Counter:
    """For AIMING frames without a tip: why the biggest blob was refused, or
    "no blob" when the region had none."""
    c = Counter()
    for f in frames:
        if is_positive(f) and detected(f, s) is None:
            if not f.blobs:
                c["no blob"] += 1
            else:
                c[reason(closest(f.blobs), s)] += 1
    return c


def closest(blobs: Sequence[Blob]) -> Blob:
    """The blob nearest to being taken: the largest in the colour range, else
    the largest only in the loose range."""
    return max(blobs, key=lambda b: (b.strict, b.area))


def agreement(frames: Iterable[FrameBlobs], s: MarkerSettings) -> Counter:
    """AIMING frames by (tip in the log, tip in the re-run). They differ when
    the video's compression changes the colours the live run saw."""
    return Counter(
        (f.logged_tip, detected(f, s) is not None) for f in frames if is_positive(f)
    )


def areas_mm2(frames: Iterable[FrameBlobs], s: MarkerSettings) -> list[float]:
    """Area in mm2 of the blob the marker takes on AIMING frames with a scale:
    what marker_size_mm (length x width) should multiply to."""
    out = []
    for f in frames:
        b = detected(f, s) if is_positive(f) and f.scale else None
        if b is not None:
            out.append(b.area * f.scale**2)
    return out


def distribution(values: Sequence[float]) -> str:
    if not values:
        return "-"
    p = np.percentile(values, [5, 25, 50, 75, 95])
    return "p5 {:.2f}, p25 {:.2f}, median {:.2f}, p75 {:.2f}, p95 {:.2f} (n {})".format(
        *p, len(values)
    )


GRID = {
    "min_area_px": (20, 30, 40, 60),
    "area_ratio_min": (0.2, 0.3, 0.4),
    "area_ratio_max": (3.0, 4.0, 5.0),
    "aspect_max": (3.0, 4.0, 5.0, 6.0),
    "fill_min": (0.4, 0.5, 0.6),
}


def tune(
    frames: Sequence[FrameBlobs], base: MarkerSettings, grid: Mapping = GRID
) -> list[tuple[Score, MarkerSettings]]:
    """Every grid combination with no false positive, best first: highest
    AIMING rate, then the strictest settings (closest to `base`)."""
    keys = list(grid)
    out = []
    for values in itertools.product(*(grid[k] for k in keys)):
        try:
            s = dataclasses.replace(base, **dict(zip(keys, values, strict=True)))
        except ValueError:
            continue
        sc = score(frames, s)
        if sc.false_pos == 0:
            out.append((sc, s))

    def looseness(s: MarkerSettings) -> float:
        return (
            -s.min_area_px / 60
            - s.area_ratio_min
            + s.area_ratio_max / 5
            + s.aspect_max / 6
            - s.fill_min
        )

    out.sort(key=lambda x: (-x[0].aiming_found, looseness(x[1])))
    return out
