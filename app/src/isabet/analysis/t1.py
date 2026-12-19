"""T1: face model with the head tilted back (docs/plan.md WP3).

Everything here works on plain tables (lists of dicts), so it is unit-tested
with synthetic tables. Per-frame values come from `isabet run` outputs
(frames.jsonl + landmarks.npy); nothing is measured a second way here.

A frame's iris is **valid** when (analysis parameters, not app rules):
  - a face was found and iris_px is known;
  - iris diameter / eye width is in [ratio_min, ratio_max];
  - it is not a jump: |iris_px - m| / m <= jump_max, where m is the median
    iris_px of the earlier frames in the last jump_window_s seconds (by t_ms).
    A fixed time window makes the test independent of the frame rate, and a
    slow real movement (the median follows it) is not a jump. Frames with no
    earlier iris in the window are not tested.
FaceLandmarker returns iris points whenever it finds a face, so "iris found"
equals "face found"; validity is what separates good iris measures from bad.
"""

from __future__ import annotations

import csv
import math
import re
import statistics
from collections import deque
from collections.abc import Iterable, Sequence
from dataclasses import dataclass
from pathlib import Path

import numpy as np

from isabet.measures.eye import eye_width_px

ID_RE = re.compile(r"^T1_(P\d{2})_A(\d{2,3})$")
CSV_FIELDS = (
    "i",
    "t_ms",
    "face",
    "iris_px",
    "eye_w_px",
    "ratio",
    "pitch_deg",
    "ratio_ok",
    "jump",
    "valid",
)


@dataclass(frozen=True)
class Params:
    """Analysis parameters; all are CLI options and printed in the report."""

    ratio_min: float = 0.30  # [Tahmin]
    ratio_max: float = 0.55  # [Tahmin]
    jump_max: float = 0.10  # [Tahmin] relative deviation from the window median
    jump_window_s: float = 0.5  # [Tahmin] length of that window
    pass_ratio: float = 0.95  # PDF: more than 95% of frames
    target_min_deg: float = 20.0  # default: rules.json head_pitch_deg.min
    target_max_deg: float = 60.0  # default: rules.json head_pitch_deg.max
    min_people: int = 5  # plan WP3: T1 needs at least 5 people


def parse_id(stem: str) -> tuple[str, int] | None:
    """("P01", 30) for "T1_P01_A30"; None for any other name."""
    m = ID_RE.match(stem)
    return (m.group(1), int(m.group(2))) if m else None


def _num(v) -> float | None:
    return None if v is None or not math.isfinite(v) else float(v)


def frame_rows(lines: Sequence[dict], landmarks: np.ndarray) -> list[dict]:
    """Per-frame table from frames.jsonl lines and landmarks.npy (N, 478, 3)."""
    if len(lines) != len(landmarks):
        raise ValueError(
            f"{len(lines)} frames.jsonl lines vs {len(landmarks)} landmarks"
        )
    rows = []
    for line, pts in zip(lines, landmarks, strict=True):
        face = bool(line["face"])
        eye_w = eye_width_px(pts) if face and not np.isnan(pts).any() else None
        iris = _num(line.get("iris_px")) if face else None
        rows.append(
            {
                "i": line["i"],
                "t_ms": line["t_ms"],
                "face": face,
                "iris_px": iris,
                "eye_w_px": eye_w,
                "ratio": iris / eye_w if iris and eye_w else None,
                "pitch_deg": _num(line.get("pitch_deg")) if face else None,
            }
        )
    return rows


def mark(rows: Sequence[dict], p: Params) -> list[dict]:
    """Adds ratio_ok, jump and valid to copies of the rows."""
    out = []
    window_ms = p.jump_window_s * 1000
    recent: deque[tuple[int, float]] = deque()  # (t_ms, iris_px) of earlier frames
    for r in rows:
        iris = r["iris_px"]
        while recent and recent[0][0] < r["t_ms"] - window_ms:
            recent.popleft()
        ratio_ok = r["ratio"] is not None and p.ratio_min <= r["ratio"] <= p.ratio_max
        jump = False
        if iris is not None and recent:
            m = statistics.median(v for _, v in recent)
            jump = abs(iris - m) / m > p.jump_max
        valid = bool(r["face"] and iris is not None and ratio_ok and not jump)
        out.append({**r, "ratio_ok": ratio_ok, "jump": jump, "valid": valid})
        if iris is not None:
            recent.append((r["t_ms"], iris))
    return out


def _median(values: list[float]) -> float | None:
    return statistics.median(values) if values else None


def summarize(rows: Sequence[dict], person: str, angle: int, p: Params) -> dict:
    """Aggregates of one recording (marked rows)."""
    n = len(rows)
    iris = [r["iris_px"] for r in rows if r["iris_px"] is not None]
    pitch = [r["pitch_deg"] for r in rows if r["pitch_deg"] is not None]
    valid = sum(r["valid"] for r in rows)
    mean = statistics.fmean(iris) if iris else None
    cv = statistics.pstdev(iris) / mean if len(iris) > 1 and mean else None
    med_pitch = _median(pitch)
    return {
        "person": person,
        "angle_deg": angle,
        "frames": n,
        "face_ratio": sum(r["face"] for r in rows) / n if n else 0.0,
        "valid_iris_ratio": valid / n if n else 0.0,
        "iris_median_px": _median(iris),
        "iris_cv": cv,
        "jumps": sum(r["jump"] for r in rows),
        "pitch_median_deg": med_pitch,
        "pitch_minus_label_deg": None if med_pitch is None else med_pitch - angle,
        "in_target": p.target_min_deg <= angle <= p.target_max_deg,
        "pass": n > 0 and valid / n > p.pass_ratio,
    }


def verdict(summaries: Sequence[dict]) -> str:
    """PASS if every recording in the target range passes."""
    target = [s for s in summaries if s["in_target"]]
    if not target:
        return "NO DATA IN TARGET RANGE"
    return "PASS" if all(s["pass"] for s in target) else "FAIL"


def by_angle(summaries: Sequence[dict]) -> list[dict]:
    """Per angle across people: number of people, mean and worst valid ratio."""
    out = []
    for angle in sorted({s["angle_deg"] for s in summaries}):
        group = [s for s in summaries if s["angle_deg"] == angle]
        ratios = [s["valid_iris_ratio"] for s in group]
        out.append(
            {
                "angle_deg": angle,
                "people": len({s["person"] for s in group}),
                "face_ratio_mean": statistics.fmean(s["face_ratio"] for s in group),
                "valid_iris_ratio_mean": statistics.fmean(ratios),
                "valid_iris_ratio_min": min(ratios),
                "passed": sum(s["pass"] for s in group),
                "recordings": len(group),
            }
        )
    return out


def write_frame_csv(rows: Iterable[dict], path: Path) -> None:
    path.parent.mkdir(parents=True, exist_ok=True)
    with path.open("w", newline="", encoding="utf-8") as f:
        w = csv.DictWriter(f, fieldnames=CSV_FIELDS, extrasaction="ignore")
        w.writeheader()
        for r in rows:
            w.writerow({k: "" if r.get(k) is None else r[k] for k in CSV_FIELDS})


def write_summary_csv(summaries: Sequence[dict], path: Path) -> None:
    path.parent.mkdir(parents=True, exist_ok=True)
    fields = list(summaries[0]) if summaries else ["person", "angle_deg"]
    with path.open("w", newline="", encoding="utf-8") as f:
        w = csv.DictWriter(f, fieldnames=fields)
        w.writeheader()
        for s in summaries:
            w.writerow({k: "" if v is None else v for k, v in s.items()})


def _f(v, spec: str) -> str:
    return "–" if v is None else format(v, spec)


def people(summaries: Sequence[dict]) -> int:
    return len({s["person"] for s in summaries})


def _preliminary(summaries: Sequence[dict], p: Params) -> list[str]:
    n = people(summaries)
    if n >= p.min_people:
        return []
    return [
        "",
        (
            f"**Preliminary:** {n} {'person' if n == 1 else 'people'}. The plan (WP3) "
            f"requires at least {p.min_people} people before T1 decides anything; "
            "read this as an early check of the pipeline and the protocol, not as "
            "the T1 result."
        ),
    ]


def render_markdown(
    summaries: Sequence[dict],
    p: Params,
    versions: dict[str, str],
    skipped: int = 0,
) -> str:
    """docs/feasibility/T1.md: aggregates only, pseudonymous ids."""
    lines = [
        "# T1 — Face model with the head tilted back",
        "",
        (
            "Generated by `make t1-report`. Aggregates only; people are pseudonymous "
            "ids (P01, P02 ...). No images or per-frame data here: per-frame CSVs are "
            "under `$ISABET_DATA/derived/T1/`."
        ),
        "",
        (
            f"**Result: {verdict(summaries)}** — pass if more than "
            f"{p.pass_ratio:.0%} of frames have a valid iris, for every recording "
            f"with a labelled angle in {p.target_min_deg:g}–{p.target_max_deg:g}°."
        ),
        *_preliminary(summaries, p),
        "",
        "## Versions",
        "",
        "| Item | Value |",
        "| --- | --- |",
        *(f"| {k} | `{v}` |" for k, v in versions.items()),
        "",
        "## Parameters",
        "",
        "| Parameter | Value | Source |",
        "| --- | --- | --- |",
        f"| iris / eye width ratio | {p.ratio_min:g}–{p.ratio_max:g} | [Tahmin] |",
        f"| jump: max deviation from the window median | {p.jump_max:.0%} | [Tahmin] |",
        f"| jump: median window | {p.jump_window_s:g} s | [Tahmin] |",
        f"| pass line (valid iris frames) | > {p.pass_ratio:.0%} | PDF |",
        f"| people needed | >= {p.min_people} | plan WP3 |",
        (
            f"| target angle range | {p.target_min_deg:g}–{p.target_max_deg:g}° "
            "| rules.json head_pitch_deg (placeholder, T1 decides) |"
        ),
        "",
        "## Per person and angle",
        "",
        (
            "| Person | Angle | Frames | Face | Valid iris | Iris median px | Iris std/mean "
            "| Jumps | MediaPipe pitch median | Pitch − label | Target | Pass |"
        ),
        "| --- | ---: | ---: | ---: | ---: | ---: | ---: | ---: | ---: | ---: | --- | --- |",
    ]
    for s in sorted(summaries, key=lambda s: (s["person"], s["angle_deg"])):
        lines.append(
            f"| {s['person']} | {s['angle_deg']}° | {s['frames']} "
            f"| {s['face_ratio']:.1%} | {s['valid_iris_ratio']:.1%} "
            f"| {_f(s['iris_median_px'], '.1f')} | {_f(s['iris_cv'], '.3f')} "
            f"| {s['jumps']} | {_f(s['pitch_median_deg'], '+.1f')}° "
            f"| {_f(s['pitch_minus_label_deg'], '+.1f')}° "
            f"| {'yes' if s['in_target'] else 'no'} | {'yes' if s['pass'] else 'no'} |"
        )
    lines += [
        "",
        "## Per angle (all people)",
        "",
        "| Angle | People | Face (mean) | Valid iris (mean) | Valid iris (worst) | Passed |",
        "| ---: | ---: | ---: | ---: | ---: | ---: |",
    ]
    for a in by_angle(summaries):
        lines.append(
            f"| {a['angle_deg']}° | {a['people']} | {a['face_ratio_mean']:.1%} "
            f"| {a['valid_iris_ratio_mean']:.1%} | {a['valid_iris_ratio_min']:.1%} "
            f"| {a['passed']}/{a['recordings']} |"
        )
    lines += [
        "",
        "## Notes",
        "",
        (
            "- The labelled angle is measured independently of MediaPipe (inclinometer "
            "on the head). MediaPipe's pitch is relative to the camera, so "
            '"pitch − label" is meaningful only if the camera was level. '
            "Protocol: the phone stands upright on a tripod (tilt 0°)."
        ),
        (
            "- Valid iris: face found, iris diameter / eye width inside the range "
            "above, and no jump: the iris diameter deviates from the median of the "
            "earlier frames in the window above by more than the limit (a time "
            "window, so independent of fps). FaceLandmarker returns iris points "
            "whenever it finds a face, so "
            '"iris found" alone would equal "face found".'
        ),
        "- Iris std/mean is over all frames with a face, jumps included.",
    ]
    if skipped:
        # Only the count: a non-conforming file name may contain a real name.
        lines += [f"- {skipped} file(s) skipped: name is not `T1_P<nn>_A<angle>`."]
    return "\n".join(lines) + "\n"
