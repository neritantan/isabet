"""Session.process end to end: fake face tracker + scripted tip, drop and
events -> state machine -> alert manager -> frames.jsonl lines, result.json."""

import numpy as np
import pytest
from isabet.contracts import Event, Frame
from isabet.events.scripted import ScriptedEventDetector
from isabet.guidance.rules import merge_overrides
from isabet.infer.scripted import ScriptedModels
from isabet.measures.pose import rotation_from_pose
from isabet.paths import load_alerts, load_rules
from isabet.perception.face import FaceResult
from isabet.pipeline import LogAudio, Session
from synthetic import face_points

RULES = load_rules()
FAST = {
    "calibration": {"duration_s": 1, "ear_window_s": 0.5, "straight_pitch_deg": 0},
    "timers_s": {"close_eye": 2, "second_drug_wait": 1},
    "drop": {"window_ms": 300},
}
DT = 100
POSTURE = (RULES["head_pitch_deg"]["min"] + RULES["head_pitch_deg"]["max"]) / 2
# Durations for every alert so the test does not depend on the audio files.
SOUND_MS = 500
CAL_MS = 1000


class PoseTracker:
    """A frontal synthetic face; pitch 0 for the first second, then POSTURE."""

    def __init__(self, posture_from_ms=CAL_MS + DT, face_until_ms=None):
        self.posture_from_ms = posture_from_ms
        self.face_until_ms = face_until_ms

    def detect(self, bgr, t_ms):
        if self.face_until_ms is not None and t_ms >= self.face_until_ms:
            return None
        pitch = POSTURE if t_ms >= self.posture_from_ms else 0.0
        m = np.eye(4)
        m[:3, :3] = rotation_from_pose(pitch, 0.0, 0.0)
        return FaceResult(points=face_points(), blendshapes={}, matrix=m)


IMG = np.full((600, 800, 3), 128, np.uint8)
LEFT_EYE = (500.0, 400.0)  # face_points: the person's left eye on the image's right


def frames(n):
    return [Frame(i, i * DT, IMG) for i in range(n)]


def scenario(drop_at: int, n: int, p=0.9, tip_from: int = 12):
    """Tip 30 mm (at the 40 px iris scale) above the left eye from tip_from."""
    mm = RULES["measures"]["iris_diameter_mm"] / 40
    tip = {"x": LEFT_EYE[0], "y": LEFT_EYE[1] - 30 / mm, "score": 0.9}
    out = []
    for i in range(n):
        f = {"t_ms": i * DT, "i": i, "face": True}
        if i >= tip_from:
            f["tip"] = tip
        if i == drop_at:
            f["events"] = [{"kind": "DROP", "t_ms": i * DT, "p": p}]
        out.append(f)
    return {"schema_version": 1, "name": "drop_left", "frames": out, "expected": {}}


def session(sc=None, **kw):
    alerts = load_alerts()
    rules = merge_overrides(RULES, FAST)
    fake = ScriptedModels(sc) if sc else None
    s = Session(
        tracker=kw.pop("tracker", PoseTracker()),
        f_px=None,
        mirrored=kw.pop("mirrored", False),
        tip_detector=fake,
        drop_classifier=fake,
        event_detector=ScriptedEventDetector.from_scenario(sc) if sc else None,
        rules=rules,
        alerts=alerts,
        **kw,
    )
    s.alerts.durations_ms = {a["id"]: SOUND_MS for a in alerts}
    return s


def test_scripted_session_end_to_end(schema_errors):
    n = 60
    # SETUP from frame 10; no tip for 500 ms (> min_persist_ms), then the tip.
    sc = scenario(drop_at=24, n=n, tip_from=16)
    s = session(sc)
    outs = [s.process(f) for f in frames(n)]
    states = [o.step.state.value for o in outs]
    first = {st: states.index(st) for st in dict.fromkeys(states)}
    assert list(first) == [
        "CALIBRATION",
        "SETUP",
        "AIMING",
        "DROP",
        "EYE_CLOSED",
        "RESULT",
    ]
    assert first["AIMING"] == 16 and first["DROP"] == 24
    lines = [o.line() for o in outs]
    for line in lines:
        assert schema_errors("frame_log", line) == []
    # Before the tip shows up, SETUP asks for the bottle.
    started = [(o.step.t_ms, o.started.id) for o in outs if o.started]
    assert started[0][1] == "BOTTLE_NOT_VISIBLE"
    ids = [a for _, a in started]
    assert ids.index("CLOSE_EYE_GENTLY") < ids.index("TIME_UP")
    assert lines[24]["events"] == [{"kind": "DROP", "t_ms": 2400, "p": 0.9}]
    assert lines[15]["tip"] is None and lines[16]["tip"]["score"] == 0.9
    r = s.result(
        started_at="2026-12-19T10:00:00.000+03:00",
        app_version="0.1.0",
        git_commit="abc1234-dirty",
        models={"tip_detector": "scripted:drop_left"},
    )
    assert schema_errors("session_result", r) == []
    assert r["eye"] == "left" and r["drop_count"] == 1
    assert r["entered_eye"] == {"p": 0.9, "decision": "yes"}
    assert r["tip_contact"] is False  # an event detector ran, no TIP_CONTACT
    assert "git_commit" not in r  # the schema has no -dirty form


def test_extra_events_stand_in_for_the_detector():
    # Live mode before the real model: a key press adds a DROP.
    n = 25
    s = session(scenario(drop_at=-1, n=n))
    outs = [
        s.process(f, [Event("DROP", f.t_ms, None)] if f.idx == 20 else ())
        for f in frames(n)
    ]
    assert outs[20].step.state.value == "DROP"
    assert outs[20].events == (Event("DROP", 2000, None),)


def test_without_models_the_session_waits_in_setup():
    s = session()
    outs = [s.process(f) for f in frames(40)]
    assert outs[-1].step.state.value == "SETUP"
    assert "BOTTLE_NOT_VISIBLE" in outs[-1].step.conditions
    r = s.result(
        started_at="2026-12-19T10:00:00.000+03:00",
        app_version="0.1.0",
        git_commit="abc1234",
        models={},
    )
    assert r["tip_contact"] is None and r["git_commit"] == "abc1234"


def test_unknown_mirroring_keeps_the_eye_unknown():
    n = 60
    s = session(scenario(drop_at=20, n=n), mirrored=None)
    for f in frames(n):
        s.process(f)
    assert s.machine.result().eye == "unknown"


def test_log_audio():
    said = []
    LogAudio(said.append).play("TIME_UP")
    assert said == ["ALERT TIME_UP"]


def test_scripted_models_lookup():
    sc = scenario(drop_at=3, n=5, tip_from=2)
    sc["frames"][4]["p_drop"] = 0.25
    fake = ScriptedModels(sc)
    assert fake.detect(Frame(1, 100, IMG)) == []
    (box,) = fake.detect(Frame(2, 200, IMG))
    assert (box.x1, box.cls) == (LEFT_EYE[0], "tip")
    assert fake.p_drop(Frame(4, 400, IMG), box) == pytest.approx(0.25)
    assert fake.p_drop(Frame(3, 300, IMG), box) is None
