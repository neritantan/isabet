"""Run report (analysis/run_report.py, tools/run_report.py) on synthetic runs:
frames.jsonl lines are made from the synthetic scenarios in
shared/fixtures/scenarios, never from real recordings."""

import importlib.util
import json
from pathlib import Path

import pytest
from isabet.analysis.run_report import analyse, markdown, read_run
from isabet.contracts import Event
from isabet.guidance.alerts import AlertManager, alert_specs
from isabet.guidance.rules import GuidanceRules, merge_overrides
from isabet.guidance.scenario import measures_from, tip_from
from isabet.guidance.state import GuidanceMachine
from isabet.paths import SHARED, load_alerts, load_rules

RULES = load_rules()
ALERTS = load_alerts()
FOLDER = SHARED / "fixtures" / "scenarios"
TOOL = Path(__file__).resolve().parents[2] / "tools" / "run_report.py"


def scenario(name):
    return json.loads((FOLDER / f"{name}.json").read_text())


def log_of(sc):
    """(frames.jsonl lines, run.json, result.json) of a run of the scenario."""
    rules = merge_overrides(RULES, sc.get("rules_overrides"))
    durations = {a["id"]: sc["sound_ms"] for a in ALERTS}
    manager = AlertManager(
        alert_specs(ALERTS, rules),
        durations,
        preempt_min_priority=rules["alerts"]["preempt_min_priority"],
    )
    machine = GuidanceMachine(
        GuidanceRules.from_rules(rules),
        second_drug_enabled=bool(sc.get("second_drug_enabled", False)),
        mirrored=sc.get("mirrored", False),
        events_available=True,
    )
    lines = []
    for f in sc["frames"]:
        events = [Event(e["kind"], e["t_ms"], e.get("p")) for e in f.get("events", [])]
        step = machine.step(measures_from(f), tip_from(f), f.get("p_drop"), events)
        started = manager.update(step.t_ms, step.conditions, step.cues)
        lines.append(
            {
                **f,
                "events": [{"kind": e.kind, "t_ms": e.t_ms, "p": e.p} for e in events],
                "state": step.state.value,
                "alerts": [started.id] if started else [],
            }
        )
    run = {
        "rules_version": RULES["rules_version"],
        "rules_override": {"path": "x.json", "values": sc.get("rules_overrides", {})},
        "video": {"mirrored": sc.get("mirrored", False)},
    }
    result = {
        **machine.result().fields(),
        "second_drug_enabled": bool(sc.get("second_drug_enabled", False)),
    }
    return lines, run, result


def report(name, **kw):
    sc = scenario(name)
    lines, run, result = log_of(sc)
    durations = {a["id"]: sc["sound_ms"] for a in ALERTS}
    return analyse(lines, run, result, durations_ms=durations, **kw), sc


def test_timeline_alerts_and_rerun_match_the_scenario():
    r, sc = report("drop_yes_left")
    exp = sc["expected"]
    assert [(s, t) for s, t, _ in r.timeline] == [
        (x["state"], x["t_ms"]) for x in exp["states"]
    ]
    # each state lasts until the next starts
    assert r.timeline[0][2] == exp["states"][1]["t_ms"] - exp["states"][0]["t_ms"]
    assert r.alerts == [(a["t_ms"], a["id"]) for a in exp["alerts"]]
    assert r.state_mismatches == 0 and r.unmatched == [] and r.restarts == 0


def test_latency_free_channel_and_cues():
    r, _ = report("drop_yes_left")
    by_id = {x.id: x for x in r.latencies}
    # BOTTLE_NOT_VISIBLE holds from 1200 ms (the head in the drop posture) and
    # plays at 1500 ms: its min_persist_ms, nothing more.
    bottle = by_id["BOTTLE_NOT_VISIBLE"]
    assert bottle.ms == RULES["alerts"]["default_min_persist_ms"] and not bottle.busy
    assert by_id["CLOSE_EYE_GENTLY"].cue and by_id["CLOSE_EYE_GENTLY"].ms == 0
    assert by_id["TIME_UP"].ms == 0
    assert r.target_ms == RULES["alerts"]["max_latency_ms"]


def test_latency_busy_channel_is_kept_apart():
    # WAIT_SECOND_DRUG is cued while TIME_UP plays, SECOND_DRUG_READY while
    # WAIT_SECOND_DRUG plays: both wait for the sound before them.
    r, _ = report("drop_yes_second_drug")
    busy = {x.id: x for x in r.latencies if x.busy}
    assert set(busy) == {"WAIT_SECOND_DRUG", "SECOND_DRUG_READY"}
    assert all(
        x.cue and x.ms > RULES["alerts"]["max_latency_ms"] for x in busy.values()
    )
    text = markdown(r)
    assert "Channel busy (waited for another sound): median" in text
    # Waiting for a sound does not count against the target.
    assert "**not met**" not in text


def test_over_target_is_flagged():
    rules = merge_overrides(RULES, scenario("drop_yes_left")["rules_overrides"])
    rules["alerts"]["max_latency_ms"] = 100
    r, _ = report("drop_yes_left", rules=rules)
    text = markdown(r)
    assert "**not met**" in text and "over target: BOTTLE_NOT_VISIBLE" in text


def test_tip_to_eye_distance_at_the_aiming_alerts():
    r, _ = report("tip_aside_below_not_too_close")
    by_id = {x.id: x for x in r.tip_moments}
    far = by_id["TIP_NOT_OVER_EYE"]
    assert far.dx_mm == pytest.approx(90, abs=1) and far.gap_mm == pytest.approx(
        -60, abs=1
    )
    assert far.dist_mm == pytest.approx(108.2, abs=1)
    assert by_id["TIP_TOO_CLOSE"].dist_mm == pytest.approx(5, abs=0.5)


def test_detection_rates():
    r, sc = report("drop_yes_left")
    assert r.face_frames == r.frames == len(sc["frames"])
    assert r.aiming_frames > 0 and r.aiming_tip_frames == r.aiming_frames
    text = markdown(r)
    assert "Face found: 100%" in text and "Tip found while AIMING: 100%" in text


def test_calibration_baselines():
    r, _ = report("squint_baseline_squeeze")
    assert r.calibration_verified is True
    assert r.pitch_baseline == pytest.approx(RULES["calibration"]["straight_pitch_deg"])
    assert r.squint_p90 == (pytest.approx(0.45), pytest.approx(0.45))
    r, _ = report("calibration_timeout_unverified")
    assert r.calibration_verified is False


def test_restart_starts_a_new_session():
    sc = scenario("drop_yes_left")
    lines, run, result = log_of(sc)
    end = lines[-1]["t_ms"]
    again = [
        {**x, "t_ms": x["t_ms"] + end + 100, "i": x["i"] + len(lines)} for x in lines
    ]
    for x in again:
        x["events"] = [{**e, "t_ms": e["t_ms"] + end + 100} for e in x["events"]]
    durations = {a["id"]: sc["sound_ms"] for a in ALERTS}
    r = analyse(lines + again, run, result, durations_ms=durations)
    assert r.restarts == 1 and r.state_mismatches == 0
    assert len(r.alerts) == 2 * len(sc["expected"]["alerts"])


def test_a_state_that_does_not_match_is_reported():
    sc = scenario("drop_yes_left")
    lines, run, result = log_of(sc)
    lines[-1]["state"] = "AIMING"
    durations = {a["id"]: sc["sound_ms"] for a in ALERTS}
    r = analyse(lines, run, result, durations_ms=durations)
    assert r.state_mismatches == 1
    assert "differs from the log on 1 frame(s)" in markdown(r)


def test_stop_and_videos():
    sc = scenario("drop_yes_left")
    lines, run, result = log_of(sc)
    run["stop"] = {"reason": "camera_ended", "detail": None}
    run["videos"] = [
        {"file": "raw.mp4", "frames": 70, "dropped": 2, "error": None},
        {"file": "annotated.mp4", "frames": 72, "dropped": 0, "error": None},
    ]
    durations = {a["id"]: sc["sound_ms"] for a in ALERTS}
    text = markdown(analyse(lines, run, result, durations_ms=durations))
    assert "- Stopped: camera_ended" in text
    assert "- raw.mp4: 70 frames, dropped 2" in text
    assert "Stopped: - (file run" in markdown(
        analyse(lines, {**run, "stop": None}, result, durations_ms=durations)
    )


def test_alert_texts_in_the_report():
    r, _ = report("drop_yes_left")
    assert "| CLOSE_EYE_GENTLY | Gözünü yavaşça kapat." in markdown(r)


def _tool():
    spec = importlib.util.spec_from_file_location("run_report_tool", TOOL)
    mod = importlib.util.module_from_spec(spec)
    spec.loader.exec_module(mod)
    return mod


def test_tool_prints_and_writes_report_md(tmp_path, capsys):
    lines, run, result = log_of(scenario("drop_yes_left"))
    d = tmp_path / "live_x"
    d.mkdir()
    (d / "frames.jsonl").write_text("".join(json.dumps(x) + "\n" for x in lines))
    (d / "run.json").write_text(json.dumps(run))
    (d / "result.json").write_text(json.dumps(result))
    assert read_run(d)[0] == lines
    assert _tool().main([str(d)]) == 0
    printed = capsys.readouterr().out
    assert printed.startswith("# Run report: live_x")
    assert (d / "report.md").read_text() == printed


def test_tool_without_a_run(tmp_path, capsys):
    assert _tool().main([str(tmp_path)]) == 1
    assert "no frames.jsonl" in capsys.readouterr().err


def test_a_repeat_counts_from_the_end_of_its_cooldown():
    # LOOK_STRAIGHT holds the whole time: it plays at 300 ms and again when its
    # cooldown ends, 4000 ms later; that repeat is not a 4 s latency.
    r, _ = report("calibration_timeout_unverified")
    looks = [x for x in r.latencies if x.id == "LOOK_STRAIGHT"]
    assert [x.repeat for x in looks] == [False, True]
    assert looks[0].ms == RULES["alerts"]["default_min_persist_ms"]
    assert looks[1].ms == 0
    assert "Repeats after the cooldown (counted from its end): 1" in markdown(r)
