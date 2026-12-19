"""Alert manager (docs/plan.md WP5): which alert sound starts, and when.

Pure logic like the state machine: the only clock is t_ms, every value comes
from alerts.json and rules.json, and sound lengths come from the audio files,
so the same steps always give the same alerts (also on Android).

Input per frame, from the state machine's Step:
  - conditions: alerts whose condition holds on this frame (level-triggered);
  - cues: alerts raised once on this frame (e.g. TIME_UP); they wait until
    they can play and are never dropped.

Rules (shared/contracts/README.md, "Alert timing"):
  - persistence: a condition plays only after it has held without a break for
    min_persist_ms (first frame it holds = time 0). Cues skip persistence;
  - cooldown: the same alert does not start again until cooldown_s has passed
    since it last started;
  - single voice: one sound at a time. A due alert with priority >=
    alerts.preempt_min_priority interrupts the one playing (never itself);
    any other waits until the sound ends;
  - priority: among due alerts the highest priority starts; equal priorities
    keep catalogue order. At most one alert starts per frame.
Timing values: the alert's own cooldown_s / min_persist_ms, else rules.json
alerts.default_cooldown_s / default_min_persist_ms.
"""

from __future__ import annotations

import wave
from collections.abc import Iterable, Mapping, Sequence
from dataclasses import dataclass
from pathlib import Path


@dataclass(frozen=True)
class AlertSpec:
    id: str
    priority: int
    cooldown_ms: int
    min_persist_ms: int
    order: int  # position in alerts.json, for ties


def alert_specs(alerts: Sequence[Mapping], rules: Mapping) -> dict[str, AlertSpec]:
    """Specs from alerts.json items and rules.json, with the timing precedence."""
    d = rules["alerts"]
    return {
        a["id"]: AlertSpec(
            id=a["id"],
            priority=int(a["priority"]),
            cooldown_ms=round(a.get("cooldown_s", d["default_cooldown_s"]) * 1000),
            min_persist_ms=int(a.get("min_persist_ms", d["default_min_persist_ms"])),
            order=k,
        )
        for k, a in enumerate(alerts)
    }


def audio_durations_ms(alerts: Sequence[Mapping], folder: Path) -> dict[str, int]:
    """Length of each alert's WAV under folder (shared/audio/<lang>/), in ms."""
    out = {}
    for a in alerts:
        with wave.open(str(folder / a["audio"]), "rb") as w:
            out[a["id"]] = round(w.getnframes() * 1000 / w.getframerate())
    return out


@dataclass(frozen=True)
class Started:
    """An alert sound that starts on this frame."""

    t_ms: int
    id: str
    interrupted: str | None = None  # the alert whose sound it cut off


class AlertManager:
    def __init__(
        self,
        specs: Mapping[str, AlertSpec],
        durations_ms: Mapping[str, int],
        *,
        preempt_min_priority: int,
    ):
        missing = sorted(set(specs) - set(durations_ms))
        if missing:
            raise ValueError(f"no sound length for {', '.join(missing)}")
        self.specs = dict(specs)
        self.durations_ms = dict(durations_ms)
        self.preempt_min_priority = preempt_min_priority
        self._t: int | None = None
        self._since: dict[str, int] = {}  # condition -> first t_ms of its run
        self._pending: list[str] = []  # cues waiting to play, in arrival order
        self._last_start: dict[str, int] = {}
        self._playing: tuple[str, int] | None = None  # (id, ends at t_ms)

    @classmethod
    def from_files(
        cls, alerts: Sequence[Mapping], rules: Mapping, audio_folder: Path
    ) -> AlertManager:
        return cls(
            alert_specs(alerts, rules),
            audio_durations_ms(alerts, audio_folder),
            preempt_min_priority=rules["alerts"]["preempt_min_priority"],
        )

    @property
    def playing(self) -> str | None:
        return self._playing[0] if self._playing else None

    def update(
        self, t_ms: int, conditions: Iterable[str] = (), cues: Iterable[str] = ()
    ) -> Started | None:
        conditions, cues = list(conditions), list(cues)
        for a in (*conditions, *cues):
            if a not in self.specs:
                raise ValueError(f"unknown alert {a!r}")
        if self._t is not None and t_ms < self._t:
            raise ValueError(f"t_ms went back: {t_ms} < {self._t}")
        self._t = t_ms
        if self._playing and t_ms >= self._playing[1]:
            self._playing = None

        held = set(conditions)
        self._since = {a: s for a, s in self._since.items() if a in held}
        for a in conditions:
            self._since.setdefault(a, t_ms)
        for a in cues:
            if a not in self._pending:
                self._pending.append(a)

        best = self._best_due(t_ms)
        if best is None:
            return None
        interrupted = None
        if self._playing:
            if best.priority < self.preempt_min_priority:
                return None  # waits for the sound to end
            interrupted = self._playing[0]
        self._start(best.id, t_ms)
        return Started(t_ms, best.id, interrupted)

    def _best_due(self, t_ms: int) -> AlertSpec | None:
        due = [
            self.specs[a]
            for a, since in self._since.items()
            if t_ms - since >= self.specs[a].min_persist_ms
        ]
        due += [self.specs[a] for a in self._pending]
        due = [
            s
            for s in due
            if s.id != self.playing
            and (
                s.id not in self._last_start
                or t_ms - self._last_start[s.id] >= s.cooldown_ms
            )
        ]
        if not due:
            return None
        return min(due, key=lambda s: (-s.priority, s.order))

    def _start(self, alert: str, t_ms: int) -> None:
        self._last_start[alert] = t_ms
        self._playing = (alert, t_ms + self.durations_ms[alert])
        if alert in self._pending:
            self._pending.remove(alert)
