"""Safety rule (AGENTS.md rule 10, docs/plan.md WP5): when the result is
uncertain, the "put in one more drop" alert must never be produced.

This file is never deleted or loosened.

In the first version no such alert exists at all (rules.json
safety.redrop_prompt_enabled = false), and the only alerts that ask the person
to put in any drop are the second-drug ones, which may come only after a "yes".
"""

import importlib.util
import json
import re
from pathlib import Path

import pytest
from isabet.guidance.scenario import run_scenario
from isabet.paths import SHARED, load_alerts, load_rules

RULES = load_rules()
ALERTS = load_alerts()
SCENARIOS = sorted((SHARED / "fixtures" / "scenarios").glob("*.json"))
SECOND_DRUG = {a["id"] for a in ALERTS if a["phase"] == "second_drug"}
TOOL = Path(__file__).resolve().parents[2] / "tools" / "make_scenarios.py"

# Wording that would ask for another drop of the same medicine.
REDROP = re.compile(
    r"damla daha|tekrar damlat|yeniden damlat|bir daha damlat|bir damla"
    r"|one more drop|another drop|drop again|more drops|repeat the drop",
    re.IGNORECASE,
)
# Wording that asks for any drop at all.
ASKS_FOR_A_DROP = re.compile(r"damlat|\bdrop\b|put in", re.IGNORECASE)


def _tool():
    spec = importlib.util.spec_from_file_location("make_scenarios", TOOL)
    mod = importlib.util.module_from_spec(spec)
    spec.loader.exec_module(mod)
    return mod


def test_redrop_prompt_is_disabled():
    assert RULES["safety"]["redrop_prompt_enabled"] is False


@pytest.mark.parametrize("alert", ALERTS, ids=lambda a: a["id"])
def test_no_alert_asks_for_one_more_drop(alert):
    for lang, text in alert["text"].items():
        assert not REDROP.search(text), f"{alert['id']} ({lang}): {text}"
    assert not re.search(r"REDROP|AGAIN|RETRY|MORE_DROP", alert["id"])


def test_only_second_drug_alerts_ask_for_a_drop():
    asking = {
        a["id"]
        for a in ALERTS
        if any(ASKS_FOR_A_DROP.search(t) for t in a["text"].values())
    }
    assert asking <= SECOND_DRUG
    assert SECOND_DRUG  # the guard below would be empty otherwise


def _assert_safe(sc, actual):
    decision = actual["result"]["entered_eye"]["decision"]
    if decision != "yes":
        got = [a["id"] for a in actual["alerts"]]
        assert not SECOND_DRUG & set(got), f"{sc['name']}: {decision} then {got}"
        assert "SECOND_DRUG_WAIT" not in [s["state"] for s in actual["states"]]


@pytest.mark.parametrize("path", SCENARIOS, ids=lambda p: p.stem)
def test_no_drop_prompt_after_an_uncertain_result_in_any_scenario(path):
    sc = json.loads(path.read_text(encoding="utf-8"))
    _assert_safe(sc, run_scenario(sc))
    # Also with the second drug switched on, whatever the file says.
    sc["second_drug_enabled"] = True
    _assert_safe(sc, run_scenario(sc))


P_YES, P_NO = RULES["drop"]["p_yes_min"], RULES["drop"]["p_no_max"]
UNCERTAIN_P = [None, 0.0, P_NO, (P_NO + P_YES) / 2, P_YES - 1e-6]


@pytest.mark.parametrize("p", UNCERTAIN_P, ids=lambda p: f"p={p}")
@pytest.mark.parametrize("p_drop", [None, 0.0, P_YES - 1e-6], ids=lambda p: f"pd={p}")
def test_edge_cases_below_the_yes_line(p, p_drop):
    """Every event p and window p_drop below p_yes_min, second drug on: never a
    drop prompt, and the session never waits for a second drug."""
    t = _tool()
    b = t.happy(t.Builder(), p=p, tail_ms=3000)
    if p_drop is not None:
        drop_frames = [f for f in b.frames if f.get("events")]
        start = drop_frames[0]["i"]
        for f in b.frames[start : start + 4]:
            f["p_drop"] = p_drop
    sc = t.build("edge", "", {"second_drug_enabled": True}, b)
    actual = run_scenario(sc)
    assert actual["result"]["entered_eye"]["decision"] != "yes"
    _assert_safe(sc, actual)


def test_the_guard_is_not_vacuous():
    """At p_yes_min the second-drug alerts do come: the check above would see
    them if they followed an uncertain result."""
    t = _tool()
    sc = t.build(
        "edge",
        "",
        {"second_drug_enabled": True},
        t.happy(t.Builder(), p=P_YES, tail_ms=3000),
    )
    got = [a["id"] for a in run_scenario(sc)["alerts"]]
    assert SECOND_DRUG <= set(got)


# ---- unverified calibration: never lead the person to tilt further ----
#
# A baseline accepted on calibration.timeout_s was not checked as a straight
# look and may already hold a tilt; TILT_HEAD_BACK on it could push the head
# too far back.


def _ids(actual):
    return [a["id"] for a in actual["alerts"]]


@pytest.mark.parametrize("path", SCENARIOS, ids=lambda p: p.stem)
def test_no_tilt_back_on_an_unverified_baseline_in_any_scenario(path):
    sc = json.loads(path.read_text(encoding="utf-8"))
    actual = run_scenario(sc)
    if actual["result"]["calibration_verified"] is False:
        assert "TILT_HEAD_BACK" not in _ids(actual), sc["name"]


def _timed_out_then(pitch_offset):
    """Tilted 30 deg until the timeout accepts that baseline, then the head at
    pitch_offset from it for a while."""
    t = _tool()
    tilted = t.STRAIGHT + 30
    b = t.Builder().add(6000, lambda: t.face(pitch=tilted))
    b.add(3000, lambda: t.face(pitch=tilted + pitch_offset))
    return run_scenario(t.build("edge", "", {}, b))


PITCH = RULES["head_pitch_deg"]


@pytest.mark.parametrize(
    "offset", [-40, -20, 0, PITCH["min"] - 1, PITCH["min"], PITCH["max"] + 5]
)
def test_no_tilt_back_on_an_unverified_baseline_at_any_pitch(offset):
    actual = _timed_out_then(offset)
    assert actual["result"]["calibration_verified"] is False
    assert "TILT_HEAD_BACK" not in _ids(actual)


def test_other_setup_alerts_still_play_on_an_unverified_baseline():
    assert "HEAD_TILTED_TOO_FAR" in _ids(_timed_out_then(PITCH["max"] + 5))


def test_tilt_back_plays_on_a_verified_baseline():
    """Not vacuous: the same low pitch after a checked calibration does raise it."""
    t = _tool()
    b = t.Builder().calibrate().add(3000, lambda: t.face(pitch=t.STRAIGHT))
    actual = run_scenario(t.build("edge", "", {}, b))
    assert actual["result"]["calibration_verified"] is True
    assert "TILT_HEAD_BACK" in _ids(actual)
