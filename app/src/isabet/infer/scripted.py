"""Scripted tip and drop "models": replay a scenario's tip and p_drop.

`--tip-model scripted:<scenario.json>` (shared/contracts/scenario.schema.json).
Only the scenario frames' `tip` and `p_drop` are used, looked up by frame index
(Frame.idx = scenario `i`); the measures come from the video. The same
scenario always gives the same output, so runs are deterministic. The tip is
the box centre in pixels of the corrected frame (frames.jsonl `tip`).
"""

from __future__ import annotations

from collections.abc import Mapping
from pathlib import Path

from isabet.contracts import Box, Frame
from isabet.paths import load_json


class ScriptedModels:
    """Implements contracts.TipDetector and contracts.DropClassifier."""

    def __init__(self, scenario: Mapping):
        self.name = str(scenario.get("name", "scenario"))
        self._tip: dict[int, Box] = {}
        self._p: dict[int, float] = {}
        for f in scenario["frames"]:
            i = int(f["i"])
            t = f.get("tip")
            if t is not None:
                x, y = float(t["x"]), float(t["y"])
                self._tip[i] = Box(x, y, x, y, float(t["score"]), "tip")
            if f.get("p_drop") is not None:
                self._p[i] = float(f["p_drop"])

    @classmethod
    def from_file(cls, path: Path) -> ScriptedModels:
        return cls(load_json(path))

    def detect(self, frame: Frame) -> list[Box]:
        box = self._tip.get(frame.idx)
        return [box] if box is not None else []

    def p_drop(self, frame: Frame, tip: Box) -> float | None:
        return self._p.get(frame.idx)
