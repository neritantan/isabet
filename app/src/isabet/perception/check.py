"""Pick frames for a visual check of landmarks and measures, and draw them.

Selection rules (analysis rules, not app rules; "high" = at or above the
median of that value over the frames with a face):
  straight     high mean EAR, smallest |pitch| + |yaw|
  left_closed  smallest ear_l while ear_r is high
  right_closed smallest ear_r while ear_l is high
  head_back    largest pitch
  close        smallest dist_mm, or largest iris_px if dist_mm is unknown
"""

from __future__ import annotations

import statistics
from collections.abc import Callable, Sequence
from pathlib import Path

import cv2
import numpy as np

from isabet.contracts import FrameMeasures, Point
from isabet.io.video_file import VideoFileSource
from isabet.perception.draw import annotate

LABELS = ("straight", "left_closed", "right_closed", "head_back", "close")


def _has(row: dict, *keys: str) -> bool:
    return row["face"] and all(row.get(k) is not None for k in keys)


def _median(rows: Sequence[dict], key: Callable[[dict], float]) -> float:
    return statistics.median(key(r) for r in rows)


def _best(rows, key, *, largest=False) -> dict | None:
    if not rows:
        return None
    return (max if largest else min)(rows, key=key)


def pick_frames(rows: Sequence[dict]) -> list[tuple[str, dict]]:
    """(label, frames.jsonl row) for each rule that has a candidate."""
    eyes = [r for r in rows if _has(r, "ear_l", "ear_r")]
    picks: dict[str, dict | None] = {}
    if eyes:

        def mean_ear(r):
            return (r["ear_l"] + r["ear_r"]) / 2

        open_ = [r for r in eyes if mean_ear(r) >= _median(eyes, mean_ear)]
        posed = [r for r in open_ if _has(r, "pitch_deg", "yaw_deg")]
        picks["straight"] = _best(
            posed, lambda r: abs(r["pitch_deg"]) + abs(r["yaw_deg"])
        )
        med_l = _median(eyes, lambda r: r["ear_l"])
        med_r = _median(eyes, lambda r: r["ear_r"])
        picks["left_closed"] = _best(
            [r for r in eyes if r["ear_r"] >= med_r], lambda r: r["ear_l"]
        )
        picks["right_closed"] = _best(
            [r for r in eyes if r["ear_l"] >= med_l], lambda r: r["ear_r"]
        )
    picks["head_back"] = _best(
        [r for r in rows if _has(r, "pitch_deg")],
        lambda r: r["pitch_deg"],
        largest=True,
    )
    dist = [r for r in rows if _has(r, "dist_mm")]
    if dist:
        picks["close"] = _best(dist, lambda r: r["dist_mm"])
    else:
        picks["close"] = _best(
            [r for r in rows if _has(r, "iris_px")],
            lambda r: r["iris_px"],
            largest=True,
        )
    return [(label, picks[label]) for label in LABELS if picks.get(label)]


def measures_from_row(row: dict) -> FrameMeasures:
    fields = {k: row.get(k) for k in FrameMeasures.__dataclass_fields__}
    for k in ("eye_l", "eye_r"):
        if fields[k] is not None:
            fields[k] = Point(**fields[k])
    return FrameMeasures(**fields)


def write_check_images(
    video: Path,
    out_dir: Path,
    picks: Sequence[tuple[str, dict]],
    landmarks: np.ndarray,
    f_source: str,
) -> list[Path]:
    """<out_dir>/<n>_<label>_f<idx>.png, full frame, EAR point indices drawn.

    Frames are read in order from the start (no seeking: phone videos can have
    a variable frame rate), so the images match frames.jsonl exactly.
    """
    out_dir.mkdir(parents=True, exist_ok=True)
    want: dict[int, list[tuple[int, str, dict]]] = {}
    for n, (label, row) in enumerate(picks, start=1):
        want.setdefault(row["i"], []).append((n, label, row))
    paths = []
    with VideoFileSource(video) as src:
        last = max(want)
        for frame in src.frames():
            for n, label, row in want.get(frame.idx, []):
                if frame.t_ms != row["t_ms"]:
                    raise ValueError(
                        f"frame {frame.idx}: t_ms {frame.t_ms} != {row['t_ms']}"
                    )
                pts = landmarks[frame.idx]
                img = annotate(
                    frame.bgr,
                    None if np.isnan(pts).all() else pts,
                    measures_from_row(row),
                    f_source=f_source,
                    numbers=True,
                )
                path = out_dir / f"{n}_{label}_f{frame.idx}.png"
                cv2.imwrite(str(path), img)
                paths.append(path)
            if frame.idx >= last:
                break
    return sorted(paths)
