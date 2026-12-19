"""Run report: a short summary of one `isabet run` folder (file or live mode).

Reads frames.jsonl, run.json and result.json. frames.jsonl logs the state and
the sounds that start, not the alert conditions, so the state machine is run
again on the logged measures, tip, p_drop and events with the run's rules
(rules.json + run.json rules_override). It is deterministic, so this gives the
same states as the run; the report counts any frame where it does not.

Latency of an alert = its sound start - the start of its condition (the first
frame of the unbroken run of frames where the condition holds) or, for a cue,
the frame that cued it. It includes the condition's min_persist_ms. A repeat
of an alert whose condition still holds counts from the end of its cooldown. "Channel
busy": another sound was still playing when the alert became due (condition
start + min_persist_ms, or the cue); those wait by design, so they are kept
apart from the free-channel latencies, which are held to alerts.max_latency_ms.
"""

from __future__ import annotations

import json
import math
from collections import defaultdict
from dataclasses import dataclass, field
from pathlib import Path
from statistics import median

from isabet.contracts import Event, Point
from isabet.guidance.alerts import alert_specs, audio_durations_ms
from isabet.guidance.rules import GuidanceRules, merge_overrides
from isabet.guidance.scenario import measures_from, tip_from
from isabet.guidance.state import GuidanceMachine
from isabet.measures.aim import tip_distance_mm, tip_offsets_mm
from isabet.paths import SHARED, load_alerts, load_rules

TIP_ALERTS = ("TIP_TOO_CLOSE", "TIP_NOT_OVER_EYE")


def read_run(run_dir: Path) -> tuple[list[dict], dict, dict]:
    lines = [
        json.loads(t)
        for t in (run_dir / "frames.jsonl").read_text(encoding="utf-8").splitlines()
        if t.strip()
    ]
    run = _json_or_empty(run_dir / "run.json")
    result = _json_or_empty(run_dir / "result.json")
    return lines, run, result


def _json_or_empty(path: Path) -> dict:
    return json.loads(path.read_text(encoding="utf-8")) if path.is_file() else {}


def run_rules(run: dict, base: dict | None = None) -> dict:
    base = base if base is not None else load_rules()
    override = (run.get("rules_override") or {}).get("values")
    return merge_overrides(base, override)


@dataclass
class Latency:
    t_ms: int
    id: str
    ms: int
    busy: bool
    cue: bool
    repeat: bool = False  # the same condition again, after its cooldown


@dataclass
class TipMoment:
    t_ms: int
    id: str
    dx_mm: float | None
    gap_mm: float | None
    dist_mm: float | None


@dataclass
class Report:
    frames: int
    t0: int
    t_end: int
    timeline: list[tuple[str, int, int]]  # (state, start t_ms, duration ms)
    alerts: list[tuple[int, str]]
    latencies: list[Latency]
    unmatched: list[tuple[int, str]]  # starts the re-run cannot explain
    target_ms: int
    face_frames: int
    aiming_frames: int
    aiming_tip_frames: int
    calibration_verified: bool | None
    pitch_baseline: float | None
    squint_p90: tuple[float | None, float | None]
    tip_moments: list[TipMoment]
    state_mismatches: int
    restarts: int
    stop: dict | None
    videos: list[dict]
    rules_version: str | None
    rules_override: dict | None
    texts: dict[str, str] = field(default_factory=dict)


def _events(line: dict) -> list[Event]:
    return [
        Event(e["kind"], int(e["t_ms"]), e.get("p")) for e in line.get("events") or []
    ]


def _nearest(m, tip) -> tuple | None:
    if tip is None or not m.face:
        return None
    eyes = [e for e in (m.eye_l, m.eye_r) if e is not None]
    if not eyes:
        return None
    cx, cy = (tip.x1 + tip.x2) / 2, (tip.y1 + tip.y2) / 2
    return min(eyes, key=lambda e: math.hypot(cx - e.x, cy - e.y))


def analyse(
    lines: list[dict],
    run: dict,
    result: dict,
    *,
    rules: dict | None = None,
    alerts: list[dict] | None = None,
    durations_ms: dict[str, int] | None = None,
) -> Report:
    rules = rules if rules is not None else run_rules(run)
    alerts = alerts if alerts is not None else load_alerts()
    if durations_ms is None:
        durations_ms = audio_durations_ms(alerts, SHARED / "audio" / rules["language"])
    specs = alert_specs(alerts, rules)
    lang = rules["language"]
    g_rules = GuidanceRules.from_rules(rules)
    mirrored = (run.get("video") or {}).get("mirrored", False)
    second = bool(result.get("second_drug_enabled", False))

    def new_machine() -> GuidanceMachine:
        return GuidanceMachine(
            g_rules,
            second_drug_enabled=second,
            mirrored=mirrored,
            events_available=True,
        )

    machine = new_machine()
    restarts = mismatches = 0
    prev_logged = None
    cond_since: dict[str, int] = {}  # condition id -> start of its current run
    pending_cues: dict[str, list[int]] = defaultdict(list)
    starts: list[tuple[int, str]] = []
    last_start: dict[str, int] = {}
    latencies: list[Latency] = []
    unmatched: list[tuple[int, str]] = []
    tip_moments: list[TipMoment] = []
    timeline: list[list] = []
    face = aiming = aiming_tip = 0
    baseline = None
    for line in lines:
        logged = line.get("state")
        if logged == "CALIBRATION" and prev_logged not in (None, "CALIBRATION"):
            machine = new_machine()  # live "r": a new session
            restarts += 1
            cond_since.clear()
            last_start.clear()
        prev_logged = logged
        m = measures_from(line)
        tip = tip_from(line)
        step = machine.step(m, tip, line.get("p_drop"), _events(line))
        if machine.baseline is not None:
            baseline = machine.baseline
        if logged is not None and step.state.value != logged:
            mismatches += 1
        t = step.t_ms
        for c in list(cond_since):
            if c not in step.conditions:
                del cond_since[c]
        for c in step.conditions:
            cond_since.setdefault(c, t)
        for c in step.cues:
            pending_cues[c].append(t)
        face += int(m.face)
        if logged == "AIMING":
            aiming += 1
            aiming_tip += int(line.get("tip") is not None)
        if not timeline or timeline[-1][0] != logged:
            timeline.append([logged, t, t])
        timeline[-1][2] = t
        for alert_id in line.get("alerts") or []:
            if pending_cues.get(alert_id):
                since, cue = pending_cues[alert_id].pop(0), True
                due = since
            elif alert_id in cond_since:
                since, cue = cond_since[alert_id], False
                due = since + specs[alert_id].min_persist_ms
                last = last_start.get(alert_id)
                if last is not None and last >= since:
                    # A repeat while the condition still holds: it was due when
                    # the cooldown ended, not when the condition started.
                    since = due = last + specs[alert_id].cooldown_ms
            else:
                unmatched.append((t, alert_id))
                starts.append((t, alert_id))
                continue
            busy = bool(starts) and due < starts[-1][0] + durations_ms.get(
                starts[-1][1], 0
            )
            repeat = not cue and last_start.get(alert_id, -1) >= cond_since[alert_id]
            latencies.append(Latency(t, alert_id, t - since, busy, cue, repeat))
            starts.append((t, alert_id))
            last_start[alert_id] = t
            if alert_id in TIP_ALERTS:
                eye = _nearest(m, tip)
                scale = machine.guidance_mm_per_px(m)
                if eye is None or scale is None:
                    tip_moments.append(TipMoment(t, alert_id, None, None, None))
                else:
                    centre = Point((tip.x1 + tip.x2) / 2, (tip.y1 + tip.y2) / 2)
                    dx, gap = tip_offsets_mm(centre, eye, scale)
                    tip_moments.append(
                        TipMoment(t, alert_id, dx, gap, tip_distance_mm(dx, gap))
                    )
    if timeline:
        # each state lasts until the next one starts (the last to its last frame)
        for k in range(len(timeline) - 1):
            timeline[k][2] = timeline[k + 1][1]
    t0 = lines[0]["t_ms"] if lines else 0
    t_end = lines[-1]["t_ms"] if lines else 0
    return Report(
        frames=len(lines),
        t0=t0,
        t_end=t_end,
        timeline=[(s, a, b - a) for s, a, b in timeline],
        alerts=starts,
        latencies=latencies,
        unmatched=unmatched,
        target_ms=rules["alerts"]["max_latency_ms"],
        face_frames=face,
        aiming_frames=aiming,
        aiming_tip_frames=aiming_tip,
        calibration_verified=result.get("calibration_verified"),
        pitch_baseline=baseline.pitch_deg if baseline else None,
        squint_p90=(baseline.squint_l_p90, baseline.squint_r_p90)
        if baseline
        else (None, None),
        tip_moments=tip_moments,
        state_mismatches=mismatches,
        restarts=restarts,
        stop=run.get("stop"),
        videos=run.get("videos") or [],
        rules_version=run.get("rules_version"),
        rules_override=run.get("rules_override"),
        texts={a["id"]: a["text"].get(lang, a["id"]) for a in alerts},
    )


# ---- markdown ----


def _s(ms: int) -> str:
    return f"{ms / 1000:.1f} s"


def _f(v: float | None, spec: str = ".1f", unit: str = "") -> str:
    return "-" if v is None else f"{v:{spec}}{unit}"


def _pct(n: int, d: int) -> str:
    return "-" if d == 0 else f"{100 * n / d:.0f}% ({n}/{d})"


def _stats(values: list[int]) -> str:
    if not values:
        return "- (none)"
    return f"median {median(values):.0f} ms, max {max(values)} ms, n {len(values)}"


def markdown(r: Report, title: str = "Run report") -> str:
    out = [f"# {title}", ""]
    out.append(
        f"{r.frames} frames, {_s(r.t_end - r.t0)}; rules_version {r.rules_version}"
        + (f", override {r.rules_override['path']}" if r.rules_override else "")
        + (f"; {r.restarts} restart(s)" if r.restarts else "")
    )
    out += ["", "## States", "", "| State | Enters at | Lasts |", "| --- | --- | --- |"]
    out += [f"| {s} | {_s(a - r.t0)} | {_s(d)} |" for s, a, d in r.timeline]
    out += ["", "## Alerts played", ""]
    if r.alerts:
        out += ["| At | Alert | Text |", "| --- | --- | --- |"]
        out += [f"| {_s(t - r.t0)} | {i} | {r.texts.get(i, '')} |" for t, i in r.alerts]
    else:
        out.append("None.")
    free = [x.ms for x in r.latencies if not x.busy]
    busy = [x.ms for x in r.latencies if x.busy]
    late = [x for x in r.latencies if not x.busy and x.ms > r.target_ms]
    out += [
        "",
        "## Latency (condition or cue -> sound start)",
        "",
        f"- Channel free: {_stats(free)}; target {r.target_ms} ms "
        f"(alerts.max_latency_ms): "
        + ("met" if free and not late else "**not met**" if late else "no data"),
        f"- Channel busy (waited for another sound): {_stats(busy)}",
        (
            f"- Repeats after the cooldown (counted from its end): "
            f"{sum(x.repeat for x in r.latencies)}"
        ),
    ]
    out += [f"  - over target: {x.id} at {_s(x.t_ms - r.t0)}, {x.ms} ms" for x in late]
    if r.unmatched:
        out.append(
            f"- {len(r.unmatched)} start(s) not explained by the re-run: "
            + ", ".join(f"{i} at {_s(t - r.t0)}" for t, i in r.unmatched)
        )
    out += [
        "",
        "## Detection",
        "",
        f"- Face found: {_pct(r.face_frames, r.frames)}",
        f"- Tip found while AIMING: {_pct(r.aiming_tip_frames, r.aiming_frames)}",
        "",
        "## Calibration",
        "",
        f"- Verified: {_f(r.calibration_verified, '')}",
        f"- Pitch baseline: {_f(r.pitch_baseline, '+.1f', ' deg')}",
        (
            f"- Squint p90: left {_f(r.squint_p90[0], '.2f')}, "
            f"right {_f(r.squint_p90[1], '.2f')}"
        ),
        "",
        "## Tip to eye at the aiming alerts",
        "",
    ]
    if r.tip_moments:
        out += [
            "| At | Alert | Aside | Above | Distance |",
            "| --- | --- | --- | --- | --- |",
        ]
        out += [
            f"| {_s(x.t_ms - r.t0)} | {x.id} | {_f(x.dx_mm, '.0f', ' mm')} | "
            f"{_f(x.gap_mm, '.0f', ' mm')} | {_f(x.dist_mm, '.0f', ' mm')} |"
            for x in r.tip_moments
        ]
    else:
        out.append("None.")
    out += ["", "## Run", ""]
    if r.stop:
        detail = f" ({r.stop['detail']})" if r.stop.get("detail") else ""
        out.append(f"- Stopped: {r.stop['reason']}{detail}")
    else:
        out.append("- Stopped: - (file run, read to the end)")
    for v in r.videos:
        out.append(
            f"- {v['file']}: {v['frames']} frames, dropped {v['dropped']}"
            + (f", error: {v['error']}" if v.get("error") else "")
        )
    if r.state_mismatches:
        out.append(
            f"- Re-run check: the state differs from the log on {r.state_mismatches} "
            "frame(s); the latencies and distances may be off (rules or code "
            "changed since the run?)"
        )
    else:
        out.append("- Re-run check: the states match the log on every frame")
    return "\n".join(out) + "\n"
