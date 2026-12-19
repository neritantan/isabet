"""The `isabet run --source file` arguments that replay a live run folder
(make demo-replay), read from its run.json.

Usage: python tools/replay_args.py <run_dir>

Prints, on one line: --video <run_dir>/<raw video> [--mirrored true|false]
[--focal-px F]. Warnings go to stderr. Exits 1 with a message when the run
cannot be replayed frame for frame:
- no raw video in run.json `videos` (live mode with --no-save-video);
- raw video `dropped` > 0: frame k is no longer frames.jsonl line k, so the
  --events-from events and log: tips would land on the wrong frames.
"""

from __future__ import annotations

import json
import sys
from pathlib import Path


class ReplayError(Exception):
    pass


def replay_args(run_dir: Path, warn=lambda s: print(s, file=sys.stderr)) -> list[str]:
    run_json = run_dir / "run.json"
    try:
        run = json.loads(run_json.read_text(encoding="utf-8"))
    except (OSError, ValueError) as exc:
        raise ReplayError(f"{run_json}: {exc}") from exc
    raw = next(
        (v for v in run.get("videos") or [] if v.get("file", "").startswith("raw.")),
        None,
    )
    if raw is None:
        raise ReplayError(
            f"{run_json}: no raw video in `videos` (was the run saved with "
            "--no-save-video?)"
        )
    if raw.get("dropped"):
        raise ReplayError(
            f"{raw['file']}: {raw['dropped']} frame(s) dropped, so the events "
            "and logged tips would land on the wrong frames; this run cannot be replayed"
        )
    if raw.get("error"):
        warn(f"WARNING: {raw['file']} may be incomplete: {raw['error']}")
    args = ["--video", str(run_dir / raw["file"])]
    mirrored = (run.get("video") or {}).get("mirrored")
    if isinstance(mirrored, bool):
        args += ["--mirrored", "true" if mirrored else "false"]
    else:
        warn(
            f"WARNING: {run_json} has no video.mirrored; left and right are "
            "unknown in the replay (result eye unknown)"
        )
    f_px = run.get("f_px")
    if f_px:
        args += ["--focal-px", str(f_px)]
    else:
        warn(f"WARNING: {run_json} has no f_px; the replay has no distances")
    return args


def main(argv=None) -> int:
    argv = sys.argv[1:] if argv is None else argv
    if len(argv) != 1:
        print(__doc__.splitlines()[3], file=sys.stderr)
        return 2
    try:
        print(" ".join(replay_args(Path(argv[0]))))
    except ReplayError as exc:
        print(f"demo-replay: {exc}", file=sys.stderr)
        return 1
    return 0


if __name__ == "__main__":
    sys.exit(main())
