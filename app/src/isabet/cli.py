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


def cmd_not_implemented(args: argparse.Namespace) -> int:
    print(f"isabet {args.command}: not implemented yet")
    return 1


def build_parser() -> argparse.ArgumentParser:
    parser = argparse.ArgumentParser(prog="isabet", description="Isabet PC app")
    sub = parser.add_subparsers(dest="command", required=True)

    sub.add_parser("doctor", help="check the environment").set_defaults(func=cmd_doctor)
    for name, help_text in (
        ("run", "run the pipeline (placeholder)"),
        ("record", "recording tool (placeholder)"),
        ("check-audio", "check alert audio files (placeholder)"),
    ):
        sub.add_parser(name, help=help_text).set_defaults(func=cmd_not_implemented)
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
