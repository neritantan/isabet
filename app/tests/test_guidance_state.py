"""Guidance state machine (guidance/state.py) on synthetic measures."""

import dataclasses

import numpy as np
import pytest
from isabet.contracts import Box, Event, FrameMeasures, Point
from isabet.guidance.rules import GuidanceRules, merge_overrides
from isabet.guidance.state import GuidanceMachine, State
from isabet.paths import load_rules

RULES = load_rules()
# Short timers so the series stay small; thresholds stay the real ones.
FAST = {
    # straight_pitch_deg 0: the synthetic face looks straight at pitch 0.
    "calibration": {"duration_s": 1, "ear_window_s": 0.5, "straight_pitch_deg": 0},
    "timers_s": {"close_eye": 2, "second_drug_wait": 1},
    "drop": {"window_ms": 300},
}
DT = 100  # 10 frames per second
R = GuidanceRules.from_rules(merge_overrides(RULES, FAST))
# The rules.json straight-look reference.
STRAIGHT = RULES["calibration"]["straight_pitch_deg"]
R_REAL_STRAIGHT = GuidanceRules.from_rules(
    merge_overrides(
        RULES,
        {
            **FAST,
            "calibration": {**FAST["calibration"], "straight_pitch_deg": STRAIGHT},
        },
    )
)
MM = RULES["measures"]["iris_diameter_mm"] / 40.0  # 40 px iris
EYE_L, EYE_R = Point(500.0, 400.0), Point(300.0, 400.0)
FACE_W = 400.0
# Relative pitch in the middle of the target range: the drop posture.
POSTURE = (RULES["head_pitch_deg"]["min"] + RULES["head_pitch_deg"]["max"]) / 2


def face(t, **over):
    pitch = POSTURE
    dist = (RULES["distance_mm"]["min"] + RULES["distance_mm"]["max"]) / 2
    base = {
        "t_ms": t,
        "i": t // DT,
        "face": True,
        "ear_l": 0.30,
        "ear_r": 0.30,
        "pitch_deg": pitch,
        "yaw_deg": 0.0,
        "roll_deg": 0.0,
        "iris_px": 40.0,
        "mm_per_px": MM,
        "dist_mm": dist,
        "eye_l": EYE_L,
        "eye_r": EYE_R,
        "squint_score_l": 0.0,
        "squint_score_r": 0.0,
        "face_luma": RULES["light"]["min_luma"] + 60,
        "face_width_px": FACE_W,
    }
    return FrameMeasures(**{**base, **over})


def straight(t, **over):
    """Looking straight at the camera: calibration part (a)."""
    return face(t, **{"pitch_deg": 0.0, **over})


def no_face(t):
    return FrameMeasures(t_ms=t, i=t // DT, face=False)


def tip_at(eye: Point, above_mm: float, dx_mm: float = 0.0) -> Box:
    x = eye.x + dx_mm / MM
    y = eye.y - above_mm / MM
    return Box(x - 3, y - 3, x + 3, y + 3, 0.9, "tip")


GOOD_TIP = tip_at(EYE_L, RULES["aim"]["tip_too_close_mm"] + 20)


class Run:
    def __init__(self, rules=R, **kw):
        self.g = GuidanceMachine(rules, **kw)
        self.t = 0
        self.steps = []

    def frame(self, m=None, tip=None, p_drop=None, events=()):
        m = m or face(self.t)
        s = self.g.step(m, tip, p_drop, list(events))
        self.steps.append(s)
        self.t = m.t_ms + DT
        return s

    def hold(self, ms, make=None, **kw):
        end = self.t + ms
        s = None
        while self.t < end:
            s = self.frame(make(self.t) if make else None, **kw)
        return s

    def calibrate(self, make=straight):
        self.hold(R.calibration_ms + DT, make=make)
        assert self.g.state == State.SETUP

    def to_aiming(self, cal=straight):
        self.calibrate(make=cal)
        assert self.frame(tip=GOOD_TIP).state == State.AIMING

    def drop(self, p=0.9, p_drop=None, extra=(), cal=straight):
        self.to_aiming(cal)
        self.frame(tip=GOOD_TIP, events=[Event("DROP", self.t, p), *extra])
        assert self.g.state == State.DROP
        self.hold(R.drop_window_ms, p_drop=p_drop)
        assert self.g.state == State.EYE_CLOSED

    def finish_eye_closed(self, make=None):
        self.hold(R.close_eye_ms, make=make)
        assert self.g.state == State.RESULT

    def cues(self):
        return [c for s in self.steps for c in s.cues]

    def conditions(self):
        return {c for s in self.steps for c in s.conditions}


# ---- calibration ----


def test_starts_in_calibration_and_needs_face_time():
    run = Run()
    s = run.hold(R.calibration_ms, make=straight)
    assert s.state == State.CALIBRATION
    assert run.frame(straight(run.t)).state == State.SETUP
    b = run.g.baseline
    assert b.pitch_deg == pytest.approx(0.0)
    assert b.iris_px == pytest.approx(40.0)
    assert b.mm_per_px == pytest.approx(MM)
    assert b.face_width_px == pytest.approx(FACE_W)
    assert run.g.ear_baseline is None  # part (b) comes in the drop posture


def test_calibration_part_a_is_per_person():
    run = Run(rules=R_REAL_STRAIGHT)
    run.calibrate(make=lambda t: straight(t, pitch_deg=-17.0, face_width_px=350.0))
    b = run.g.baseline
    assert (b.pitch_deg, b.face_width_px) == (pytest.approx(-17.0), 350.0)


def test_calibration_without_pitch_or_face_width():
    run = Run()
    run.calibrate(make=lambda t: straight(t, pitch_deg=None, face_width_px=None))
    b = run.g.baseline
    assert b.pitch_deg is None and b.face_width_px is None
    # Unknown pitch baseline: relative pitch unknown, the pitch check is skipped.
    s = run.frame(face(run.t, pitch_deg=R.pitch_max_deg + 30), tip=GOOD_TIP)
    assert s.state == State.AIMING


def test_calibration_counts_only_continuous_face_time():
    run = Run()
    run.hold(R.calibration_ms // 2, make=straight)
    s = run.frame(no_face(run.t))
    assert s.state == State.CALIBRATION and s.conditions == ("FACE_NOT_VISIBLE",)
    run.hold(R.calibration_ms // 2 + DT, make=straight)
    assert run.g.state == State.CALIBRATION  # the loss broke the sum
    run.hold(R.calibration_ms, make=straight)
    assert run.g.state == State.SETUP


# ---- straight-look guard ----


def test_calibration_refused_with_the_head_tilted_30_deg():
    # T1 A30: raw pitch about +13 deg = straight reference + 30.
    run = Run(rules=R_REAL_STRAIGHT)
    s = run.hold(
        3 * R.calibration_ms, make=lambda t: straight(t, pitch_deg=STRAIGHT + 30)
    )
    assert s.state == State.CALIBRATION and run.g.baseline is None
    assert all("LOOK_STRAIGHT" in st.conditions for st in run.steps)


def test_calibration_accepted_with_the_head_upright():
    run = Run(rules=R_REAL_STRAIGHT)
    run.calibrate(make=lambda t: straight(t, pitch_deg=STRAIGHT))
    assert run.g.baseline.pitch_deg == pytest.approx(STRAIGHT)
    assert not any("LOOK_STRAIGHT" in st.conditions for st in run.steps)


@pytest.mark.parametrize("sign", [1, -1], ids=["back", "forward"])
def test_straight_tolerance_edge(sign):
    tol = R_REAL_STRAIGHT.straight_pitch_tolerance_deg
    ok = Run(rules=R_REAL_STRAIGHT)
    ok.calibrate(make=lambda t: straight(t, pitch_deg=STRAIGHT + sign * tol))
    bad = Run(rules=R_REAL_STRAIGHT)
    s = bad.frame(straight(0, pitch_deg=STRAIGHT + sign * (tol + 0.5)))
    assert s.conditions == ("LOOK_STRAIGHT",)


def _up(t):
    return straight(t, pitch_deg=STRAIGHT)


def _tilted(t):
    # Tilted 30 deg, and an iris value that would show if it entered the baseline.
    return straight(t, pitch_deg=STRAIGHT + 30, iris_px=80.0)


def test_a_single_tilted_frame_does_not_reset_and_stays_out():
    run = Run(rules=R_REAL_STRAIGHT)
    run.hold(R.calibration_ms // 2, make=_up)
    s = run.frame(_tilted(run.t))
    assert s.state == State.CALIBRATION and s.conditions == ("LOOK_STRAIGHT",)
    # The time before the tilt still counts: only about half is left.
    run.hold(R.calibration_ms // 2 + 2 * DT, make=_up)
    assert run.g.state == State.SETUP
    b = run.g.baseline
    assert b.pitch_deg == pytest.approx(STRAIGHT) and b.iris_px == pytest.approx(40.0)


def test_a_tilt_shorter_than_reset_after_does_not_reset():
    reset = R_REAL_STRAIGHT.calibration_reset_after_ms
    run = Run(rules=R_REAL_STRAIGHT)
    run.hold(R.calibration_ms - 2 * DT, make=_up)
    run.hold(reset - DT, make=_tilted)  # run lasts reset - 2 DT
    assert run.g.state == State.CALIBRATION
    # 700 ms counted; the first upright frame after the tilt adds no time (the
    # gap is not face-visible straight time), the next three add 300 ms.
    run.hold(4 * DT, make=_up)
    assert run.g.state == State.SETUP
    assert run.g.baseline.iris_px == pytest.approx(40.0)


def test_a_tilt_longer_than_reset_after_restarts_calibration():
    reset = R_REAL_STRAIGHT.calibration_reset_after_ms
    run = Run(rules=R_REAL_STRAIGHT)
    run.hold(R.calibration_ms - 2 * DT, make=_up)
    run.hold(reset + 2 * DT, make=_tilted)
    run.hold(R.calibration_ms - DT, make=_up)
    assert run.g.state == State.CALIBRATION  # the time before the tilt is gone
    run.hold(2 * DT, make=_up)
    assert run.g.state == State.SETUP
    assert run.g.baseline.iris_px == pytest.approx(40.0)


def test_a_broken_tilt_run_does_not_add_up():
    # Tilted runs shorter than reset_after_ms, split by upright frames, never
    # reset: the run must be without a break.
    reset = R_REAL_STRAIGHT.calibration_reset_after_ms
    run = Run(rules=R_REAL_STRAIGHT)
    run.hold(R.calibration_ms // 2, make=_up)
    for _ in range(3):
        run.hold(reset // 2, make=_tilted)
        run.frame(_up(run.t))
    # 400 ms counted before; with a reset, 700 ms more would not be enough.
    run.hold(R.calibration_ms // 2 + 2 * DT, make=_up)
    assert run.g.state == State.SETUP


# ---- calibration timeout ----

TIMEOUT = R_REAL_STRAIGHT.calibration_timeout_ms


def test_rules_tolerance_and_timeout():
    assert RULES["calibration"]["straight_pitch_tolerance_deg"] == 12
    assert TIMEOUT == RULES["calibration"]["timeout_s"] * 1000


def test_a_checked_calibration_is_verified():
    run = Run(rules=R_REAL_STRAIGHT)
    run.calibrate(make=_up)
    assert run.g.calibration_verified is True
    assert run.g.result().fields()["calibration_verified"] is True


def test_timeout_accepts_the_tilted_baseline_unverified():
    run = Run(rules=R_REAL_STRAIGHT)
    run.hold(TIMEOUT, make=_tilted)
    assert run.g.state == State.CALIBRATION
    assert all("LOOK_STRAIGHT" in st.conditions for st in run.steps)
    s = run.frame(_tilted(run.t))  # t = timeout_s after the first frame
    assert s.state == State.SETUP and "LOOK_STRAIGHT" not in s.conditions
    b = run.g.baseline
    assert b.pitch_deg == pytest.approx(STRAIGHT + 30)
    assert b.iris_px == pytest.approx(80.0)
    assert run.g.calibration_verified is False
    assert run.g.result().fields()["calibration_verified"] is False
    # LOOK_STRAIGHT stops for good: SETUP never raises it.
    for _ in range(20):
        assert "LOOK_STRAIGHT" not in run.frame(_tilted(run.t)).conditions


def test_timeout_takes_only_the_last_duration():
    # Upright frames early, then tilted ones: the baseline at the timeout is
    # the last duration_s, all tilted.
    run = Run(rules=R_REAL_STRAIGHT)
    run.hold(R.calibration_ms // 2, make=_up)
    run.hold(TIMEOUT - R.calibration_ms // 2 + DT, make=_tilted)
    assert run.g.state == State.SETUP
    assert run.g.baseline.pitch_deg == pytest.approx(STRAIGHT + 30)


def test_timeout_mixes_straight_and_tilted_frames_of_the_window():
    run = Run(rules=R_REAL_STRAIGHT)
    run.hold(TIMEOUT - R.calibration_ms // 2, make=_tilted)
    # Upright for the last half: reset_after_ms has passed, so the checked
    # calibration starts over and does not finish before the timeout.
    run.hold(R.calibration_ms // 2 + DT, make=_up)
    assert run.g.state == State.SETUP and run.g.calibration_verified is False
    iris = run.g.baseline.iris_px
    assert 40.0 <= iris <= 80.0


def test_no_timeout_without_a_usable_frame():
    run = Run(rules=R_REAL_STRAIGHT)
    s = run.hold(TIMEOUT + 2 * R.calibration_ms, make=no_face)
    assert s.state == State.CALIBRATION and run.g.baseline is None
    assert s.conditions == ("FACE_NOT_VISIBLE",)
    assert run.g.result().fields()["calibration_verified"] is False


def test_no_timeout_before_it():
    run = Run(rules=R_REAL_STRAIGHT)
    run.hold(TIMEOUT - DT, make=_tilted)
    assert run.g.state == State.CALIBRATION and run.g.baseline is None


def test_frames_without_pitch_are_not_checked():
    run = Run(rules=R_REAL_STRAIGHT)
    run.calibrate(make=lambda t: straight(t, pitch_deg=None))
    assert run.g.baseline.pitch_deg is None


def test_calibration_reports_eye_and_light():
    run = Run()
    s = run.frame(face(0, eye_l=None, face_luma=R.min_luma - 1))
    assert set(s.conditions) == {"EYE_NOT_VISIBLE", "LOW_LIGHT"}


# ---- setup ----


@pytest.mark.parametrize(
    "over,alert",
    [
        ({"dist_mm": R.dist_min_mm - 1}, "TOO_CLOSE"),
        ({"dist_mm": R.dist_max_mm + 1}, "TOO_FAR"),
        ({"pitch_deg": R.pitch_min_deg - 1}, "TILT_HEAD_BACK"),
        ({"pitch_deg": R.pitch_max_deg + 1}, "HEAD_TILTED_TOO_FAR"),
        ({"face_luma": R.min_luma - 1}, "LOW_LIGHT"),
        ({"eye_r": None}, "EYE_NOT_VISIBLE"),
    ],
)
def test_setup_checks(over, alert):
    run = Run()
    run.calibrate()
    s = run.frame(face(run.t, **over), tip=GOOD_TIP)
    assert s.state == State.SETUP
    assert s.conditions == (alert,)


def test_setup_pitch_is_relative_to_the_baseline():
    # T1: raw pitch sat ~17 deg below the label at every angle. With the baseline
    # taken while looking straight, the posture is judged on the difference.
    offset = -17.0
    run = Run(rules=R_REAL_STRAIGHT)
    run.calibrate(make=lambda t: straight(t, pitch_deg=offset))
    # Really tilted just inside the range, raw pitch below it: raw-pitch rules
    # would say TILT_HEAD_BACK.
    raw = offset + R.pitch_min_deg + 1
    assert raw < R.pitch_min_deg
    assert run.frame(face(run.t, pitch_deg=raw), tip=GOOD_TIP).state == State.AIMING
    run = Run(rules=R_REAL_STRAIGHT)
    run.calibrate(make=lambda t: straight(t, pitch_deg=offset))
    # Raw pitch inside the range, relative pitch above it.
    raw = R.pitch_max_deg - 1
    s = run.frame(face(run.t, pitch_deg=raw), tip=GOOD_TIP)
    assert s.conditions == ("HEAD_TILTED_TOO_FAR",)
    s = run.frame(face(run.t, pitch_deg=offset + R.pitch_min_deg - 1), tip=GOOD_TIP)
    assert s.conditions == ("TILT_HEAD_BACK",)


def test_setup_unknown_distance_and_pitch_are_skipped():
    run = Run()
    run.calibrate()
    assert (
        run.frame(face(run.t, dist_mm=None, pitch_deg=None), tip=GOOD_TIP).state
        == State.AIMING
    )


def test_setup_face_and_bottle():
    run = Run()
    run.calibrate()
    assert run.frame(no_face(run.t)).conditions == ("FACE_NOT_VISIBLE",)
    assert run.frame().conditions == ("BOTTLE_NOT_VISIBLE",)
    s = run.frame(tip=GOOD_TIP)
    assert s.state == State.AIMING and s.conditions == ()


# ---- aiming ----


@pytest.mark.parametrize(
    "above_mm,dx_mm,alerts",
    [
        (RULES["aim"]["tip_too_close_mm"] + 20, 0.0, ()),
        (RULES["aim"]["tip_too_close_mm"] / 2, 0.0, ("TIP_TOO_CLOSE",)),
        (-5.0, 0.0, ("TIP_TOO_CLOSE",)),  # 5 mm below the eye centre
        (
            RULES["aim"]["tip_too_close_mm"] + 20,
            RULES["aim"]["tip_over_eye_tolerance_mm"] + 2,
            ("TIP_NOT_OVER_EYE",),
        ),
        (-60.0, 90.0, ("TIP_NOT_OVER_EYE",)),  # the live trial: aside and below
        (-60.0, 0.0, ("TIP_NOT_OVER_EYE",)),  # far below, not aside
        (3.0, RULES["aim"]["tip_too_close_mm"] - 4, ("TIP_TOO_CLOSE",)),  # close, aside
    ],
    ids=[
        "ok",
        "close",
        "5mm-below",
        "off-centre",
        "90-aside-60-below",
        "far-below",
        "close-aside",
    ],
)
def test_aiming_alerts(above_mm, dx_mm, alerts):
    run = Run()
    run.to_aiming()
    s = run.frame(tip=tip_at(EYE_L, above_mm, dx_mm))
    assert s.state == State.AIMING and s.conditions == alerts


def test_aiming_scale_follows_face_width():
    limit = RULES["aim"]["tip_too_close_mm"]
    run = Run()
    run.to_aiming()
    # Head tilted back: the iris looks 25% smaller, so the frame's iris
    # mm_per_px is 4/3 too large and the tip, really limit - 1 mm above the eye,
    # would look (limit - 1) x 4/3 mm away: no alert. The face width is
    # unchanged, so the guidance keeps the calibration scale and warns.
    shrunk_iris = face(run.t, iris_px=30.0, mm_per_px=MM * 40 / 30)
    assert (limit - 1) * 40 / 30 > limit
    assert run.g.guidance_mm_per_px(shrunk_iris) == pytest.approx(MM)
    s = run.frame(shrunk_iris, tip=tip_at(EYE_L, limit - 1))
    assert s.conditions == ("TIP_TOO_CLOSE",)
    # Face 20% smaller in the image (further away): 1 px is 1.25x the mm.
    far = face(run.t, face_width_px=FACE_W * 0.8)
    assert run.g.guidance_mm_per_px(far) == pytest.approx(MM / 0.8)
    # tip_at places the tip with the calibration scale MM: x 0.8 px-equivalent.
    s = run.frame(far, tip=tip_at(EYE_L, (limit + 1) * 0.8))
    assert s.conditions == ()
    s = run.frame(far, tip=tip_at(EYE_L, (limit - 1) * 0.8))
    assert s.conditions == ("TIP_TOO_CLOSE",)


def test_aiming_scale_falls_back_to_frame_mm_per_px():
    run = Run()
    run.to_aiming()
    m = face(run.t, face_width_px=None, mm_per_px=MM * 2)
    assert run.g.guidance_mm_per_px(m) == pytest.approx(MM * 2)
    assert (
        run.g.guidance_mm_per_px(face(run.t, face_width_px=None, mm_per_px=None))
        is None
    )
    run2 = Run()
    run2.calibrate(make=lambda t: straight(t, face_width_px=None))
    assert run2.g.guidance_mm_per_px(face(run2.t, mm_per_px=MM * 3)) == pytest.approx(
        MM * 3
    )


def test_aiming_uses_nearest_eye():
    run = Run()
    run.to_aiming()
    assert run.frame(tip=tip_at(EYE_R, 30)).conditions == ()


def test_face_lost_in_aiming_falls_back_after_tolerance():
    run = Run()
    run.to_aiming()
    t0 = run.t
    run.hold(R.face_lost_tolerance_ms, make=no_face)
    assert run.g.state == State.AIMING
    s = run.frame(no_face(t0 + R.face_lost_tolerance_ms))
    assert s.state == State.SETUP and s.conditions == ("FACE_NOT_VISIBLE",)


def back_in_setup(tip=GOOD_TIP) -> Run:
    """Aims (tip) with EAR 0.30, then loses the face until SETUP."""
    run = Run()
    run.to_aiming()
    run.hold(R.ear_window_ms * 2, tip=tip)
    run.hold(R.face_lost_tolerance_ms + DT, make=no_face)
    assert run.g.state == State.SETUP
    return run


def drop_event(run, kind="DROP"):
    return [Event(kind, run.t, None)]


def test_drop_counts_in_setup_after_aiming_without_a_face():
    run = back_in_setup()
    assert run.frame(no_face(run.t), events=drop_event(run)).state == State.DROP
    run.hold(R.drop_window_ms, make=no_face)
    assert run.g.state == State.EYE_CLOSED
    r = run.g.result()
    assert (r.eye, r.drop_count) == ("left", 1)


def test_drop_in_the_first_setup_is_ignored():
    run = Run()
    run.calibrate()
    assert run.frame(events=drop_event(run)).state == State.SETUP
    # also on the frame that moves on to AIMING
    assert run.frame(tip=GOOD_TIP, events=drop_event(run)).state == State.AIMING
    assert run.g.result().drop_count == 0


def test_squeeze_in_setup_after_aiming_is_ignored():
    run = back_in_setup()
    s = run.frame(events=drop_event(run, "SQUEEZE"))
    assert s.state == State.SETUP


def test_drop_in_setup_after_aiming_without_a_known_eye():
    run = back_in_setup(tip=None)
    # a tip on the frame of the drop is not from AIMING either
    run.frame(tip=GOOD_TIP, events=drop_event(run))
    assert run.g.state == State.DROP and run.g.result().eye == "unknown"


def test_ear_baseline_of_a_drop_in_setup_is_from_the_end_of_aiming():
    run = back_in_setup()
    run.hold(R.ear_window_ms * 2, make=lambda t: face(t, ear_l=0.1, ear_r=0.1))
    run.frame(face(run.t, ear_l=0.1, ear_r=0.1), events=drop_event(run))
    assert run.g.ear_baseline.ear_l == pytest.approx(0.30)


def test_ear_baseline_after_aiming_again_is_taken_as_always():
    run = back_in_setup()
    run.hold(R.ear_window_ms * 2, make=lambda t: face(t, ear_l=0.22, ear_r=0.22))
    run.frame(face(run.t, ear_l=0.22, ear_r=0.22), tip=GOOD_TIP)
    assert run.g.state == State.AIMING
    run.frame(face(run.t, ear_l=0.22, ear_r=0.22), tip=GOOD_TIP, events=drop_event(run))
    assert run.g.state == State.DROP
    assert run.g.ear_baseline.ear_l == pytest.approx(0.22)


def test_short_face_loss_in_aiming_is_tolerated():
    run = Run()
    run.to_aiming()
    run.hold(R.face_lost_tolerance_ms - DT, make=no_face)
    run.frame(tip=GOOD_TIP)
    run.hold(R.face_lost_tolerance_ms - DT, make=no_face)
    assert run.g.state == State.AIMING


@pytest.mark.parametrize("kind", ["SQUEEZE", "DROP"])
def test_squeeze_or_drop_moves_to_drop(kind):
    run = Run()
    run.to_aiming()
    assert run.frame(tip=GOOD_TIP, events=[Event(kind, run.t)]).state == State.DROP


# ---- drop, eye closed, result ----


@pytest.mark.parametrize(
    "p,decision",
    [
        (R.p_yes_min, "yes"),
        (R.p_no_max, "no"),
        ((R.p_yes_min + R.p_no_max) / 2, "unsure"),
        (None, "unsure"),
    ],
)
def test_entered_eye_decision(p, decision):
    run = Run()
    run.drop(p=p)
    assert run.g.result().entered_eye.decision == decision
    assert run.g.result().entered_eye.p == p


def test_p_drop_frames_count_in_the_window():
    run = Run()
    run.drop(p=None, p_drop=0.95)
    assert run.g.result().entered_eye.decision == "yes"


def test_happy_path_result():
    run = Run()
    run.drop(p=0.9, extra=[Event("DROP", 0, None)])
    assert run.steps[-1].cues == ("CLOSE_EYE_GENTLY",)
    closed = R.closed_ratio * 0.30 / 2
    run.finish_eye_closed(make=lambda t: face(t, ear_l=closed, ear_r=closed))
    assert run.steps[-1].cues == ("TIME_UP",)
    r = run.g.result()
    assert r.completed and r.eye == "left" and r.drop_count == 2
    assert r.tip_contact is False
    assert r.eye_closed_s == pytest.approx(R.close_eye_ms / 1000, abs=0.2)
    assert run.cues() == ["CLOSE_EYE_GENTLY", "TIME_UP"]


def test_eye_closed_measures_only_closed_time():
    run = Run()
    run.drop()
    closed = R.closed_ratio * 0.30 / 2
    half = R.close_eye_ms // 2
    run.hold(half, make=lambda t: face(t, ear_l=closed))
    run.finish_eye_closed()  # open for the rest
    assert run.g.result().eye_closed_s == pytest.approx(half / 1000, abs=0.2)


def test_face_lost_while_eye_closed_keeps_timer():
    run = Run()
    run.drop()
    entered = run.steps[-1].t_ms
    run.hold(R.close_eye_ms // 2, make=no_face)
    run.finish_eye_closed()
    time_up = next(s.t_ms for s in run.steps if "TIME_UP" in s.cues)
    assert time_up - entered == R.close_eye_ms
    assert run.g.result().eye_closed_s is None


def test_dont_squeeze_eye():
    # Calibration squint 0 on both eyes: threshold = 0 + squeeze.margin.
    run = Run()
    run.drop()
    assert run.g.squeeze_threshold("l") == pytest.approx(R.squeeze_margin)
    s = run.frame(face(run.t, squint_score_l=R.squeeze_margin))
    assert s.conditions == ("DONT_SQUEEZE_EYE",)
    assert run.frame(face(run.t, squint_score_r=1.0)).conditions == ()  # other eye


# ---- squint baseline (calibration part a) ----


def test_rules_squeeze_margin_and_reference():
    assert RULES["squeeze"]["margin"] == 0.2
    assert RULES["calibration"]["straight_pitch_deg"] == -13


@pytest.mark.parametrize("n", [1, 2, 5, 11, 12, 37])
def test_p90_matches_numpy(n):
    from isabet.guidance.state import _p90_or_none

    rng = np.random.default_rng(n)
    v = list(rng.random(n))
    assert _p90_or_none(v) == pytest.approx(float(np.percentile(v, 90)))
    assert _p90_or_none([]) is None


def _squinting(base_l, base_r=0.0):
    """Calibration frames whose squint goes 0 .. base (p90 known)."""
    k = {"i": 0}

    def make(t):
        k["i"] += 1
        f = (k["i"] % 10) / 9  # 0 .. 1 in ten steps
        return straight(t, squint_score_l=base_l * f, squint_score_r=base_r * f)

    return make


def test_squint_p90_baseline_per_eye():
    run = Run()
    run.calibrate(make=_squinting(0.4, 0.1))
    b = run.g.baseline
    assert 0.3 < b.squint_l_p90 <= 0.4 and 0.07 < b.squint_r_p90 <= 0.1
    assert run.g.squeeze_threshold("l") == pytest.approx(
        b.squint_l_p90 + R.squeeze_margin
    )
    assert run.g.squeeze_threshold("r") == pytest.approx(
        b.squint_r_p90 + R.squeeze_margin
    )


def _eye_closed_with(base, squint):
    """A person with squint baseline `base` on the treated (left) eye; the
    conditions of an eye-closed frame with that eye's squint at `squint`."""
    run = Run()
    run.drop(cal=lambda t: straight(t, squint_score_l=base, squint_score_r=base))
    assert run.g.baseline.squint_l_p90 == pytest.approx(base)
    return run.frame(face(run.t, ear_l=0.1, squint_score_l=squint)).conditions


def test_a_squinty_person_is_not_told_off_for_their_own_level():
    # Baseline 0.45: threshold 0.65. 0.55 is above the fixed 0.5 but normal here.
    assert "DONT_SQUEEZE_EYE" not in _eye_closed_with(0.45, 0.55)
    assert "DONT_SQUEEZE_EYE" in _eye_closed_with(0.45, 0.65)


def test_a_low_baseline_catches_a_squeeze_below_the_fixed_threshold():
    # Baseline 0.05: threshold 0.25. 0.3 is below the fixed 0.5 yet a squeeze.
    assert "DONT_SQUEEZE_EYE" in _eye_closed_with(0.05, 0.3)
    assert "DONT_SQUEEZE_EYE" not in _eye_closed_with(0.05, 0.2)


def test_rules_squeeze_max_threshold():
    assert RULES["squeeze"]["max_threshold"] == 0.9
    assert R.squeeze_max_threshold == 0.9


@pytest.mark.parametrize("base", [0.7, 0.85, 1.0])
def test_a_high_baseline_is_capped_at_max_threshold(base):
    # p90 0.85 + margin 0.2 = 1.05: the alert could never play without the cap.
    run = Run()
    run.drop(cal=lambda t: straight(t, squint_score_l=base, squint_score_r=base))
    assert run.g.squeeze_threshold("l") == pytest.approx(R.squeeze_max_threshold)
    assert run.g.squeeze_threshold("r") == pytest.approx(R.squeeze_max_threshold)
    below = face(run.t, ear_l=0.1, squint_score_l=R.squeeze_max_threshold - 0.01)
    assert "DONT_SQUEEZE_EYE" not in run.frame(below).conditions
    at = face(run.t, ear_l=0.1, squint_score_l=R.squeeze_max_threshold)
    assert "DONT_SQUEEZE_EYE" in run.frame(at).conditions


def test_below_the_cap_the_threshold_is_p90_plus_margin():
    run = Run()
    run.drop(cal=lambda t: straight(t, squint_score_l=0.6, squint_score_r=0.6))
    assert run.g.squeeze_threshold("l") == pytest.approx(0.6 + R.squeeze_margin)


def test_no_squint_while_calibrating_falls_back_to_squint_score_min():
    run = Run()
    run.drop(cal=lambda t: straight(t, squint_score_l=None, squint_score_r=None))
    assert run.g.baseline.squint_l_p90 is None
    assert run.g.squeeze_threshold("l") == R.squint_score_min
    below = face(run.t, squint_score_l=R.squint_score_min - 0.01)
    assert "DONT_SQUEEZE_EYE" not in run.frame(below).conditions
    at = face(run.t, squint_score_l=R.squint_score_min)
    assert "DONT_SQUEEZE_EYE" in run.frame(at).conditions


def test_squint_of_tilted_calibration_frames_stays_out():
    run = Run(rules=R_REAL_STRAIGHT)
    run.hold(R.calibration_ms // 2, make=lambda t: straight(t, pitch_deg=STRAIGHT))
    run.frame(straight(run.t, pitch_deg=STRAIGHT + 30, squint_score_l=0.9))
    run.calibrate(make=lambda t: straight(t, pitch_deg=STRAIGHT))
    assert run.g.baseline.squint_l_p90 == pytest.approx(0.0)


def test_squint_baseline_on_the_timeout():
    run = Run(rules=R_REAL_STRAIGHT)
    run.hold(
        R_REAL_STRAIGHT.calibration_timeout_ms + DT,
        make=lambda t: straight(t, pitch_deg=STRAIGHT + 30, squint_score_l=0.3),
    )
    assert run.g.state == State.SETUP and not run.g.calibration_verified
    assert run.g.baseline.squint_l_p90 == pytest.approx(0.3)


# ---- calibration part (b): open-eye EAR in the drop posture ----


def test_ear_baseline_from_the_drop_posture():
    run = Run()
    run.calibrate(make=lambda t: straight(t, ear_l=0.28, ear_r=0.28))
    run.hold(R.ear_window_ms * 2, make=lambda t: face(t, ear_l=0.22, ear_r=0.24))
    assert run.g.ear_baseline is None  # taken on entering DROP
    run.frame(tip=GOOD_TIP)
    run.frame(
        face(run.t, ear_l=0.22, ear_r=0.24),
        tip=GOOD_TIP,
        events=[Event("DROP", run.t, 0.9)],
    )
    b = run.g.ear_baseline
    assert (b.ear_l, b.ear_r) == (pytest.approx(0.22), pytest.approx(0.24))
    assert b.closed_threshold("l", R.closed_ratio) == pytest.approx(
        0.22 * R.closed_ratio
    )


def test_ear_baseline_uses_the_last_window_only():
    run = Run()
    run.calibrate()
    run.hold(R.ear_window_ms * 3, make=lambda t: face(t, ear_l=0.35, ear_r=0.35))
    run.hold(R.ear_window_ms, make=lambda t: face(t, ear_l=0.22, ear_r=0.22))
    run.frame(face(run.t, ear_l=0.22, ear_r=0.22), tip=GOOD_TIP)
    run.frame(tip=GOOD_TIP, events=[Event("DROP", run.t, 0.9)])
    assert run.g.ear_baseline.ear_l == pytest.approx(0.22)


def test_ear_baseline_skips_frames_outside_the_pitch_range():
    run = Run()
    run.calibrate()
    run.hold(R.ear_window_ms, make=lambda t: face(t, ear_l=0.22, ear_r=0.22))
    run.frame(tip=GOOD_TIP)  # AIMING; pitch is not checked there
    # Head drifts out of range just before the drop: those frames do not count.
    out = R.pitch_max_deg + 10
    run.frame(face(run.t, pitch_deg=out, ear_l=0.40, ear_r=0.40), tip=GOOD_TIP)
    run.frame(
        face(run.t, pitch_deg=out, ear_l=0.40, ear_r=0.40),
        tip=GOOD_TIP,
        events=[Event("DROP", run.t, 0.9)],
    )
    assert run.g.ear_baseline.ear_l == pytest.approx(0.22)


def test_no_drop_posture_frames_no_eye_closed_time():
    run = Run()
    run.calibrate(make=lambda t: straight(t, pitch_deg=None))  # no relative pitch
    run.frame(tip=GOOD_TIP)
    run.frame(tip=GOOD_TIP, events=[Event("DROP", run.t, 0.9)])
    assert run.g.ear_baseline is None
    run.hold(R.drop_window_ms)
    closed = R.closed_ratio * 0.30 / 2
    run.finish_eye_closed(make=lambda t: face(t, ear_l=closed, ear_r=closed))
    r = run.g.result()
    assert r.completed and r.eye_closed_s is None  # not guessed


def test_entered_eye_thresholds_come_from_rules_only():
    # p_yes_min / p_no_max are placeholders without a model: nothing in the
    # code assumes their values; overriding them moves the decision.
    p = 0.5
    for over, decision in (
        ({"p_yes_min": 0.4, "p_no_max": 0.1}, "yes"),
        ({"p_yes_min": 0.9, "p_no_max": 0.6}, "no"),
        ({"p_yes_min": 0.9, "p_no_max": 0.1}, "unsure"),
    ):
        rules = GuidanceRules.from_rules(
            merge_overrides(RULES, {**FAST, "drop": {**FAST["drop"], **over}})
        )
        run = Run()
        run.g = GuidanceMachine(rules)
        run.drop(p=p)
        assert run.g.result().entered_eye.decision == decision


def test_tip_contact_event():
    run = Run()
    run.drop(extra=[Event("TIP_CONTACT", 0)])
    assert run.g.result().tip_contact is True
    assert Run(events_available=False).g.result().tip_contact is None


def test_incomplete_session_result():
    run = Run()
    run.to_aiming()
    r = run.g.result()
    assert not r.completed and r.eye == "unknown" and r.eye_closed_s is None
    assert r.entered_eye.decision == "unsure" and r.drop_count == 0


# ---- second drug ----


def _second_drug(enabled, p):
    run = Run(second_drug_enabled=enabled)
    run.drop(p=p)
    run.finish_eye_closed()
    run.hold(R.second_drug_wait_ms + 3 * DT)
    return run


def test_second_drug_enabled_and_yes():
    run = _second_drug(True, 0.9)
    states = [s.state for s in run.steps]
    assert State.SECOND_DRUG_WAIT in states
    assert run.cues() == [
        "CLOSE_EYE_GENTLY",
        "TIME_UP",
        "WAIT_SECOND_DRUG",
        "SECOND_DRUG_READY",
    ]
    wait = next(s.t_ms for s in run.steps if "WAIT_SECOND_DRUG" in s.cues)
    ready = next(s.t_ms for s in run.steps if "SECOND_DRUG_READY" in s.cues)
    assert ready - wait == R.second_drug_wait_ms


@pytest.mark.parametrize(
    "enabled,p", [(False, 0.9), (True, 0.5), (True, 0.1), (True, None)]
)
def test_no_second_drug_otherwise(enabled, p):
    run = _second_drug(enabled, p)
    assert State.SECOND_DRUG_WAIT not in [s.state for s in run.steps]
    assert run.cues() == ["CLOSE_EYE_GENTLY", "TIME_UP"]
    assert run.g.state == State.RESULT


# ---- eye side and mirroring ----


@pytest.mark.parametrize(
    "mirrored,eye", [(False, "left"), (True, "left"), (None, "unknown")]
)
def test_result_eye_and_mirroring(mirrored, eye):
    run = Run(mirrored=mirrored)
    run.drop()
    assert run.g.result().eye == eye


def test_right_eye():
    run = Run()
    run.calibrate()
    tip = tip_at(EYE_R, 30)
    run.frame(tip=tip)
    run.frame(tip=tip)
    run.frame(tip=tip, events=[Event("DROP", run.t, 0.9)])
    assert run.g.result().eye == "right"


# ---- determinism and contract ----


def _scripted_run():
    run = Run(second_drug_enabled=True)
    run.drop(extra=[Event("TIP_CONTACT", 0)])
    run.finish_eye_closed(make=lambda t: face(t, ear_l=0.1, squint_score_l=0.9))
    run.hold(R.second_drug_wait_ms + DT)
    return run.steps, run.g.result()


def test_same_input_same_output():
    assert _scripted_run() == _scripted_run()


def test_time_must_not_go_back():
    run = Run()
    run.frame(face(500))
    with pytest.raises(ValueError):
        run.frame(face(400))


def test_rules_missing_key_fails_early():
    rules = merge_overrides(RULES, {})
    del rules["drop"]
    with pytest.raises(KeyError):
        GuidanceRules.from_rules(rules)


def test_merge_overrides_is_nested_and_pure():
    merged = merge_overrides(RULES, {"drop": {"window_ms": 1}})
    assert merged["drop"]["window_ms"] == 1
    assert merged["drop"]["p_yes_min"] == RULES["drop"]["p_yes_min"]
    assert RULES["drop"]["window_ms"] != 1 or True
    assert load_rules()["drop"] == RULES["drop"]


def test_result_fields_match_schema_names():
    from test_contracts import RESULT

    fields = GuidanceMachine(R).result().fields()
    assert set(fields) <= set(RESULT)


def test_states_match_contract():
    from test_contracts import CONTRACTS, load

    enum = load(CONTRACTS / "frame_log.schema.json")["properties"]["state"]["enum"]
    assert [s.value for s in State] == [e for e in enum if e is not None]


def test_step_is_frozen():
    s = Run().frame()
    with pytest.raises(dataclasses.FrozenInstanceError):
        s.state = State.SETUP


def test_no_tilt_back_condition_on_an_unverified_baseline():
    run = Run(rules=R_REAL_STRAIGHT)
    run.hold(TIMEOUT + DT, make=_tilted)
    assert run.g.state == State.SETUP and not run.g.calibration_verified
    low = run.frame(_tilted(run.t))  # relative pitch 0 < head_pitch_deg.min
    assert "TILT_HEAD_BACK" not in low.conditions
    far = run.frame(straight(run.t, pitch_deg=STRAIGHT + 30 + R.pitch_max_deg + 5))
    assert "HEAD_TILTED_TOO_FAR" in far.conditions


def test_tilt_back_condition_on_a_verified_baseline():
    run = Run(rules=R_REAL_STRAIGHT)
    run.calibrate(make=_up)
    s = run.frame(straight(run.t, pitch_deg=STRAIGHT))
    assert "TILT_HEAD_BACK" in s.conditions
