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

    The first report counts. The camera reports a drop some time after it fell, so
    a report has two times. It counts when the session was in AIMING at the
    release, whatever it is in by now (`state` keeps the history). A button press
    between the release and the report, or within window_ms of either (rules.json
    drop.window_ms), is the same drop. Two camera reports are the same drop when
    their releases are that close. A press before the session's first AIMING is passed
    on but not remembered: the state machine ignores it, so it must not hide a drop
    that falls soon after. The event carries the time of the report and
    p=None: a fall does not say it entered the eye.
    """

    def __init__(self, window_ms: int):
        self.window_ms = window_ms
        self._last: tuple[int, int, bool] | None = None  # release, report, camera
        self._states: list[tuple[int, str]] = []  # since when

    def reset(self) -> None:
        self._last = None
        self._states.clear()

    def state(self, t_ms: int, state: str) -> None:
        """The session's state after its frame at t_ms; for every frame, in order."""
        if not self._states or self._states[-1][1] != state:
            self._states.append((t_ms, state))

    def button(self, now_ms: int) -> Event | None:
        if all(s != "AIMING" for _, s in self._states):
            return Event("DROP", now_ms, None)
        return self._emit(now_ms, now_ms, False)

    def automatic(self, release_ms: int, now_ms: int) -> Event | None:
        then = [s for t, s in self._states if t <= release_ms]
        if not then or then[-1] != "AIMING":
            return None
        return self._emit(release_ms, now_ms, True)

    def _emit(self, release_ms: int, now_ms: int, camera: bool) -> Event | None:
        if self._last is not None:
            release, report, was_camera = self._last
            if camera and was_camera:
                apart = abs(release_ms - release)
            else:
                apart = max(release - now_ms, release_ms - report)
            if apart < self.window_ms:
                return None
        self._last = release_ms, now_ms, camera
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
