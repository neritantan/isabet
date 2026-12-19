"""Logged tip "model": replay the tips a live run found, from its frames.jsonl.

`--tip-model log:<frames.jsonl>`, used by `make demo-replay`. Frame k of the
run's raw video gets the tip of line k of frames.jsonl, the same rule as
--events-from. Searching the raw video again would not give the live tips: the
H.264 raw video halves the colour resolution, so a small marker comes out
smaller and fainter, is lost on many frames, and BOTTLE_NOT_VISIBLE plays for
nothing (#41). The tip is the logged box centre (frames.jsonl keeps no box
size), like the scripted model.

Refused, as by tools/replay_args.py: a run whose raw video dropped frames
(frame k is then no longer line k), and a raw video whose frame count is not
the number of lines (both read from run.json next to frames.jsonl, when it is
there).
"""

from __future__ import annotations

import json
from pathlib import Path

from isabet.infer.scripted import ScriptedModels


def raw_video_entry(run: dict) -> dict | None:
    return next(
        (v for v in run.get("videos") or [] if v.get("file", "").startswith("raw.")),
        None,
    )


def log_tip_model(path: Path) -> ScriptedModels:
    """The tips (and p_drop) of a live run's frames.jsonl, by line index."""
    path = Path(path)
    lines = [
        json.loads(t)
        for t in path.read_text(encoding="utf-8").splitlines()
        if t.strip()
    ]
    run_json = path.with_name("run.json")
    if run_json.is_file():
        raw = raw_video_entry(json.loads(run_json.read_text(encoding="utf-8")))
        if raw is not None:
            if raw.get("dropped"):
                raise ValueError(
                    f"{raw['file']}: {raw['dropped']} frame(s) dropped, so the "
                    "logged tips would land on the wrong frames"
                )
            if raw.get("frames") is not None and raw["frames"] != len(lines):
                raise ValueError(
                    f"{raw['file']} has {raw['frames']} frames but {path.name} "
                    f"{len(lines)} lines; frame k is not line k"
                )
    frames = [
        {"i": k, "tip": line.get("tip"), "p_drop": line.get("p_drop")}
        for k, line in enumerate(lines)
    ]
    model = ScriptedModels({"name": "log", "frames": frames})
    model.name = f"log:{path}"
    return model
