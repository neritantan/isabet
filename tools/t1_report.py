"""T1 report: face and iris reliability with the head tilted back.

Usage: make t1-report DIR=/srv/isabet-data/feasibility/T1
       uv run --project app python tools/t1_report.py <dir> [options]

For every video T1_P<nn>_A<angle>.<ext> in <dir> (other names are skipped with
a warning), `isabet run` outputs are reused from <derived>/<ID>/ or produced
there (one video at a time; mirroring and focal length come from the
recording's meta.json). Writes <derived>/<ID>/t1_frames.csv,
<derived>/t1_summary.csv and the aggregate report (default docs/feasibility/T1.md).
"""

from __future__ import annotations

import argparse
import json
import sys
from pathlib import Path

import numpy as np
from isabet.analysis import t1
from isabet.paths import REPO, data_dir, load_rules

VIDEO_EXT = {".avi", ".mp4", ".mov", ".mkv"}
COMPANION = (".meta.json", ".frames.csv")
RUN_OUTPUTS = ("frames.jsonl", "landmarks.npy", "run.json")


def _parser() -> argparse.ArgumentParser:
    all_rules = load_rules()
    rules = all_rules["head_pitch_deg"]
    d = t1.Params(
        target_min_deg=rules["min"],
        target_max_deg=rules["max"],
        ear_closed_ratio=all_rules["ear"]["closed_ratio"],
    )
    ap = argparse.ArgumentParser(description=__doc__.splitlines()[0])
    ap.add_argument("dir", type=Path, help="folder with T1 recordings")
    ap.add_argument("--derived", type=Path, default=data_dir() / "derived" / "T1")
    ap.add_argument("--out-md", type=Path, default=REPO / "docs/feasibility/T1.md")
    ap.add_argument("--reprocess", action="store_true", help="rerun isabet run")
    ap.add_argument("--ratio-min", type=float, default=d.ratio_min)
    ap.add_argument("--ratio-max", type=float, default=d.ratio_max)
    ap.add_argument("--jump-max", type=float, default=d.jump_max)
    ap.add_argument("--jump-window-s", type=float, default=d.jump_window_s)
    ap.add_argument("--ear-closed-ratio", type=float, default=d.ear_closed_ratio)
    ap.add_argument("--blink-score-min", type=float, default=d.blink_score_min)
    ap.add_argument("--pass-ratio", type=float, default=d.pass_ratio)
    ap.add_argument("--target-min-deg", type=float, default=d.target_min_deg)
    ap.add_argument("--target-max-deg", type=float, default=d.target_max_deg)
    ap.add_argument("--min-people", type=int, default=d.min_people)
    return ap


def find_recordings(folder: Path) -> tuple[list[tuple[str, int, Path]], list[str]]:
    """(person, angle, video) sorted, and names of skipped files."""
    found, skipped = [], []
    for f in sorted(folder.iterdir()):
        if not f.is_file() or f.name.endswith(COMPANION):
            continue
        parsed = t1.parse_id(f.stem) if f.suffix.lower() in VIDEO_EXT else None
        if parsed is None:
            skipped.append(f.name)
        else:
            found.append((*parsed, f))
    return found, skipped


def ensure_run(video: Path, out: Path, reprocess: bool) -> None:
    if not reprocess and all((out / n).is_file() for n in RUN_OUTPUTS):
        return
    from isabet.perception.face import FaceLandmarkerVideo, default_model_path
    from isabet.pipeline import run_file

    model = default_model_path()
    with FaceLandmarkerVideo(model) as tracker:
        run_file(video, out, tracker=tracker, model=model)


def load_run(out: Path) -> tuple[list[dict], np.ndarray, dict]:
    with (out / "frames.jsonl").open(encoding="utf-8") as f:
        lines = [json.loads(s) for s in f]
    run = json.loads((out / "run.json").read_text(encoding="utf-8"))
    return lines, np.load(out / "landmarks.npy"), run


def versions(runs: list[dict]) -> dict[str, str]:
    """Distinct versions over all runs, plus the report's own commit."""
    from isabet.record.meta import app_version, git_commit

    def distinct(key) -> str:
        return ", ".join(sorted({str(key(r)) for r in runs})) or "–"

    return {
        "report app_version": app_version(),
        "report git_commit": git_commit() or "unknown",
        "run app_version": distinct(lambda r: r["app_version"]),
        "run git_commit": distinct(lambda r: r["git_commit"]),
        "rules_version": distinct(lambda r: r["rules_version"]),
        "face model sha256": distinct(lambda r: r["model"]["sha256"]),
        "mirrored (run.json)": distinct(lambda r: r["video"]["mirrored"]),
    }


def main(argv: list[str] | None = None) -> int:
    a = _parser().parse_args(argv)
    p = t1.Params(
        ratio_min=a.ratio_min,
        ratio_max=a.ratio_max,
        jump_max=a.jump_max,
        jump_window_s=a.jump_window_s,
        ear_closed_ratio=a.ear_closed_ratio,
        blink_score_min=a.blink_score_min,
        pass_ratio=a.pass_ratio,
        target_min_deg=a.target_min_deg,
        target_max_deg=a.target_max_deg,
        min_people=a.min_people,
    )
    if not a.dir.is_dir():
        print(f"t1-report: {a.dir} is not a folder", file=sys.stderr)
        return 2
    recordings, skipped = find_recordings(a.dir)
    for name in skipped:
        print(
            f"WARNING: skipped {name}: name is not T1_P<nn>_A<angle>", file=sys.stderr
        )
    if not recordings:
        print(f"t1-report: no T1_P<nn>_A<angle> videos in {a.dir}", file=sys.stderr)
        return 1
    summaries, runs = [], []
    for person, angle, video in recordings:
        out = a.derived / video.stem
        print(f"{video.stem}: {'processing' if a.reprocess else 'outputs'} in {out}")
        ensure_run(video, out, a.reprocess)
        lines, landmarks, run = load_run(out)
        rows = t1.mark(t1.frame_rows(lines, landmarks), p)
        t1.write_frame_csv(rows, out / "t1_frames.csv")
        h = run.get("video", {}).get("height")
        summaries.append(t1.summarize(rows, person, angle, p, image_h=h))
        runs.append(run)
    t1.write_summary_csv(summaries, a.derived / "t1_summary.csv")
    a.out_md.parent.mkdir(parents=True, exist_ok=True)
    a.out_md.write_text(
        t1.render_markdown(summaries, p, versions(runs), skipped=len(skipped)),
        encoding="utf-8",
    )
    print(
        f"result: {t1.verdict(summaries)} -> {a.out_md}, {a.derived / 't1_summary.csv'}"
    )
    return 0


if __name__ == "__main__":
    sys.exit(main())
