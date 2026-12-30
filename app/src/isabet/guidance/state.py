"""Guidance state machine (docs/plan.md WP5): which stage the session is in.

Pure logic: the only clock is FrameMeasures.t_ms, every threshold and duration
comes from rules.json (GuidanceRules). The same frames always give the same
states, alert requests and result.

Per frame it returns a Step: the state after the frame, the alerts whose
condition holds on this frame (`conditions`, level-triggered; the alert
manager applies persistence, cooldown and priority) and the alerts raised once
on this frame (`cues`, e.g. CLOSE_EYE_GENTLY on entering EYE_CLOSED).

Calibration has two parts (shared/contracts/README.md):
  (a) CALIBRATION, looking straight: pitch baseline, iris_px, mm_per_px and
      face width (CalibBaseline). A frame whose raw pitch is off the straight
      reference (calibration.straight_pitch_deg +- straight_pitch_tolerance_deg)
      raises LOOK_STRAIGHT and is left out of the baseline; calibration
      restarts after calibration.reset_after_ms of such frames without a break.
      After calibration.timeout_s from the first frame the baseline is accepted
      anyway, from the last duration_s of usable frames tilted or not, and
      result.json calibration_verified is false. head_pitch_deg is relative to the pitch
      baseline; the aiming alerts use mm_per_px_calib x face_width_calib /
      face_width ([Estimate], to be validated on T3).
  (b) the drop posture: the open-eye EAR baseline (EarBaseline) is the median
      EAR over the last calibration.ear_window_s of SETUP/AIMING frames with the
      relative pitch in range, taken on entering DROP. For a DROP in a SETUP that
      AIMING fell back to it is the one from the end of AIMING.

A DROP moves AIMING to DROP, and also the SETUP that follows a face lost in AIMING:
the drop may have been let go before, or reported late. In the first SETUP of a
session, before any AIMING, it is ignored.

entered_eye: drop.p_yes_min / p_no_max are rules.json placeholders chosen
without a model; they are applied as given to whatever p the event detector and
the drop classifier (a fake today) report. Nothing here assumes p is calibrated.

Safety: no alert here asks for another drop of the same medicine; the
catalogue has none (rules.json safety.redrop_prompt_enabled is false).
SECOND_DRUG_WAIT is entered only with second_drug_enabled and an entered_eye
decision "yes".
"""

from __future__ import annotations

import math
from collections import deque
from collections.abc import Sequence
from dataclasses import dataclass, field
from enum import StrEnum
from statistics import median

from isabet.contracts import Box, Event, FrameMeasures, Point
from isabet.guidance.rules import GuidanceRules
from isabet.measures.aim import tip_not_over_eye, tip_offsets_mm, tip_too_close
from isabet.measures.scale import scaled_mm_per_px


class State(StrEnum):
    CALIBRATION = "CALIBRATION"
    SETUP = "SETUP"
    AIMING = "AIMING"
    DROP = "DROP"
    EYE_CLOSED = "EYE_CLOSED"
    RESULT = "RESULT"
    SECOND_DRUG_WAIT = "SECOND_DRUG_WAIT"


@dataclass(frozen=True)
class Step:
    t_ms: int
    state: State
    conditions: tuple[str, ...] = ()
    cues: tuple[str, ...] = ()


@dataclass(frozen=True)
class EnteredEye:
    p: float | None
    decision: str  # "yes" | "no" | "unsure"


@dataclass(frozen=True)
class SessionResult:
    """The guidance part of result.json (session_result.schema.json)."""

    eye: str  # "left" | "right" | "unknown"
    entered_eye: EnteredEye
    tip_contact: bool | None
    drop_count: int
    eye_closed_s: float | None  # None: could not be measured
    second_drug_enabled: bool
    completed: bool  # the session reached RESULT
    calibration_verified: bool = False  # baseline from a checked straight look

    def fields(self) -> dict:
        return {
            "eye": self.eye,
            "entered_eye": {
                "p": self.entered_eye.p,
                "decision": self.entered_eye.decision,
            },
            "tip_contact": self.tip_contact,
            "drop_count": self.drop_count,
            "eye_closed_s": self.eye_closed_s,
            "second_drug_enabled": self.second_drug_enabled,
            "calibration_verified": self.calibration_verified,
        }


@dataclass(frozen=True)
class CalibBaseline:
    """Calibration part (a), looking straight at the camera; None: not measured."""

    pitch_deg: float | None
    iris_px: float | None
    mm_per_px: float | None
    face_width_px: float | None
    # p90 of each eye's squint_score while looking straight (eyes open): the
    # person's own squint level, for DONT_SQUEEZE_EYE.
    squint_l_p90: float | None = None
    squint_r_p90: float | None = None


def _p90_or_none(values: list[float]) -> float | None:
    """90th percentile, linear interpolation between order statistics (as
    numpy's default): x[k] + f (x[k+1] - x[k]) with k + f = 0.9 (n - 1)."""
    if not values:
        return None
    x = sorted(values)
    pos = 0.9 * (len(x) - 1)
    k = int(pos)
    f = pos - k
    return x[k] if k + 1 >= len(x) else x[k] + f * (x[k + 1] - x[k])


@dataclass(frozen=True)
class EarBaseline:
    """Calibration part (b): open-eye EAR in the drop posture."""

    ear_l: float
    ear_r: float

    def closed_threshold(self, side: str, closed_ratio: float) -> float:
        return (self.ear_l if side == "l" else self.ear_r) * closed_ratio


@dataclass
class _Calibration:
    ms: int = 0
    prev_t: int | None = None  # previous usable frame, for the time sum
    tilted_since: int | None = None  # first frame of the current off-straight run
    pitch: list[float] = field(default_factory=list)
    iris: list[float] = field(default_factory=list)
    mm_per_px: list[float] = field(default_factory=list)
    face_width: list[float] = field(default_factory=list)
    squint_l: list[float] = field(default_factory=list)
    squint_r: list[float] = field(default_factory=list)


def _median_or_none(values: list[float]) -> float | None:
    return median(values) if values else None


def _centre(box: Box) -> Point:
    return Point((box.x1 + box.x2) / 2, (box.y1 + box.y2) / 2)


def _finite(x: float | None) -> bool:
    return x is not None and math.isfinite(x)


class GuidanceMachine:
    def __init__(
        self,
        rules: GuidanceRules,
        *,
        second_drug_enabled: bool = False,
        mirrored: bool | None = False,
        events_available: bool = True,
    ):
        """`mirrored` as run.json video.mirrored: None makes the result eye unknown.
        `events_available`: an event detector runs, so no TIP_CONTACT means false."""
        self.r = rules
        self.second_drug_enabled = bool(second_drug_enabled)
        self.mirrored = mirrored
        self.state = State.CALIBRATION
        self.baseline: CalibBaseline | None = None
        self.ear_baseline: EarBaseline | None = None
        self._cal = _Calibration()
        self._cal_start: int | None = None  # first frame, for calibration.timeout_s
        self.calibration_verified = False
        # Every usable calibration frame, tilted or not, for the timeout:
        # (t_ms, pitch, iris_px, mm_per_px, face_width_px)
        self._cal_any: deque[tuple] = deque()
        # (t_ms, ear_l, ear_r) of drop-posture frames, for calibration part (b)
        self._ear_window: deque[tuple[int, float, float]] = deque()
        self._t: int | None = None
        self._face_lost_since: int | None = None
        self._aim_side: str | None = None  # "l"/"r": eye nearest the tip in AIMING
        self._side: str | None = None  # treated eye, fixed on entering DROP
        self._back_in_setup = False  # AIMING was left for SETUP: a DROP counts there
        self._aim_ear: EarBaseline | None = None  # as it was on leaving AIMING
        self._entered_at = 0
        self._drop_ps: list[float] = []
        self._drop_count = 0
        self._tip_contact = False
        self._events_available = events_available
        self._entered_eye: EnteredEye | None = None
        self._closed_ms = 0
        self._prev_closed = False
        self._closed_measurable = True
        self._eye_closed_s: float | None = None
        self._completed = False
        self._finished = False

    # ---- public ----

    def step(
        self,
        m: FrameMeasures,
        tip: Box | None = None,
        p_drop: float | None = None,
        events: Sequence[Event] = (),
    ) -> Step:
        t = m.t_ms
        if self._t is not None and t < self._t:
            raise ValueError(f"t_ms went back: {t} < {self._t}")
        dt = 0 if self._t is None else t - self._t
        self._t = t
        for e in events:
            if e.kind == "TIP_CONTACT" and self.state in (State.AIMING, State.DROP):
                self._tip_contact = True
        handler = {
            State.CALIBRATION: self._calibration,
            State.SETUP: self._setup,
            State.AIMING: self._aiming,
            State.DROP: self._drop,
            State.EYE_CLOSED: self._eye_closed,
            State.RESULT: self._result,
            State.SECOND_DRUG_WAIT: self._second_drug_wait,
        }[self.state]
        conditions, cues = handler(m, tip, p_drop, events, dt)
        return Step(t, self.state, tuple(conditions), tuple(cues))

    def result(self) -> SessionResult:
        if self.mirrored is None or self._side is None:
            eye = "unknown"
        else:
            eye = "left" if self._side == "l" else "right"
        return SessionResult(
            eye=eye,
            entered_eye=self._entered_eye or EnteredEye(None, "unsure"),
            tip_contact=self._tip_contact
            if (self._events_available or self._tip_contact)
            else None,
            drop_count=self._drop_count,
            eye_closed_s=self._eye_closed_s,
            second_drug_enabled=self.second_drug_enabled,
            completed=self._completed,
            calibration_verified=self.calibration_verified,
        )

    # ---- calibration-relative measures ----

    def relative_pitch(self, m: FrameMeasures) -> float | None:
        """pitch_deg minus the pitch baseline; None if either is unknown."""
        b = self.baseline
        if b is None or not _finite(b.pitch_deg) or not _finite(m.pitch_deg):
            return None
        return m.pitch_deg - b.pitch_deg

    def calibrated_mm_per_px(self, m: FrameMeasures) -> float | None:
        """mm_per_px_calib x face_width_calib / face_width; None before
        calibration or without a face width. Unlike the frame's iris
        mm_per_px it does not grow when the head tilts and the iris shrinks."""
        b = self.baseline
        if b is None:
            return None
        return scaled_mm_per_px(b.mm_per_px, b.face_width_px, m.face_width_px)

    def guidance_mm_per_px(self, m: FrameMeasures) -> float | None:
        """Calibration scale x face width ratio; else the frame's own mm_per_px."""
        s = self.calibrated_mm_per_px(m)
        if s is not None:
            return s
        return m.mm_per_px if _finite(m.mm_per_px) else None

    def _collect_ear(self, m: FrameMeasures) -> None:
        """Keeps drop-posture open-eye EAR samples (relative pitch in range)."""
        rel = self.relative_pitch(m)
        if not (m.face and _finite(m.ear_l) and _finite(m.ear_r) and rel is not None):
            return
        if not self.r.pitch_min_deg <= rel <= self.r.pitch_max_deg:
            return
        w = self._ear_window
        w.append((m.t_ms, m.ear_l, m.ear_r))
        while w and w[0][0] < m.t_ms - self.r.ear_window_ms:
            w.popleft()

    def _window_ear(self) -> EarBaseline | None:
        w = self._ear_window
        if not w:
            return None
        return EarBaseline(
            ear_l=median(e for _, e, _ in w), ear_r=median(e for _, _, e in w)
        )

    # ---- checks ----

    def _visibility(self, m: FrameMeasures) -> list[str]:
        if not m.face:
            return ["FACE_NOT_VISIBLE"]
        out = []
        if m.eye_l is None or m.eye_r is None:
            out.append("EYE_NOT_VISIBLE")
        if _finite(m.face_luma) and m.face_luma < self.r.min_luma:
            out.append("LOW_LIGHT")
        return out

    def _setup_checks(self, m: FrameMeasures) -> list[str]:
        out = self._visibility(m)
        if not m.face:
            return out
        if _finite(m.dist_mm):
            if m.dist_mm < self.r.dist_min_mm:
                out.append("TOO_CLOSE")
            elif m.dist_mm > self.r.dist_max_mm:
                out.append("TOO_FAR")
        rel = self.relative_pitch(m)
        if rel is not None:
            # Safety: an unverified baseline may already hold the person's
            # tilt; never ask them to tilt further on it.
            if rel < self.r.pitch_min_deg:
                if self.calibration_verified:
                    out.append("TILT_HEAD_BACK")
            elif rel > self.r.pitch_max_deg:
                out.append("HEAD_TILTED_TOO_FAR")
        return out

    # ---- states ----

    def _not_straight(self, pitch: float | None) -> bool:
        """Raw pitch off the straight-look reference; unknown pitch is not checked."""
        return _finite(pitch) and (
            abs(pitch - self.r.straight_pitch_deg) > self.r.straight_pitch_tolerance_deg
        )

    def _accept(self, pitch, iris, mm, fw, sq_l, sq_r, *, verified: bool):
        self.baseline = CalibBaseline(
            pitch_deg=_median_or_none(pitch),
            iris_px=_median_or_none(iris),
            mm_per_px=_median_or_none(mm),
            face_width_px=_median_or_none(fw),
            squint_l_p90=_p90_or_none(sq_l),
            squint_r_p90=_p90_or_none(sq_r),
        )
        self.calibration_verified = verified
        self.state = State.SETUP

    def _calibration(self, m, tip, p_drop, events, dt):
        issues = self._visibility(m)
        usable = m.face and m.eye_l is not None and m.eye_r is not None
        if self._cal_start is None:
            self._cal_start = m.t_ms
        pool = self._cal_any
        if usable:
            pool.append(
                (
                    m.t_ms,
                    m.pitch_deg,
                    m.iris_px,
                    m.mm_per_px,
                    m.face_width_px,
                    m.squint_score_l,
                    m.squint_score_r,
                )
            )
        while pool and pool[0][0] <= m.t_ms - self.r.calibration_ms:
            pool.popleft()
        if m.t_ms - self._cal_start >= self.r.calibration_timeout_ms and pool:
            # Timed out: accept the last duration_s as it is, not verified.
            cols = [[v for v in col if _finite(v)] for col in list(zip(*pool))[1:]]
            self._accept(*cols, verified=False)
            return [], []
        cal = self._cal
        if usable and self._not_straight(m.pitch_deg):
            # Left out of the baseline and of the time sum; a run of them
            # lasting reset_after_ms restarts calibration.
            if cal.tilted_since is None:
                cal.tilted_since = m.t_ms
            cal.prev_t = None
            if m.t_ms - cal.tilted_since >= self.r.calibration_reset_after_ms:
                self._cal = _Calibration(tilted_since=cal.tilted_since)
            return [*issues, "LOOK_STRAIGHT"], []
        cal.tilted_since = None  # any other frame ends the run
        if usable:
            if cal.prev_t is not None:
                cal.ms += m.t_ms - cal.prev_t
            cal.prev_t = m.t_ms
            for values, v in (
                (cal.pitch, m.pitch_deg),
                (cal.iris, m.iris_px),
                (cal.mm_per_px, m.mm_per_px),
                (cal.face_width, m.face_width_px),
                (cal.squint_l, m.squint_score_l),
                (cal.squint_r, m.squint_score_r),
            ):
                if _finite(v):
                    values.append(v)
        else:
            cal.prev_t = None  # only continuous face-visible time counts
        if cal.ms >= self.r.calibration_ms:
            # Every pitch collected is within the tolerance, so is the median.
            self._accept(
                cal.pitch,
                cal.iris,
                cal.mm_per_px,
                cal.face_width,
                cal.squint_l,
                cal.squint_r,
                verified=True,
            )
            return [], []
        return issues, []

    def _setup(self, m, tip, p_drop, events, dt):
        if self._back_in_setup and any(e.kind == "DROP" for e in events):
            # Not the EAR of this SETUP: after a drop the eye may be closing.
            return self._enter_drop(m, tip, p_drop, events, dt, self._aim_ear)
        self._collect_ear(m)
        issues = self._setup_checks(m)
        if issues:
            return issues, []
        if tip is None:
            return ["BOTTLE_NOT_VISIBLE"], []
        self.state = State.AIMING
        self._face_lost_since = None
        self._aim_side = None
        return [], []

    def _nearest_eye(self, m: FrameMeasures, tip: Box | None):
        """(side, eye centre) nearest the tip centre, or None."""
        if not m.face or tip is None:
            return None
        c = _centre(tip)
        eyes = [(s, e) for s, e in (("l", m.eye_l), ("r", m.eye_r)) if e is not None]
        if not eyes:
            return None
        return min(eyes, key=lambda se: math.hypot(c.x - se[1].x, c.y - se[1].y))

    def _aiming(self, m, tip, p_drop, events, dt):
        nearest = self._nearest_eye(m, tip)
        if nearest is not None:
            self._aim_side = nearest[0]
        self._collect_ear(m)
        if any(e.kind in ("SQUEEZE", "DROP") for e in events):
            return self._enter_drop(m, tip, p_drop, events, dt, self._window_ear())
        if not m.face:
            if self._face_lost_since is None:
                self._face_lost_since = m.t_ms
            if m.t_ms - self._face_lost_since >= self.r.face_lost_tolerance_ms:
                self.state = State.SETUP
                self._back_in_setup = True
                self._aim_ear = self._window_ear()
                return self._setup_checks(m), []
            return [], []
        self._face_lost_since = None
        scale = self.guidance_mm_per_px(m)
        if nearest is None or scale is None:
            return [], []
        dx, gap = tip_offsets_mm(_centre(tip), nearest[1], scale)
        out = []
        if tip_too_close(dx, gap, self.r.tip_too_close_mm):
            out.append("TIP_TOO_CLOSE")
        elif tip_not_over_eye(
            dx, gap, self.r.tip_over_eye_tolerance_mm, self.r.tip_too_close_mm
        ):
            out.append("TIP_NOT_OVER_EYE")
        return out, []

    def _enter_drop(self, m, tip, p_drop, events, dt, ear: EarBaseline | None):
        self._side = self._aim_side
        self.ear_baseline = ear
        self.state = State.DROP
        self._entered_at = m.t_ms
        self._drop_ps = []
        return self._drop(m, tip, p_drop, events, dt)

    def _drop(self, m, tip, p_drop, events, dt):
        for e in events:
            if e.kind == "DROP":
                self._drop_count += 1
                if _finite(e.p):
                    self._drop_ps.append(e.p)
        if _finite(p_drop):
            self._drop_ps.append(p_drop)
        if m.t_ms - self._entered_at < self.r.drop_window_ms:
            return [], []
        self._entered_eye = self._decide()
        self.state = State.EYE_CLOSED
        self._entered_at = m.t_ms
        self._closed_ms = 0
        self._prev_closed = False
        self._closed_measurable = True
        return self._eye_closed(m, tip, None, (), 0, entering=True)

    def _decide(self) -> EnteredEye:
        """p = highest probability seen in the window; unknown p is unsure."""
        # TODO(real drop model, with Enes): the highest p in the window is
        # optimistic, and "yes" unlocks the second-drug alerts. When the real
        # model arrives, evaluate the mean or median p, or a sustained
        # threshold (p above p_yes_min for a minimum time), instead of max().
        if not self._drop_ps:
            return EnteredEye(None, "unsure")
        p = max(self._drop_ps)
        if p >= self.r.p_yes_min:
            return EnteredEye(p, "yes")
        if p <= self.r.p_no_max:
            return EnteredEye(p, "no")
        return EnteredEye(p, "unsure")

    def _eye_ear_squint(
        self, m: FrameMeasures
    ) -> tuple[float | None, float | None, str | None]:
        """EAR, squint and side of the treated eye; without one, the more closed eye."""
        if self._side == "l":
            return m.ear_l, m.squint_score_l, "l"
        if self._side == "r":
            return m.ear_r, m.squint_score_r, "r"
        cands = [
            (ear, sq, s)
            for ear, sq, s in (
                (m.ear_l, m.squint_score_l, "l"),
                (m.ear_r, m.squint_score_r, "r"),
            )
            if _finite(ear)
        ]
        if not cands:
            return None, None, None
        ear, _, side = min(cands, key=lambda c: c[0])
        squints = [sq for _, sq, _ in cands if _finite(sq)]
        return ear, max(squints) if squints else None, side

    def squeeze_threshold(self, side: str) -> float:
        """min(the eye's calibration squint p90 + squeeze.margin,
        squeeze.max_threshold); without that p90, squeeze.squint_score_min.
        The cap keeps the alert possible for a person whose relaxed eye
        already scores high (p90 0.85 + 0.2 would be 1.05, never reached)."""
        b = self.baseline
        p90 = None if b is None else (b.squint_l_p90 if side == "l" else b.squint_r_p90)
        if p90 is None:
            return self.r.squint_score_min
        return min(p90 + self.r.squeeze_margin, self.r.squeeze_max_threshold)

    def _squeezing(self, m: FrameMeasures) -> bool:
        """The treated eye's squint at or above its threshold; without a
        treated eye, either eye's."""
        sides = (self._side,) if self._side in ("l", "r") else ("l", "r")
        for side in sides:
            sq = m.squint_score_l if side == "l" else m.squint_score_r
            if _finite(sq) and sq >= self.squeeze_threshold(side):
                return True
        return False

    def _eye_closed(self, m, tip, p_drop, events, dt, entering=False):
        if self._prev_closed and not entering:
            self._closed_ms += dt
        conditions = []
        closed = False
        if not m.face:
            self._closed_measurable = False
        else:
            ear, _, side = self._eye_ear_squint(m)
            b = self.ear_baseline
            if _finite(ear) and b is not None and side is not None:
                closed = ear < b.closed_threshold(side, self.r.closed_ratio)
            else:  # no EAR, or no drop-posture EAR baseline to compare with
                self._closed_measurable = False
            if self._squeezing(m):
                conditions.append("DONT_SQUEEZE_EYE")
        self._prev_closed = closed
        cues = ["CLOSE_EYE_GENTLY"] if entering else []
        if m.t_ms - self._entered_at >= self.r.close_eye_ms:
            self._eye_closed_s = (
                round(self._closed_ms / 1000, 1) if self._closed_measurable else None
            )
            self._completed = True
            self.state = State.RESULT
            return [], [*cues, "TIME_UP"]
        return conditions, cues

    def _result(self, m, tip, p_drop, events, dt):
        decision = self._entered_eye.decision if self._entered_eye else "unsure"
        if self.second_drug_enabled and decision == "yes" and not self._finished:
            self.state = State.SECOND_DRUG_WAIT
            self._entered_at = m.t_ms
            return [], ["WAIT_SECOND_DRUG"]
        return [], []

    def _second_drug_wait(self, m, tip, p_drop, events, dt):
        if self._finished:
            return [], []
        if m.t_ms - self._entered_at >= self.r.second_drug_wait_ms:
            self._finished = True
            return [], ["SECOND_DRUG_READY"]
        return [], []
