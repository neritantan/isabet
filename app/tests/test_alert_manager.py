"""Alert manager (guidance/alerts.py): persistence, cooldown, single voice,
priority, on synthetic specs and on the real catalogue."""

from itertools import pairwise

import pytest
from isabet.guidance.alerts import (
    AlertManager,
    AlertSpec,
    Started,
    alert_specs,
    audio_durations_ms,
)
from isabet.paths import SHARED, load_alerts, load_rules

RULES = load_rules()
PREEMPT = 80
DT = 100

SPECS = {
    s.id: s
    for s in (
        AlertSpec("SETUP_A", 30, cooldown_ms=4000, min_persist_ms=300, order=0),
        AlertSpec("SETUP_B", 30, cooldown_ms=4000, min_persist_ms=300, order=1),
        AlertSpec("MID", 60, cooldown_ms=0, min_persist_ms=0, order=2),
        AlertSpec("URGENT", 90, cooldown_ms=2000, min_persist_ms=100, order=3),
        AlertSpec("CUE", 30, cooldown_ms=0, min_persist_ms=300, order=4),
    )
}
SOUND_MS = 1500


def manager(**durations):
    d = {a: SOUND_MS for a in SPECS} | durations
    return AlertManager(SPECS, d, preempt_min_priority=PREEMPT)


def run(m, frames):
    """frames: list of (t_ms, conditions, cues); returns the starts."""
    return [s for t, c, q in frames if (s := m.update(t, c, q)) is not None]


def hold(alert, t0, t1, step=DT):
    return [(t, [alert], []) for t in range(t0, t1, step)]


# ---- persistence ----


def test_condition_must_persist():
    m = manager()
    assert m.update(0, ["SETUP_A"]) is None
    assert m.update(200, ["SETUP_A"]) is None
    assert m.update(300, ["SETUP_A"]) == Started(300, "SETUP_A")


def test_a_break_restarts_persistence():
    m = manager()
    starts = run(m, [(0, ["SETUP_A"], []), (200, [], []), (300, ["SETUP_A"], [])])
    assert starts == []
    assert m.update(500, ["SETUP_A"]) is None
    assert m.update(600, ["SETUP_A"]).id == "SETUP_A"


def test_a_trembling_hand_does_not_ring():
    m = manager()
    flicker = [
        (t, ["SETUP_A"] if (t // DT) % 2 else [], []) for t in range(0, 3000, DT)
    ]
    assert run(m, flicker) == []


# ---- cooldown ----


def test_cooldown_counts_from_the_start():
    m = manager()
    starts = run(m, hold("SETUP_A", 0, 10_000))
    assert [s.t_ms for s in starts] == [300, 4300, 8300]


def test_same_alert_does_not_repeat_back_to_back():
    # Plan WP5 "Done when": a condition that holds for a minute plays every
    # cooldown, never on consecutive frames.
    for a, spec in SPECS.items():
        if spec.cooldown_ms == 0:
            continue
        starts = run(manager(), hold(a, 0, 60_000))
        gaps = [b.t_ms - a_.t_ms for a_, b in pairwise(starts)]
        assert gaps and min(gaps) >= spec.cooldown_ms


# ---- single voice and preemption ----


def test_second_alert_waits_for_the_sound():
    m = manager()
    frames = [(t, ["SETUP_A", "SETUP_B"], []) for t in range(0, 3000, DT)]
    starts = run(m, frames)
    assert [(s.t_ms, s.id) for s in starts] == [(300, "SETUP_A"), (1800, "SETUP_B")]


def test_urgent_alert_interrupts():
    m = manager()
    run(m, hold("SETUP_A", 0, 400))
    assert m.playing == "SETUP_A"
    assert m.update(500, ["SETUP_A", "URGENT"]) is None  # persistence 100 ms
    s = m.update(600, ["SETUP_A", "URGENT"])
    assert s == Started(600, "URGENT", interrupted="SETUP_A")
    assert m.playing == "URGENT"


def test_below_preempt_priority_never_interrupts():
    m = manager()
    run(m, hold("SETUP_A", 0, 400))
    assert m.update(500, ["SETUP_A", "MID"]) is None  # 60 < 80: waits
    s = m.update(300 + SOUND_MS, ["SETUP_A", "MID"])
    assert s.id == "MID" and s.interrupted is None


def test_urgent_alert_does_not_interrupt_itself():
    m = manager(URGENT=5000)  # sound longer than its cooldown
    starts = run(m, hold("URGENT", 0, 6000))
    assert [s.t_ms for s in starts] == [100, 5100]
    assert all(s.interrupted is None for s in starts)


# ---- priority ----


def test_higher_priority_first_and_ties_in_catalogue_order():
    m = manager()
    s = m.update(0, ["SETUP_B", "MID", "SETUP_A"])
    assert s.id == "MID"
    m2 = manager()
    m2.update(0, ["SETUP_B", "SETUP_A"])
    assert m2.update(300, ["SETUP_B", "SETUP_A"]).id == "SETUP_A"


def test_at_most_one_start_per_frame():
    m = manager(MID=0)  # zero-length sound
    assert m.update(0, ["MID"], ["CUE"]).id == "MID"
    assert m.update(100, [], []).id == "CUE"


# ---- cues ----


def test_cue_skips_persistence():
    assert manager().update(0, cues=["CUE"]) == Started(0, "CUE")


def test_cue_waits_and_is_never_dropped():
    m = manager()
    run(m, hold("SETUP_A", 0, 400))
    assert m.update(400, cues=["CUE"]) is None  # sound playing
    assert m.update(1000) is None
    assert m.update(300 + SOUND_MS) == Started(300 + SOUND_MS, "CUE")
    assert m.update(5000) is None  # played once


def test_condition_that_ends_while_waiting_is_dropped():
    m = manager()
    run(m, [(t, ["SETUP_A", "SETUP_B"], []) for t in range(0, 1000, DT)])
    assert m.update(300 + SOUND_MS, []) is None  # SETUP_B no longer holds


# ---- errors ----


def test_unknown_alert_and_time_going_back():
    m = manager()
    with pytest.raises(ValueError):
        m.update(0, ["NOPE"])
    m.update(500)
    with pytest.raises(ValueError):
        m.update(400)


def test_every_alert_needs_a_sound_length():
    with pytest.raises(ValueError, match="URGENT"):
        AlertManager(
            SPECS,
            {a: 1 for a in SPECS if a != "URGENT"},
            preempt_min_priority=PREEMPT,
        )


# ---- real catalogue and files ----


def test_timing_precedence_from_the_files():
    alerts = [
        {"id": "OWN", "priority": 10, "cooldown_s": 1.5, "min_persist_ms": 50},
        {"id": "DEFAULTS", "priority": 10},
    ]
    specs = alert_specs(alerts, RULES)
    assert (specs["OWN"].cooldown_ms, specs["OWN"].min_persist_ms) == (1500, 50)
    d = RULES["alerts"]
    assert specs["DEFAULTS"].cooldown_ms == round(d["default_cooldown_s"] * 1000)
    assert specs["DEFAULTS"].min_persist_ms == d["default_min_persist_ms"]
    assert (specs["OWN"].order, specs["DEFAULTS"].order) == (0, 1)


def test_real_catalogue_and_audio():
    alerts = load_alerts()
    folder = SHARED / "audio" / RULES["language"]
    durations = audio_durations_ms(alerts, folder)
    assert set(durations) == {a["id"] for a in alerts}
    assert all(ms > 0 for ms in durations.values())
    m = AlertManager.from_files(alerts, RULES, folder)
    assert m.preempt_min_priority == RULES["alerts"]["preempt_min_priority"]
    # TIP_TOO_CLOSE is the urgent one: it cuts off a setup alert.
    tilt = m.specs["TILT_HEAD_BACK"]
    m.update(0, ["TILT_HEAD_BACK"])
    assert m.update(tilt.min_persist_ms, ["TILT_HEAD_BACK"]).id == "TILT_HEAD_BACK"
    t = tilt.min_persist_ms + DT
    m.update(t, ["TIP_TOO_CLOSE"])
    s = m.update(t + m.specs["TIP_TOO_CLOSE"].min_persist_ms, ["TIP_TOO_CLOSE"])
    assert s.id == "TIP_TOO_CLOSE" and s.interrupted == "TILT_HEAD_BACK"


# ---- with the state machine ----


def test_state_machine_steps_to_sounds():
    from test_guidance_state import FAST, R, Run, face

    alerts = load_alerts()
    rules = {**RULES, **FAST}
    m = AlertManager.from_files(alerts, rules, SHARED / "audio" / RULES["language"])
    run = Run()
    run.calibrate()
    # Head not tilted back enough for 10 s: TILT_HEAD_BACK every cooldown.
    run.hold(10_000, make=lambda t: face(t, pitch_deg=R.pitch_min_deg - 5))
    run.drop()
    run.finish_eye_closed()
    # FAST close_eye (2 s) is shorter than the CLOSE_EYE_GENTLY sound: TIME_UP
    # waits for it and plays once it ends.
    run.hold(m.durations_ms["CLOSE_EYE_GENTLY"])
    starts = [s for st in run.steps if (s := m.update(st.t_ms, st.conditions, st.cues))]
    tilt = [s.t_ms for s in starts if s.id == "TILT_HEAD_BACK"]
    assert len(tilt) >= 2
    assert min(b - a for a, b in pairwise(tilt)) >= (
        m.specs["TILT_HEAD_BACK"].cooldown_ms
    )
    assert [s.id for s in starts if s.id != "TILT_HEAD_BACK"] == [
        "CLOSE_EYE_GENTLY",
        "TIME_UP",
    ]


def test_tilted_calibration_plays_look_straight():
    from test_guidance_state import R_REAL_STRAIGHT, STRAIGHT, Run, straight

    m = AlertManager.from_files(
        load_alerts(), RULES, SHARED / "audio" / RULES["language"]
    )
    run = Run(rules=R_REAL_STRAIGHT)
    run.hold(6000, make=lambda t: straight(t, pitch_deg=STRAIGHT + 30))
    starts = [s for st in run.steps if (s := m.update(st.t_ms, st.conditions, st.cues))]
    assert [s.id for s in starts] == ["LOOK_STRAIGHT", "LOOK_STRAIGHT"]
    assert starts[1].t_ms - starts[0].t_ms == m.specs["LOOK_STRAIGHT"].cooldown_ms
