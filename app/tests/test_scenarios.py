"""Scenario files (shared/fixtures/scenarios): valid, up to date, and the
runner gives exactly the golden `expected`. Plus a few checks per scenario
written by hand, so a wrong golden output does not pass unnoticed."""

import importlib.util
import json
from pathlib import Path

import pytest
from isabet.guidance.scenario import run_scenario
from isabet.paths import SHARED, load_rules

FOLDER = SHARED / "fixtures" / "scenarios"
FILES = sorted(FOLDER.glob("*.json"))
TOOL = Path(__file__).resolve().parents[2] / "tools" / "make_scenarios.py"


def load(path):
    return json.loads(path.read_text(encoding="utf-8"))


def ids(out):
    return [a["id"] for a in out["alerts"]]


def first(out, state):
    return next(s["t_ms"] for s in out["states"] if s["state"] == state)


def test_there_are_scenarios():
    assert len(FILES) >= 13


@pytest.mark.parametrize("path", FILES, ids=lambda p: p.stem)
def test_scenario_is_valid(path, schema_errors):
    sc = load(path)
    assert schema_errors("scenario", sc) == []
    assert sc["name"] == path.stem


@pytest.mark.parametrize("path", FILES, ids=lambda p: p.stem)
def test_scenario_gives_its_expected_output(path):
    sc = load(path)
    assert run_scenario(sc) == sc["expected"]


def test_files_are_up_to_date():
    spec = importlib.util.spec_from_file_location("make_scenarios", TOOL)
    mod = importlib.util.module_from_spec(spec)
    spec.loader.exec_module(mod)
    assert mod.main(["--check"]) == 0, "run tools/make_scenarios.py and review"


# ---- hand-written checks on the golden outputs ----


def out(name):
    return load(FOLDER / f"{name}.json")["expected"]


def test_drop_yes_left():
    o = out("drop_yes_left")
    assert ids(o) == ["BOTTLE_NOT_VISIBLE", "CLOSE_EYE_GENTLY", "TIME_UP"]
    assert [s["state"] for s in o["states"]] == [
        "CALIBRATION",
        "SETUP",
        "AIMING",
        "DROP",
        "EYE_CLOSED",
        "RESULT",
    ]
    r = o["result"]
    assert r["eye"] == "left" and r["entered_eye"] == {"p": 0.9, "decision": "yes"}
    assert r["drop_count"] == 1 and r["tip_contact"] is False
    assert r["eye_closed_s"] > 0
    # TIME_UP comes timers_s.close_eye (2 s in the scenario) after EYE_CLOSED.
    t = {a["id"]: a["t_ms"] for a in o["alerts"]}
    assert t["TIME_UP"] - first(o, "EYE_CLOSED") == 2000


def test_second_drug_only_after_yes():
    yes = out("drop_yes_second_drug")
    assert ids(yes)[-2:] == ["WAIT_SECOND_DRUG", "SECOND_DRUG_READY"]
    for name in ("drop_unsure_second_drug_on", "drop_unknown_p_unsure"):
        o = out(name)
        assert o["result"]["entered_eye"]["decision"] == "unsure"
        assert "SECOND_DRUG_WAIT" not in [s["state"] for s in o["states"]]
        assert not {"WAIT_SECOND_DRUG", "SECOND_DRUG_READY"} & set(ids(o))


def test_cues_wait_for_the_sound_and_are_not_dropped():
    sc = load(FOLDER / "drop_yes_second_drug.json")
    t = {a["id"]: a["t_ms"] for a in sc["expected"]["alerts"]}
    # WAIT_SECOND_DRUG is cued on entering SECOND_DRUG_WAIT, while TIME_UP plays.
    assert first(sc["expected"], "SECOND_DRUG_WAIT") < t["TIME_UP"] + sc["sound_ms"]
    assert t["WAIT_SECOND_DRUG"] == t["TIME_UP"] + sc["sound_ms"]


def test_p_drop_frames_and_unknown_p():
    assert out("p_drop_frames_yes")["result"]["entered_eye"] == {
        "p": 0.8,
        "decision": "yes",
    }
    assert out("drop_unknown_p_unsure")["result"]["entered_eye"] == {
        "p": None,
        "decision": "unsure",
    }


def test_calibration_refused_then_upright():
    sc = load(FOLDER / "calibration_refused_then_upright.json")
    o = sc["expected"]
    assert ids(o)[0] == "LOOK_STRAIGHT"
    straight = load_rules()["calibration"]["straight_pitch_deg"]
    tilted = [f["t_ms"] for f in sc["frames"] if f["pitch_deg"] == straight + 30]
    # No baseline while tilted: SETUP comes a full calibration after upright.
    assert first(o, "SETUP") >= max(tilted) + 1000
    assert "LOOK_STRAIGHT" not in ids(o)[1:]


def test_urgent_alert_interrupts():
    sc = load(FOLDER / "tip_too_close_interrupts.json")
    t = {a["id"]: a["t_ms"] for a in sc["expected"]["alerts"]}
    assert t["TIP_TOO_CLOSE"] < t["BOTTLE_NOT_VISIBLE"] + sc["sound_ms"]


def test_unknown_mirroring_face_loss_and_tip_contact():
    assert out("mirrored_unknown")["result"]["eye"] == "unknown"
    lost = out("face_lost_while_eye_closed")
    assert lost["result"]["eye_closed_s"] is None
    assert "TIME_UP" in ids(lost)  # the timer did not stop
    assert out("tip_contact")["result"]["tip_contact"] is True


def test_sound_ms_fixes_the_times():
    # With 3 s sounds each cue waits for the sound before it to end (this file
    # runs 3 s past TIME_UP, long enough to see it).
    sc = load(FOLDER / "drop_yes_second_drug.json")
    sc["sound_ms"] = 3000
    t = {a["id"]: a["t_ms"] for a in run_scenario(sc)["alerts"]}
    assert t["CLOSE_EYE_GENTLY"] == t["BOTTLE_NOT_VISIBLE"] + 3000
    assert t["TIME_UP"] == t["CLOSE_EYE_GENTLY"] + 3000


def test_calibration_timeout_unverified():
    sc = load(FOLDER / "calibration_timeout_unverified.json")
    o = sc["expected"]
    timeout = sc["rules_overrides"]["calibration"]["timeout_s"] * 1000
    assert first(o, "SETUP") == timeout
    looks = [a["t_ms"] for a in o["alerts"] if a["id"] == "LOOK_STRAIGHT"]
    assert len(looks) >= 2 and max(looks) < timeout
    assert o["result"]["calibration_verified"] is False
    assert "TILT_HEAD_BACK" not in ids(o)
    for name in ("drop_yes_left", "calibration_refused_then_upright"):
        assert out(name)["result"]["calibration_verified"] is True


def test_tip_aside_below_not_too_close():
    sc = load(FOLDER / "tip_aside_below_not_too_close.json")
    got = ids(sc["expected"])
    near = next(
        f["t_ms"] for f in sc["frames"] if (f.get("tip") or {}).get("x") == 500.0
    )
    t = {a["id"]: a["t_ms"] for a in sc["expected"]["alerts"]}
    assert t["TIP_NOT_OVER_EYE"] < near  # aside and below: not over the eye
    assert t["TIP_TOO_CLOSE"] >= near  # only once just below the eye
    assert got.count("TIP_TOO_CLOSE") == 1


def test_squint_baseline_squeeze():
    sc = load(FOLDER / "squint_baseline_squeeze.json")
    o = sc["expected"]
    squeeze = [a["t_ms"] for a in o["alerts"] if a["id"] == "DONT_SQUEEZE_EYE"]
    assert squeeze
    first_high = next(f["t_ms"] for f in sc["frames"] if f.get("squint_score_l") == 0.7)
    assert min(squeeze) >= first_high  # 0.55 alone never raised it


def test_squint_high_baseline_capped():
    sc = load(FOLDER / "squint_high_baseline_capped.json")
    o = sc["expected"]
    squeeze = [a["t_ms"] for a in o["alerts"] if a["id"] == "DONT_SQUEEZE_EYE"]
    first_high = next(
        f["t_ms"] for f in sc["frames"] if f.get("squint_score_l") == 0.95
    )
    assert squeeze and min(squeeze) >= first_high  # 0.88 stays under the cap
