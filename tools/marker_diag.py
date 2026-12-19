"""Fake-marker diagnostics and tuning on a saved live run.

Usage: uv run --project app python tools/marker_diag.py <run folder>
           [--marker red | --marker file.json] [--out <folder>] [--tune]
           [--save N]

The run folder must have raw.mp4 (or raw.avi) without dropped frames,
frames.jsonl and run.json (live mode, saving on). Face landmarks are found
again on raw video (cached in <out>/landmarks.npy). Writes <out>/blobs.csv
(every blob: frame, state, area, aspect, fill, ratio, reason) and
<out>/marker_diag.md, and prints the report. <out> defaults to
<run folder>/check. --tune scores a grid of size and shape settings on the
cached blobs and reports the best with no false positive. --save N writes N
missed AIMING frames and every false positive frame, with the blobs drawn, as
JPEG into <out> for a look by eye. Data stays under $ISABET_DATA.
"""

from __future__ import annotations

import argparse
import csv
import json
import sys
from pathlib import Path

import cv2
import numpy as np
from isabet.analysis import marker_diag as md
from isabet.infer.fake_marker import MarkerSettings

FIELDS = (
    "min_area_px",
    "area_ratio_min",
    "area_ratio_max",
    "aspect_min",
    "aspect_max",
    "fill_min",
)


def raw_video(run_dir: Path, run: dict) -> Path:
    raw = next(
        (v for v in run.get("videos") or [] if v["file"].startswith("raw.")), None
    )
    if raw is None:
        sys.exit(f"marker_diag: no raw video in {run_dir}/run.json")
    if raw["dropped"]:
        sys.exit(f"marker_diag: {raw['file']}: {raw['dropped']} frame(s) dropped")
    return run_dir / raw["file"]


def landmarks(video: Path, mirrored, cache: Path, n: int) -> np.ndarray:
    if cache.is_file():
        pts = np.load(cache)
        if len(pts) == n:
            return pts
    from isabet.io.video_file import VideoFileSource
    from isabet.perception.face import FaceLandmarkerVideo, default_model_path

    out = np.full((n, 478, 3), np.nan, np.float32)
    with (
        FaceLandmarkerVideo(default_model_path()) as tracker,
        VideoFileSource(video, mirrored=mirrored) as src,
    ):
        for frame in src.frames():
            if frame.idx >= n:
                break
            face = tracker.detect(frame.bgr, frame.t_ms)
            if face is not None:
                out[frame.idx] = face.points
    np.save(cache, out)
    return out


def collect(
    run_dir: Path, s: MarkerSettings, out: Path, negatives=None
) -> list[md.FrameBlobs]:
    lines, run = md.read_run(run_dir)
    video = raw_video(run_dir, run)
    mirrored = (run.get("video") or {}).get("mirrored")
    pts = landmarks(video, mirrored, out / "landmarks.npy", len(lines))
    scales = md.calibrated_scales(lines, run, md.run_rules(run))
    frames = []
    from isabet.io.video_file import VideoFileSource

    with VideoFileSource(video, mirrored=mirrored) as src:
        for frame in src.frames():
            k = frame.idx
            if k >= len(lines):
                break
            line = lines[k]
            f = md.FrameBlobs(
                k, line["state"], line.get("tip") is not None, scales[k], []
            )
            wanted = (
                line["state"] == "AIMING"
                or (negatives is None and line["state"] in ("CALIBRATION", "SETUP"))
                or (negatives is not None and md.in_ranges(k, negatives))
            )
            if wanted and not np.isnan(pts[k]).all():
                f.blobs = md.frame_blobs(frame.bgr, pts[k], scales[k], s)
            frames.append(f)
    md.mark_negatives(frames, [x["t_ms"] for x in lines], ranges=negatives)
    return frames


def write_csv(path: Path, frames, s: MarkerSettings) -> None:
    with path.open("w", newline="") as fh:
        w = csv.writer(fh)
        w.writerow(
            [
                "frame",
                "state",
                "scale",
                "area",
                "aspect",
                "fill",
                "ratio",
                "colour",
                "reason",
            ]
        )
        for f in frames:
            for b in f.blobs:
                w.writerow(
                    [
                        f.k,
                        f.state,
                        f.scale,
                        b.area,
                        b.aspect,
                        b.fill,
                        b.ratio,
                        "strict" if b.strict else "loose",
                        md.reason(b, s),
                    ]
                )


def settings_table(before: MarkerSettings, after: MarkerSettings | None) -> list[str]:
    rows = ["| Setting | Now | Proposed |", "| --- | --- | --- |"]
    for k in FIELDS:
        a = getattr(before, k)
        b = getattr(after, k) if after else a
        mark = " **[Estimate]**" if after and a != b else ""
        rows.append(f"| {k} | {a} | {b}{mark} |")
    return rows


def negative_text(negatives) -> str:
    if negatives is not None:
        spans = ",".join(f"{a}-{b}" if a != b else f"{a}" for a, b in negatives)
        return f"frames {spans}, checked by eye to have no bottle"
    return (
        f"CALIBRATION/SETUP, no logged tip, not in the {md.NEGATIVE_MARGIN_MS} ms "
        "before AIMING"
    )


def report(
    frames, s: MarkerSettings, best: MarkerSettings | None, negatives=None
) -> str:
    sc = md.score(frames, s)
    out = ["# Fake-marker diagnostics", ""]
    out.append(
        f"AIMING frames: {sc.aiming}; tip found {sc.aiming_found} "
        f"({100 * sc.rate:.0f}%). Negative frames ({negative_text(negatives)}): {sc.negative}; false positives {sc.false_pos}."
    )
    ag = md.agreement(frames, s)
    out += [
        "",
        (
            "AIMING frames, tip in the live log / in this re-run on the raw video: "
            f"both {ag[True, True]}, live only {ag[True, False]}, re-run only "
            f"{ag[False, True]}, neither {ag[False, False]}. They differ where the "
            "video's compression changed the colours; read the figures below as "
            "about the re-run."
        ),
    ]
    out += ["", "## Why blobs are refused (now)", ""]
    for name, which in (("AIMING", md.is_positive), ("negative", md.is_negative)):
        c = md.reason_counts(frames, s, which)
        out.append(f"- {name}: " + ", ".join(f"{r} {c.get(r, 0)}" for r in md.REASONS))
    miss = md.missed_reasons(frames, s)
    out.append(
        "- AIMING frames without a tip, the closest blob refused by: "
        + (", ".join(f"{k} {v}" for k, v in miss.most_common()) or "none")
    )
    out += ["", "## Blobs in the colour range on AIMING frames", ""]
    blobs = [b for f in frames if md.is_positive(f) for b in f.blobs if b.strict]
    for name, vals in (
        ("area px", [b.area for b in blobs]),
        ("aspect", [b.aspect for b in blobs]),
        ("fill", [b.fill for b in blobs]),
        ("area / expected", [b.ratio for b in blobs if b.ratio is not None]),
        ("area mm2 (at the calibrated scale)", md.areas_mm2(frames, s)),
    ):
        out.append(f"- {name}: {md.distribution(vals)}")
    out.append(
        f"- marker_size_mm now {list(s.marker_size_mm)} = "
        f"{s.marker_size_mm[0] * s.marker_size_mm[1]:.0f} mm2 expected"
    )
    if best is not None:
        bs = md.score(frames, best)
        out += [
            "",
            "## Proposed settings (no false positive on the negative frames)",
            "",
        ]
        out += settings_table(s, best)
        out += [
            "",
            (
                f"AIMING tip found: {sc.aiming_found}/{sc.aiming} ({100 * sc.rate:.0f}%) -> "
                f"{bs.aiming_found}/{bs.aiming} ({100 * bs.rate:.0f}%); false positives "
                f"{sc.false_pos} -> {bs.false_pos} on {bs.negative} negative frames."
            ),
        ]
        miss = md.missed_reasons(frames, best)
        out.append(
            "Still missed, the closest blob refused by: "
            + (", ".join(f"{k} {v}" for k, v in miss.most_common()) or "none")
        )
    return "\n".join(out) + "\n"


def save_frames(run_dir, frames, s, out: Path, n: int) -> None:
    _, run = md.read_run(run_dir)
    video = raw_video(run_dir, run)
    missed = [f.k for f in frames if md.is_positive(f) and md.detected(f, s) is None]
    pick = set(missed[:: max(1, len(missed) // n)][:n])
    pick |= set(md.score(frames, s).false_pos_frames)
    by_k = {f.k: f for f in frames}
    from isabet.io.video_file import VideoFileSource

    colours = {"accepted": (0, 255, 0), "colour": (128, 128, 128)}
    with VideoFileSource(
        video, mirrored=(run.get("video") or {}).get("mirrored")
    ) as src:
        for frame in src.frames():
            if frame.idx not in pick:
                continue
            img = frame.bgr.copy()
            for b in by_k[frame.idx].blobs:
                x, y, w, h = b.box
                r = md.reason(b, s)
                cv2.rectangle(
                    img, (x, y), (x + w, y + h), colours.get(r, (0, 0, 255)), 2
                )
                cv2.putText(
                    img,
                    f"{r} a{b.area} r{b.ratio} as{b.aspect:.1f} f{b.fill:.2f}",
                    (x, max(12, y - 4)),
                    cv2.FONT_HERSHEY_SIMPLEX,
                    0.5,
                    (0, 255, 255),
                    1,
                )
            state = by_k[frame.idx].state
            cv2.imwrite(str(out / f"{state.lower()}_{frame.idx:05d}.jpg"), img)


def main(argv=None) -> int:
    ap = argparse.ArgumentParser(description=__doc__.splitlines()[0])
    ap.add_argument("run_dir", type=Path)
    ap.add_argument(
        "--marker",
        default="red",
        help="a preset name (infer/presets/<name>.json) or a settings file, "
        "as in --tip-model fake-marker:<...>",
    )
    ap.add_argument("--out", type=Path)
    ap.add_argument(
        "--negatives",
        type=md.parse_ranges,
        help="frame ranges with no bottle, checked by eye, e.g. 40-320,680-730 "
        "(default: CALIBRATION/SETUP frames without a logged tip)",
    )
    ap.add_argument("--tune", action="store_true")
    ap.add_argument("--save", type=int, default=0)
    a = ap.parse_args(argv)
    s = MarkerSettings.from_file(Path(a.marker))
    out = a.out or a.run_dir / "check"
    out.mkdir(parents=True, exist_ok=True)
    frames = collect(a.run_dir, s, out, a.negatives)
    write_csv(out / "blobs.csv", frames, s)
    best = None
    if a.tune:
        ranked = md.tune(frames, s)
        best = ranked[0][1] if ranked else None
        if best is not None:
            (out / "proposed.json").write_text(
                json.dumps({k: getattr(best, k) for k in FIELDS}, indent=2) + "\n"
            )
    text = report(frames, s, best, a.negatives)
    (out / "marker_diag.md").write_text(text)
    print(text, end="")
    if a.save:
        save_frames(a.run_dir, frames, best or s, out, a.save)
    return 0


if __name__ == "__main__":
    sys.exit(main())
