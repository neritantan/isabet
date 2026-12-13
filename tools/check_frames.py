"""Visual check images for one `isabet run` output folder.

Usage: uv run --project app python tools/check_frames.py <out-dir>
Reads <out-dir>/frames.jsonl, run.json and landmarks.npy, picks five frames
(isabet.perception.check) and writes <out-dir>/check/<n>_<label>_f<idx>.png.
"""

from __future__ import annotations

import json
import sys
from pathlib import Path

import numpy as np
from isabet.perception.check import pick_frames, write_check_images


def main(argv: list[str]) -> int:
    if len(argv) != 1:
        print(__doc__)
        return 2
    out = Path(argv[0])
    run = json.loads((out / "run.json").read_text(encoding="utf-8"))
    with (out / "frames.jsonl").open(encoding="utf-8") as f:
        rows = [json.loads(line) for line in f]
    picks = pick_frames(rows)
    paths = write_check_images(
        Path(run["video"]["path"]),
        out / "check",
        picks,
        np.load(out / "landmarks.npy"),
        run["f_source"],
        run["video"]["mirrored"],
    )
    for (label, row), path in zip(picks, paths, strict=True):
        print(f"{label:13s} i={row['i']:5d} t_ms={row['t_ms']:6d}  {path}")
    return 0


if __name__ == "__main__":
    sys.exit(main(sys.argv[1:]))
