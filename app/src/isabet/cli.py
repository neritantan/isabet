"""The `isabet` command line tool."""

from __future__ import annotations

import argparse
import importlib
import os
import sys
from pathlib import Path

DEFAULT_DATA = "/srv/isabet-data"
PACKAGES = ("mediapipe", "cv2", "numpy", "onnxruntime")


def _report(ok: bool, label: str, detail: str = "") -> bool:
    status = "OK" if ok else "MISSING"
    print(f"[{status}] {label}" + (f": {detail}" if detail else ""))
    return ok


def cmd_doctor(_args: argparse.Namespace) -> int:
    results = []

    ver = sys.version_info
    results.append(
        _report(
            (ver.major, ver.minor) == (3, 12),
            "Python 3.12",
            f"{ver.major}.{ver.minor}.{ver.micro}",
        )
    )

    for name in PACKAGES:
        try:
            module = importlib.import_module(name)
        except Exception as exc:  # noqa: BLE001 - an import can fail in any way
            results.append(_report(False, name, f"cannot be imported ({exc})"))
        else:
            version = getattr(module, "__version__", "unknown version")
            results.append(_report(True, name, version))

    data = Path(os.environ.get("ISABET_DATA", DEFAULT_DATA))
    data_ok = data.is_dir() and os.access(data, os.W_OK | os.X_OK)
    results.append(_report(data_ok, "ISABET_DATA exists and is writable", str(data)))

    model = data / "models" / "face_landmarker.task"
    results.append(_report(model.is_file(), "face_landmarker.task", str(model)))

    if all(results):
        print("All checks OK.")
        return 0
    print(f"{results.count(False)} check(s) MISSING.")
    return 1


def cmd_check_audio(_args: argparse.Namespace) -> int:
    from isabet.audio_files import audio_problems

    problems = audio_problems()
    for line in problems:
        print(f"[MISSING] {line}")
    if problems:
        print("Run `make audio` to generate the draft audio files.")
        return 1
    print("All alert audio files OK.")
    return 0


def cmd_run(args: argparse.Namespace) -> int:
    """isabet run: file mode here; --source camera is live mode (isabet.live)."""
    if args.source == "camera":
        from isabet.live import cmd_live

        return cmd_live(args)
    from isabet.infer.two_stage import KINDS

    missing = []
    kind = args.tip_model.split(":")[0] if args.tip_model else None
    if kind not in (None, "scripted", "fake-marker", "log", "onnx", *KINDS):
        missing.append(f"--tip-model {args.tip_model.split(':')[0]}")
    if missing:
        print(f"isabet run: {', '.join(missing)} not implemented yet", file=sys.stderr)
        return 2
    if not args.video or not args.out_dir:
        print("isabet run --source file needs --video and --out-dir", file=sys.stderr)
        return 2
    from isabet.guidance.rules import load_rules_override

    try:
        rules, rules_override = load_rules_override(args.rules_override)
    except (OSError, ValueError, TypeError) as exc:
        print(f"isabet run: --rules-override: {exc}", file=sys.stderr)
        return 2

    from isabet.perception.face import FaceLandmarkerVideo, default_model_path
    from isabet.pipeline import LogAudio, NoAudio, run_file

    models: dict = {}
    if kind == "fake-marker":
        from isabet.infer.fake_marker import FakeMarker, MarkerSettings

        settings = None
        if ":" in args.tip_model:
            path = Path(args.tip_model.split(":", 1)[1])
            try:
                settings = MarkerSettings.from_file(path)
            except (OSError, ValueError, TypeError) as exc:
                print(
                    f"isabet run: fake-marker settings {path}: {exc}", file=sys.stderr
                )
                return 2
        models = {
            "tip_detector": FakeMarker(settings),
            "names": {"tip_detector": "fake-marker"},
        }
    elif kind == "onnx":
        from isabet.infer.onnx_runner import ModelCardError, OnnxTipDetector

        try:
            tip = OnnxTipDetector.from_card(Path(args.tip_model.removeprefix("onnx:")))
        except ModelCardError as exc:
            print(f"isabet run: --tip-model {args.tip_model}: {exc}", file=sys.stderr)
            return 2
        models = {"tip_detector": tip, "names": {"tip_detector": tip.name}}
    elif kind in KINDS:
        from isabet.infer.onnx_runner import ModelCardError
        from isabet.infer.two_stage import two_stage_from_flag

        try:
            tip = two_stage_from_flag(args.tip_model)
        except ModelCardError as exc:
            print(f"isabet run: --tip-model {args.tip_model}: {exc}", file=sys.stderr)
            return 2
        models = {"tip_detector": tip, "names": tip.names}
    elif kind == "log":
        from isabet.infer.log_tip import log_tip_model

        try:
            tip = log_tip_model(Path(args.tip_model.removeprefix("log:")))
        except (OSError, ValueError, KeyError, TypeError) as exc:
            print(f"isabet run: --tip-model {args.tip_model}: {exc}", file=sys.stderr)
            return 2
        models = {"tip_detector": tip, "names": {"tip_detector": tip.name}}
    elif kind == "scripted":
        from isabet.events.scripted import ScriptedEventDetector
        from isabet.infer.scripted import ScriptedModels
        from isabet.paths import load_json

        script = Path(args.tip_model.removeprefix("scripted:"))
        if not script.is_file():
            print(f"isabet run: no such scenario file: {script}", file=sys.stderr)
            return 2
        scenario = load_json(script)
        fake = ScriptedModels(scenario)
        name = f"scripted:{fake.name}"
        models = {
            "tip_detector": fake,
            "drop_classifier": fake,
            "event_detector": ScriptedEventDetector.from_scenario(scenario),
            "names": {
                "tip_detector": name,
                "drop_classifier": name,
                "event_detector": name,
            },
        }

    # --audio speaker / --show in file mode: a demo replay, at the video's speed.
    if args.audio == "speaker":
        from isabet.io.audio import SpeakerAudio

        audio = SpeakerAudio()
    else:
        audio = LogAudio() if args.audio == "log" else NoAudio()
    window = None
    if args.show:
        from isabet.io.window import Window, has_display

        window = Window("isabet replay") if has_display() else None
        if window is None:
            print("no display: running without a window")
    events_by_frame = None
    if args.events_from:
        from isabet.pipeline import events_from_frames_log

        try:
            events_by_frame = events_from_frames_log(Path(args.events_from))
        except (OSError, ValueError, KeyError, TypeError) as exc:
            print(f"isabet run: --events-from: {exc}", file=sys.stderr)
            return 2
    model = default_model_path()
    with FaceLandmarkerVideo(model) as tracker:
        run_file(
            Path(args.video),
            Path(args.out_dir),
            tracker=tracker,
            model=model,
            focal_px=args.focal_px,
            assume_focal_px=args.assume_focal_px,
            mirrored=args.mirrored,
            out_video=Path(args.out_video) if args.out_video else None,
            tip_detector=models.get("tip_detector"),
            drop_classifier=models.get("drop_classifier"),
            event_detector=models.get("event_detector"),
            models=models.get("names"),
            second_drug_enabled=args.second_drug,
            audio=audio,
            rules=rules,
            rules_override=rules_override,
            window=window,
            realtime=args.audio == "speaker" or window is not None,
            events_by_frame=events_by_frame,
        )
        if window is not None:
            window.close()
    return 0


def _bool(text: str) -> bool:
    if text not in ("true", "false"):
        raise argparse.ArgumentTypeError("expected true or false")
    return text == "true"


def add_run_arguments(run: argparse.ArgumentParser) -> None:
    run.add_argument("--source", choices=("camera", "file"), required=True)
    run.add_argument("--video", help="input video (--source file)")
    run.add_argument(
        "--out-dir",
        help="exact output folder: frames.jsonl, run.json, video; "
        "camera: default $ISABET_DATA/derived/live_<timestamp>",
    )
    run.add_argument("--out-video", help="annotated .mp4 path (default in --out-dir)")
    focal = run.add_mutually_exclusive_group()
    focal.add_argument(
        "--focal-px",
        type=float,
        help="measured focal length in pixels for the corrected full-resolution frame",
    )
    focal.add_argument(
        "--assume-focal-px",
        type=float,
        help="assumed (not measured) focal length; distances are unvalidated",
    )
    run.add_argument(
        "--mirrored",
        type=_bool,
        help="true|false: is the video a mirror image (front camera)? "
        "default: mirrored in <stem>.meta.json, else unknown",
    )
    run.add_argument("--audio", choices=("speaker", "log", "none"), default="log")
    run.add_argument(
        "--show",
        action="store_true",
        help="show a window (live; with --source file a replay at the video's speed)",
    )
    run.add_argument(
        "--no-save-video",
        dest="save_video",
        action="store_false",
        help="live: do not save raw.mp4 and annotated.mp4 in the output folder",
    )
    run.add_argument(
        "--tip-model",
        help="scripted:<scenario.json> (tip, p_drop and events replayed by frame "
        "index) | fake-marker[:<settings.json>] (coloured sticker at the tip; no "
        "drop model or events) | log:<frames.jsonl> (file mode: the tips a live "
        "run logged, on the same frames of its raw video) | onnx:<model_card.json> "
        "(Model 2 with ONNX Runtime, by its model card) | two-stage:<FROZEN.json> "
        "(bottle model, crop, tip model; two-stage-every-frame: the bottle model "
        "on every frame, for comparisons). "
        "Left out: no tip model, the session stays in SETUP",
    )
    run.add_argument(
        "--events-from",
        metavar="FRAMES_JSONL",
        help="file mode: replay the events (e.g. a DROP key press) of a live "
        "run's frames.jsonl on the same frames of its raw.mp4",
    )
    run.add_argument(
        "--rules-override",
        metavar="JSON",
        help="file with rules.json fields to override (same nested structure, "
        "e.g. shared/rules/demo.json); the result is checked against "
        "rules.schema.json and written to run.json rules_override",
    )
    run.add_argument(
        "--second-drug",
        action="store_true",
        help="session setting: wait for a second drug after a yes result",
    )


def cmd_not_implemented(args: argparse.Namespace) -> int:
    print(f"isabet {args.command}: not implemented yet")
    return 1


def build_parser() -> argparse.ArgumentParser:
    parser = argparse.ArgumentParser(prog="isabet", description="Isabet PC app")
    sub = parser.add_subparsers(dest="command", required=True)

    from isabet import record

    sub.add_parser("doctor", help="check the environment").set_defaults(func=cmd_doctor)
    rec = sub.add_parser(
        "record", help="record from the camera or import a phone video"
    )
    record.add_arguments(rec)
    rec.set_defaults(func=record.cmd_record)
    sub.add_parser("check-audio", help="check alert audio files").set_defaults(
        func=cmd_check_audio
    )
    run = sub.add_parser("run", help="run the pipeline on a video file")
    add_run_arguments(run)
    run.set_defaults(func=cmd_run)
    return parser


def main(argv: list[str] | None = None) -> int:
    parser = build_parser()
    # The Makefile passes arguments to placeholders (--source, --video ...); swallow them.
    args, extra = parser.parse_known_args(argv)
    if extra and args.func is not cmd_not_implemented:
        parser.error(f"unrecognized arguments: {' '.join(extra)}")
    return args.func(args)


if __name__ == "__main__":
    sys.exit(main())
