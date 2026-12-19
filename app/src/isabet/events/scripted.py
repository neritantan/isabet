"""Scripted event detector: replays the events written in a scenario.

The same scenario always gives the same events, so tests and CI are
deterministic. Events are looked up by frame index (FrameMeasures.i).
"""

from __future__ import annotations

from collections.abc import Iterable, Mapping

from isabet.contracts import Box, Event, FrameMeasures
from isabet.events import KINDS


class ScriptedEventDetector:
    """Implements contracts.EventDetector from scenario frames."""

    def __init__(self, frames: Iterable[Mapping]):
        self._by_i: dict[int, list[Event]] = {}
        for f in frames:
            events = [
                Event(kind=e["kind"], t_ms=int(e["t_ms"]), p=e.get("p"))
                for e in f.get("events") or []
            ]
            for e in events:
                if e.kind not in KINDS:
                    raise ValueError(f"frame {f['i']}: unknown event kind {e.kind!r}")
            if events:
                self._by_i.setdefault(int(f["i"]), []).extend(events)

    @classmethod
    def from_scenario(cls, scenario: Mapping) -> ScriptedEventDetector:
        return cls(scenario["frames"])

    def update(
        self, measures: FrameMeasures, tip: Box | None, p_drop: float | None
    ) -> list[Event]:
        return list(self._by_i.get(measures.i, ()))
