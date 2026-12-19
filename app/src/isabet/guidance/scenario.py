"""Scenario runner: a scenario's frames through the state machine and the
alert manager (shared/contracts/scenario.schema.json, contracts README
"Scenarios").

The measures, tip, p_drop and events all come from the scenario; nothing is
measured. The output has the shape of the scenario's `expected`: the alerts
that start (`t_ms`, `id`), the state on the first frame and at every change,
and the guidance part of result.json. Kotlin's runner gives the same output
for the same file.
"""

from __future__ import annotations

from collections.abc import Mapping, Sequence
from pathlib import Path

from isabet.contracts import Box, FrameMeasures, Point
from isabet.events.scripted import ScriptedEventDetector
from isabet.guidance.alerts import AlertManager, alert_specs, audio_durations_ms
from isabet.guidance.rules import GuidanceRules, merge_overrides
from isabet.guidance.state import GuidanceMachine
from isabet.paths import SHARED, load_alerts, load_rules

_MEASURES = (
    "ear_l",
    "ear_r",
    "blink",
    "pitch_deg",
    "yaw_deg",
    "roll_deg",
    "iris_px",
    "mm_per_px",
    "dist_mm",
    "blink_score_l",
    "blink_score_r",
    "squint_score_l",
    "squint_score_r",
    "face_luma",
    "face_width_px",
)
RESULT_FIELDS = (
    "eye",
    "entered_eye",
    "tip_contact",
    "drop_count",
    "eye_closed_s",
    "calibration_verified",
)


def measures_from(f: Mapping) -> FrameMeasures:
    """FrameMeasures from a scenario frame; an absent field is null."""
    face = bool(f["face"])
    point = {
        k: Point(float(f[k]["x"]), float(f[k]["y"])) if face and f.get(k) else None
        for k in ("eye_l", "eye_r")
    }
    return FrameMeasures(
        t_ms=int(f["t_ms"]),
        i=int(f["i"]),
        face=face,
        **{k: f.get(k) if face else None for k in _MEASURES},
        **point,
    )


def tip_from(f: Mapping) -> Box | None:
    t = f.get("tip")
    if t is None:
        return None
    x, y = float(t["x"]), float(t["y"])
    return Box(x, y, x, y, float(t["score"]), "tip")


def run_scenario(
    scenario: Mapping,
    *,
    rules: Mapping | None = None,
    alerts: Sequence[Mapping] | None = None,
    audio_folder: Path | None = None,
) -> dict:
    """The scenario's actual output, in the shape of `expected`."""
    rules = merge_overrides(
        rules if rules is not None else load_rules(), scenario.get("rules_overrides")
    )
    alerts = alerts if alerts is not None else load_alerts()
    if "sound_ms" in scenario:
        durations = {a["id"]: int(scenario["sound_ms"]) for a in alerts}
    else:
        folder = audio_folder or SHARED / "audio" / rules["language"]
        durations = audio_durations_ms(alerts, folder)
    manager = AlertManager(
        alert_specs(alerts, rules),
        durations,
        preempt_min_priority=rules["alerts"]["preempt_min_priority"],
    )
    machine = GuidanceMachine(
        GuidanceRules.from_rules(rules),
        second_drug_enabled=bool(scenario.get("second_drug_enabled", False)),
        mirrored=scenario.get("mirrored", False),
        events_available=True,
    )
    events = ScriptedEventDetector.from_scenario(scenario)
    started, states = [], []
    for f in scenario["frames"]:
        m = measures_from(f)
        tip = tip_from(f)
        p_drop = f.get("p_drop")
        step = machine.step(m, tip, p_drop, events.update(m, tip, p_drop))
        if not states or states[-1]["state"] != step.state.value:
            states.append({"t_ms": step.t_ms, "state": step.state.value})
        s = manager.update(step.t_ms, step.conditions, step.cues)
        if s is not None:
            started.append({"t_ms": s.t_ms, "id": s.id})
    result = machine.result().fields()
    return {
        "alerts": started,
        "states": states,
        "result": {k: result[k] for k in RESULT_FIELDS},
    }
