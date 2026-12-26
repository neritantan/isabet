"""Tip model evaluation against green-ring reference runs.

Usage: make tip-eval CARD=<model_card.json> REFS="<run dir> <run dir> ..."
       uv run --project app python tools/tip_eval.py --card <model_card.json>
           <run dir>... [--no-run] [--out DIR] [gate and metric flags]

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

REFs can be video files instead of run folders. The reference is then every
<video>.<labeler>.clicks.json next to the video, or in --clicks-dir
(isabet.analysis.tip_clicks: format, metrics and gate). The video is run once
with the card and measured on every labeled frame. <out> then defaults to
.../eval/<model>_<version>_clicks. Folders and videos cannot be mixed.

--two-stage <FROZEN.json> instead of --card evaluates the bottle and tip models
together (isabet.infer.two_stage), with either kind of REF.
--bottle-every-frame runs the bottle model on every frame instead of at the
frozen rate, to compare with measurements made that way. <out> gets the suffix
_two_stage or _two_stage_every_frame.

Every REF is checked before anything runs. Exit: 0 gate PASS, 1 gate FAIL,
2 a REF, the card or a run is not usable.
"""

from __future__ import annotations

import argparse
import json
import sys
from pathlib import Path

from isabet.analysis.tip_clicks import (
    ClickRun,
    Clicks,
    ClicksError,
    check_video,
    clicks_markdown,
    evaluate_clicks,
    find_clicks,
    read_clicks,
)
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
from isabet.infer.two_stage import frozen_tip_card
from isabet.paths import data_dir, load_rules

sys.path.insert(0, str(Path(__file__).resolve().parent))
from replay_args import ReplayError, replay_args

VIDEO_SUFFIXES = (".mp4", ".mov", ".mkv", ".avi")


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


def run_candidate(
    ref: Path,
    args: list[str],
    run: dict,
    card: Path,
    out: Path,
    tip_model: str | None = None,
) -> int:
    """`tip_model`: the --tip-model to use instead of the card's own."""
    from isabet.cli import main as isabet

    out.mkdir(parents=True, exist_ok=True)
    argv = [
        "run",
        "--source",
        "file",
        *args,
        "--tip-model",
        tip_model or f"onnx:{card}",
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


# ---- clicked labels ----


def is_video(ref: Path) -> bool:
    return not ref.is_dir() and ref.suffix.lower() in VIDEO_SUFFIXES


def video_size_and_frames(video: Path) -> tuple[int, int, int]:
    """Upright width and height, and the number of frames that decode (the
    container's own count can be wrong)."""
    import cv2
    from isabet.io.video_file import VideoFileSource

    with VideoFileSource(video) as src:
        width, height = src.info.width, src.info.height
    cap = cv2.VideoCapture(str(video))
    n = 0
    while cap.grab():
        n += 1
    cap.release()
    return width, height, n


def check_video_ref(video: Path, clicks_dir: Path | None) -> list[Clicks]:
    """The click files of a video, checked against it; RefError when there is
    none or one does not fit."""
    if not video.is_file():
        raise RefError(f"{video}: no such video")
    try:
        files = find_clicks(video, clicks_dir)
        if not files:
            raise RefError(
                f"{video}: no {video.stem}.<labeler>.clicks.json in "
                f"{clicks_dir or video.parent}"
            )
        clicks = [read_clicks(path, labeler) for labeler, path in files.items()]
        size = video_size_and_frames(video)
        for c in clicks:
            check_video(c, *size, video.name)
    except ValueError as exc:  # ClicksError, or the video cannot be read
        raise RefError(str(exc)) from exc
    return clicks


def read_click_run(video: Path, clicks: list[Clicks], cand: Path, tip: str) -> ClickRun:
    """The candidate run in `cand`, checked: it is of this video and model, and
    complete."""
    for name in ("run.json", "result.json", "frames.jsonl"):
        if not (cand / name).is_file():
            raise RefError(f"no candidate run in {cand} ({name} is missing)")
    v = _read(cand / "run.json")["video"]
    if Path(v["path"]).resolve() != video.resolve():
        raise RefError(f"{cand}: the run is of {v['path']}, not {video}")
    ran = (_read(cand / "result.json").get("models") or {}).get("tip_detector")
    if ran != tip:
        raise RefError(f"{cand}: the run used {ran}, not {tip}")
    for c in clicks:
        check_video(c, v["width"], v["height"], v["frames_total"], f"the run in {cand}")
    return ClickRun(
        video.stem, clicks, read_jsonl(cand / "frames.jsonl"), v["mirrored"]
    )


def run_clicks(
    a, card: Card, gate: Gate, out: Path, model: dict, tip_model: str
) -> int:
    from isabet.cli import main as isabet

    names = [ref.stem for ref in a.refs]
    if len(set(names)) != len(names):
        print("tip-eval: two videos have the same name", file=sys.stderr)
        return 2
    try:
        checked = [check_video_ref(ref, a.clicks_dir) for ref in a.refs]
        for c in (c for clicks in checked for c in clicks):
            for w in c.warnings:
                print(f"tip-eval: WARNING: {w}", file=sys.stderr)
        runs = []
        for video, clicks in zip(a.refs, checked, strict=True):
            cand = out / video.stem
            if not a.no_run:
                cand.mkdir(parents=True, exist_ok=True)
                argv = ["run", "--source", "file", "--video", str(video.resolve())]
                argv += ["--tip-model", tip_model]
                argv += ["--audio", "none", "--out-dir", str(cand)]
                print("isabet " + " ".join(argv), flush=True)
                if isabet(argv):
                    raise RefError(f"the candidate run of {video.name} failed")
            kind = tip_model.partition(":")[0]
            tip = f"{kind}:{card.data['model']}-{card.data['version']}"
            runs.append(read_click_run(video, clicks, cand, tip))
        ev = evaluate_clicks(runs, model=model, gate=gate)
    except (RefError, ClicksError) as exc:
        print(f"tip-eval: {exc}", file=sys.stderr)
        return 2
    code = write_eval(ev, clicks_markdown(ev), out)
    for w in ev["warnings"]:
        print(f"WARNING: {w}")
    return code


def write_eval(ev: dict, report: str, out: Path) -> int:
    out.mkdir(parents=True, exist_ok=True)
    (out / "eval.json").write_text(json.dumps(ev, indent=2) + "\n", encoding="utf-8")
    (out / "report.md").write_text(report, encoding="utf-8")
    print("\n".join(gate_lines(ev)))
    print(f"{out / 'report.md'}")
    return 0 if ev["gate"]["pass"] else 1


def _thresholds(text: str) -> tuple[float, ...]:
    return tuple(float(v) for v in text.split(","))


def main(argv=None) -> int:
    g = Gate()
    p = argparse.ArgumentParser(description=__doc__.splitlines()[0])
    p.add_argument("refs", nargs="+", type=Path, help="REF run folders, or videos")
    which = p.add_mutually_exclusive_group(required=True)
    which.add_argument("--card", type=Path, help="model_card.json of a tip model")
    which.add_argument(
        "--two-stage", type=Path, metavar="FROZEN_JSON", help="bottle + tip models"
    )
    p.add_argument(
        "--bottle-every-frame",
        action="store_true",
        help="--two-stage: the bottle model on every frame, not at the frozen rate",
    )
    p.add_argument("--out", type=Path, help="eval folder")
    p.add_argument(
        "--clicks-dir", type=Path, help="video REFs: folder of the click files"
    )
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
    clicks = any(map(is_video, a.refs))
    if clicks and not all(map(is_video, a.refs)):
        p.error("give run folders or videos, not both")
    if clicks:
        # They have no meaning against clicks; do not let them look applied.
        for flag in ("false_tips_max", "offset_mm_max", "gate_error"):
            if getattr(a, flag) != p.get_default(flag):
                p.error(f"--{flag.replace('_', '-')} is for green-ring REFs only")
    elif a.clicks_dir:
        p.error("--clicks-dir is for video REFs only")
    if a.bottle_every_frame and not a.two_stage:
        p.error("--bottle-every-frame needs --two-stage")
    gate = Gate(
        a.detection_min,
        a.false_tips_max,
        a.median_mm_max,
        a.p90_mm_max,
        a.gate_error,
        offset_mm_max=a.offset_mm_max,
    )

    try:
        path = frozen_tip_card(a.two_stage) if a.two_stage else a.card
        card = Card.load(path, model_no=2)
    except ModelCardError as exc:
        print(f"tip-eval: {exc}", file=sys.stderr)
        return 2
    d = card.data
    kind, source, suffix = "onnx", card.path, ""
    if a.two_stage:
        kind, source, suffix = "two-stage", a.two_stage, "_two_stage"
        if a.bottle_every_frame:
            kind, suffix = "two-stage-every-frame", "_two_stage_every_frame"
    tip_model = f"{kind}:{source.resolve()}"
    out = a.out or data_dir() / "derived" / "eval" / (
        f"{d['model']}_{d['version']}{suffix}" + ("_clicks" if clicks else "")
    )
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

    model = {
        "model": d["model"],
        "version": d["version"],
        "card": str(card.path.resolve()),
        "sha256": d["sha256"]["onnx"],
        "postprocess": d.get("postprocess", {}),
        "refs": [str(ref.resolve()) for ref in a.refs],
    }
    if a.two_stage:
        model["tip_model"] = tip_model
    if clicks:
        return run_clicks(a, card, gate, out, model, tip_model)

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
            code = run_candidate(ref, args, run, card.path.resolve(), cand, tip_model)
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
        model=model,
        gate=gate,
        thresholds=a.thresholds,
        window_ms=round(a.alert_window_s * 1000),
    )
    return write_eval(ev, markdown(ev), out)


if __name__ == "__main__":
    sys.exit(main())
