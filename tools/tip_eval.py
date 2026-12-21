"""Tip model evaluation against green-ring reference runs.

Usage: make tip-eval CARD=<model_card.json> REFS="<run dir> <run dir> ..."
       uv run --project app python tools/tip_eval.py --card <model_card.json>
           <run dir>... [--no-run] [--out DIR] [gate and metric flags]

Example (the gate as run for the 22 Dec decision, offset limit 7 mm):
       make tip-eval CARD=$ISABET_DATA/models/uc/model_card.json \
           REFS="$ISABET_DATA/derived/rehearsal_01" OFFSET_MM_MAX=7

Each REF is a live run folder made with --tip-model fake-marker:green, with
run.json, frames.jsonl and its raw video. For each REF, its raw video is run
again in file mode with --tip-model onnx:<card>, the REF's events
(--events-from), mirroring and f_px (tools/replay_args.py, as make
demo-replay does), the REF's rules override and --audio none, into
<out>/<ref name>/. Then both frames.jsonl are compared frame by frame
(isabet.analysis.tip_eval) and <out>/eval.json and <out>/report.md are
written; the gate is printed as PASS/FAIL per criterion.

<out> defaults to $ISABET_DATA/derived/eval/<model>_<version>. --no-run
compares the candidate runs already in <out> without running again.

Every REF is checked before anything runs. Exit: 0 gate PASS, 1 gate FAIL,
2 a REF, the card or a run is not usable.
"""

from __future__ import annotations

import argparse
import json
import sys
from pathlib import Path

from isabet.analysis.tip_eval import (
    ALERT_WINDOW_MS,
    SCORE_THRESHOLDS,
    Gate,
    RefRun,
    evaluate,
    gate_lines,
    markdown,
    read_jsonl,
)
from isabet.infer.card_from_info import has_tip_class
from isabet.infer.onnx_runner import Card, ModelCardError
from isabet.paths import data_dir, load_rules

sys.path.insert(0, str(Path(__file__).resolve().parent))
from replay_args import ReplayError, replay_args


class RefError(ValueError):
    pass


def _read(path: Path):
    return json.loads(path.read_text(encoding="utf-8"))


def check_ref(ref: Path) -> tuple[list[str], dict, list[str]]:
    """(replay arguments, run.json, warnings) for a REF folder; RefError
    when it cannot be used."""
    if not ref.is_dir():
        raise RefError(f"{ref}: no such folder")
    for name in ("run.json", "frames.jsonl"):
        if not (ref / name).is_file():
            raise RefError(f"{ref}: no {name}; not a run folder")
    warnings: list[str] = []
    try:
        args = replay_args(ref, warn=warnings.append)
    except ReplayError as exc:
        raise RefError(f"{ref}: {exc}") from exc
    video = Path(args[args.index("--video") + 1])
    if not video.is_file():
        raise RefError(
            f"{ref}: raw video {video.name} is listed in run.json but missing; "
            "the REF cannot be run again"
        )
    run = _read(ref / "run.json")
    current = load_rules()["rules_version"]
    if run.get("rules_version") not in (None, current):
        warnings.append(
            f"the REF used rules {run['rules_version']}, rules.json is now "
            f"{current}: end-to-end differences may come from the rules"
        )
    result = ref / "result.json"
    tip = (
        (_read(result).get("models") or {}).get("tip_detector")
        if result.is_file()
        else None
    )
    if result.is_file() and not str(tip).startswith("fake-marker"):
        warnings.append(f"the REF's tip model is {tip}, not the fake marker")
    return args, run, warnings


def run_candidate(ref: Path, args: list[str], run: dict, card: Path, out: Path) -> int:
    from isabet.cli import main as isabet

    out.mkdir(parents=True, exist_ok=True)
    argv = [
        "run",
        "--source",
        "file",
        *args,
        "--tip-model",
        f"onnx:{card}",
        "--events-from",
        str(ref / "frames.jsonl"),
        "--audio",
        "none",
        "--out-dir",
        str(out),
    ]
    override = run.get("rules_override")
    if override:  # the values the REF ran with, not today's file
        path = out / "rules_override.json"
        path.write_text(json.dumps(override["values"], indent=2), encoding="utf-8")
        argv += ["--rules-override", str(path)]
    print("isabet " + " ".join(argv), flush=True)
    return isabet(argv)


def _thresholds(text: str) -> tuple[float, ...]:
    return tuple(float(v) for v in text.split(","))


def main(argv=None) -> int:
    g = Gate()
    p = argparse.ArgumentParser(description=__doc__.splitlines()[0])
    p.add_argument("refs", nargs="+", type=Path, help="REF run folders")
    p.add_argument("--card", required=True, type=Path, help="model_card.json")
    p.add_argument("--out", type=Path, help="eval folder")
    p.add_argument("--no-run", action="store_true", help="reuse the candidate runs")
    p.add_argument("--detection-min", type=float, default=g.detection_min)
    p.add_argument("--false-tips-max", type=float, default=g.false_tips_calibration_max)
    p.add_argument("--median-mm-max", type=float, default=g.median_error_mm_max)
    p.add_argument("--p90-mm-max", type=float, default=g.p90_error_mm_max)
    p.add_argument(
        "--offset-mm-max",
        type=float,
        default=g.offset_mm_max,
        help="limit on the size of the median offset, hypot(dx, dy) in mm",
    )
    p.add_argument(
        "--gate-error",
        choices=("offset_removed", "raw"),
        default=g.error,
        help="which error the gate holds to the mm limits",
    )
    p.add_argument(
        "--thresholds",
        type=_thresholds,
        default=SCORE_THRESHOLDS,
        help="score thresholds for the detection table, comma separated",
    )
    p.add_argument(
        "--alert-window-s",
        type=float,
        default=ALERT_WINDOW_MS / 1000,
        help="alerts of the same id this close in time count as the same",
    )
    a = p.parse_args(argv)
    gate = Gate(
        a.detection_min,
        a.false_tips_max,
        a.median_mm_max,
        a.p90_mm_max,
        a.gate_error,
        offset_mm_max=a.offset_mm_max,
    )

    try:
        card = Card.load(a.card, model_no=2)
    except ModelCardError as exc:
        print(f"tip-eval: {exc}", file=sys.stderr)
        return 2
    d = card.data
    out = a.out or data_dir() / "derived" / "eval" / f"{d['model']}_{d['version']}"
    if not has_tip_class(d):
        out.mkdir(parents=True, exist_ok=True)
        text = (
            f"# Tip model evaluation: {d['model']} {d['version']}\n\n"
            f"Not evaluated: classes {d['output']['classes']} have no tip class "
            "(tip or uc). Only the tip model goes through the pipeline "
            "(infer/onnx_runner.py turns only tip/uc into tips); the bottle "
            "(sise) model is out of scope for tip-eval.\n"
        )
        (out / "report.md").write_text(text, encoding="utf-8")
        print(f"tip-eval: {text.splitlines()[2]}", file=sys.stderr)
        return 2

    checked = {}
    for ref in a.refs:
        try:
            checked[ref] = check_ref(ref)
        except RefError as exc:
            print(f"tip-eval: {exc}", file=sys.stderr)
            return 2
    names = [ref.resolve().name for ref in a.refs]
    if len(set(names)) != len(names):
        print("tip-eval: two REFs have the same folder name", file=sys.stderr)
        return 2

    runs = []
    for ref, name in zip(a.refs, names, strict=True):
        args, run, warnings = checked[ref]
        for w in warnings:
            print(f"{name}: WARNING: {w}", file=sys.stderr)
        cand = out / name
        if not a.no_run:
            code = run_candidate(ref, args, run, card.path.resolve(), cand)
            if code:
                print(f"tip-eval: the candidate run of {name} failed", file=sys.stderr)
                return 2
        if not (cand / "frames.jsonl").is_file():
            print(f"tip-eval: no candidate run in {cand} (--no-run)", file=sys.stderr)
            return 2

        def result(folder: Path):
            f = folder / "result.json"
            return _read(f) if f.is_file() else None

        runs.append(
            RefRun(
                name,
                read_jsonl(ref / "frames.jsonl"),
                read_jsonl(cand / "frames.jsonl"),
                result(ref),
                result(cand),
                warnings,
            )
        )

    ev = evaluate(
        runs,
        model={
            "model": d["model"],
            "version": d["version"],
            "card": str(card.path.resolve()),
            "sha256": d["sha256"]["onnx"],
            "postprocess": d.get("postprocess", {}),
            "refs": [str(ref.resolve()) for ref in a.refs],
        },
        gate=gate,
        thresholds=a.thresholds,
        window_ms=round(a.alert_window_s * 1000),
    )
    out.mkdir(parents=True, exist_ok=True)
    (out / "eval.json").write_text(json.dumps(ev, indent=2) + "\n", encoding="utf-8")
    (out / "report.md").write_text(markdown(ev), encoding="utf-8")
    print("\n".join(gate_lines(ev)))
    print(f"{out / 'report.md'}")
    return 0 if ev["gate"]["pass"] else 1


if __name__ == "__main__":
    sys.exit(main())
