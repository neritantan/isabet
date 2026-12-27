"""From a fall or the button to one DROP event, and the trial mode that sends none.

The state machine counts every DROP it is given, so the same drop must not
arrive twice, once from the camera and once from the button.
"""

from __future__ import annotations

import json
import math
from collections.abc import Callable

from isabet.contracts import Event
from isabet.events.drop_finder import DropFound

MS = 1_000_000  # ns


class DropGate:
    """One drop, one event, whether the camera, the button or both report it.

    The first report counts; another within window_ms (rules.json
    drop.window_ms) is the same drop. The camera counts only in AIMING, the
    button always. The event carries the time of the report (the state machine's
    clock does not go back) and p=None: a fall does not say it entered the eye.
    """

    def __init__(self, window_ms: int):
        self.window_ms = window_ms
        self._last: int | None = None

    def reset(self) -> None:
        self._last = None

    def button(self, now_ms: int) -> Event | None:
        return self._emit(now_ms)

    def automatic(self, now_ms: int, state: str) -> Event | None:
        return self._emit(now_ms) if state == "AIMING" else None

    def _emit(self, now_ms: int) -> Event | None:
        if self._last is not None and abs(now_ms - self._last) < self.window_ms:
            return None
        self._last = now_ms
        return Event("DROP", now_ms, None)


class DropTrial:
    """Trial mode: writes what the finder saw as JSON lines and returns nothing.

    There is no way from here to the state machine, so the session stays in its
    step and drops can be tried one after another. No picture is written.
    """

    def __init__(self, write: Callable[[str], None]):
        self._write = write

    def found(
        self,
        now_ns: int,
        d: DropFound,
        eyes: list[tuple[float, float]] | None = None,
    ) -> None:
        eye_mm = None
        if eyes:
            px = min(math.hypot(d.tip[0] - x, d.tip[1] - y) for x, y in eyes)
            eye_mm = round(px * d.mm_per_px, 1)
        self._line(
            "found",
            now_ns,
            release_ms=round(d.release_ns / MS, 1),
            spots=d.spots,
            fit_mm=round(d.fit_mm, 2),
            tip_x=round(d.tip[0], 1),
            tip_y=round(d.tip[1], 1),
            tip_eye_mm=eye_mm,
            fps=round(d.fps, 1),
        )

    def button(self, now_ns: int) -> None:
        self._line("button", now_ns)

    def timing(self, now_ns: int, fps: float, frames: int, work_ms: float) -> None:
        """One on_tip call: how many frames it looked at and how long it took."""
        per = round(work_ms / frames, 2) if frames else None
        self._line("timing", now_ns, fps=round(fps, 1), frames=frames, frame_ms=per)

    def _line(self, kind: str, now_ns: int, **more: object) -> None:
        self._write(json.dumps({"kind": kind, "t_ms": round(now_ns / MS, 1), **more}))
