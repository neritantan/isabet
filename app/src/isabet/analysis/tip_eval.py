"""Tip model evaluation against a green-ring reference run (tools/tip_eval.py).

A reference (REF) is a live run made with --tip-model fake-marker:green: its
frames.jsonl has the ring's tip on every frame where it was found. The
candidate is the same raw video run again in file mode with --tip-model
onnx:<card> and the REF's events (tools/tip_eval.py does that run). Here the
two frames.jsonl are compared frame by frame on the frame index `i`.

The phase of a frame is the REF's state: the candidate's own state machine
follows its own tips and may diverge, so its states are not used for the
frame metrics.

Metrics (per REF, and pooled over all frames of all REFs):
- detection: REF state AIMING with a REF tip -> share of those frames with a
  candidate tip; also per candidate score threshold (the logged tip score);
- error: candidate tip - REF tip on those frames, px and mm (REF mm_per_px):
  median, p90, max. The ring sits a few mm from the real tip, so a constant
  offset is expected: the median signed dx, dy in mm are reported and taken
  off, and the error after that is reported too. The offset's size,
  hypot(dx, dy), is reported as well;
- false tips: share of REF CALIBRATION frames with a candidate tip (the
  bottle is normally not in view), and per REF state, the share of frames
  without a REF tip that have a candidate tip;
- end to end (per REF): whether the candidate run reaches RESULT, its
  result.json against the REF's, and the alerts of both, as a short diff.

A candidate frame missing from its frames.jsonl counts as "no tip" (and is
counted under `missing`), so a short candidate run cannot look better.

The gate is checked on the pooled metrics; by default on the error after the
offset is taken off, since the offset comes from where the ring sits. The
offset itself is held to its own limit (`offset_mm_max`), so a model that is
systematically off (say 20 mm above the tip on every frame) cannot pass only
because a constant shift is taken off.
"""

from __future__ import annotations

import json
import math
from collections.abc import Iterable, Mapping, Sequence
from dataclasses import asdict, dataclass
from pathlib import Path

import numpy as np

STATES = (
    "CALIBRATION",
    "SETUP",
    "AIMING",
    "DROP",
    "EYE_CLOSED",
    "RESULT",
    "SECOND_DRUG_WAIT",
)
SCORE_THRESHOLDS = (0.25, 0.4, 0.5, 0.6)
ALERT_WINDOW_MS = 2000
RESULT_FIELDS = (
    "eye",
    "drop_count",
    "eye_closed_s",
    "tip_contact",
    "calibration_verified",
)


@dataclass(frozen=True)
class Gate:
    detection_min: float = 0.90
    false_tips_calibration_max: float = 0.005
    median_error_mm_max: float = 5.0
    p90_error_mm_max: float = 10.0
    error: str = "offset_removed"  # or "raw"
    # Size of the median offset, hypot(dx_mm, dy_mm): the ring sits a few mm
    # from the real tip, not more.
    offset_mm_max: float = 10.0


@dataclass(frozen=True)
class Pair:
    """One frame index: the REF state and both tips."""

    ref: str
    i: int
    state: str | None
    ref_tip: Mapping | None
    cand_tip: Mapping | None
    mm_per_px: float | None
    missing: bool  # no candidate line for this frame


def read_jsonl(path: Path) -> list[dict]:
    with Path(path).open(encoding="utf-8") as f:
        return [json.loads(t) for t in f if t.strip()]


def _by_index(lines: Iterable[Mapping]) -> dict[int, Mapping]:
    return {int(line["i"]) if "i" in line else k: line for k, line in enumerate(lines)}


def pair_frames(
    ref_lines: Sequence[Mapping], cand_lines: Sequence[Mapping], ref: str = ""
) -> list[Pair]:
    cand = _by_index(cand_lines)
    out = []
    for i, r in sorted(_by_index(ref_lines).items()):
        c = cand.get(i)
        out.append(
            Pair(
                ref,
                i,
                r.get("state"),
                r.get("tip"),
                c.get("tip") if c else None,
                r.get("mm_per_px"),
                c is None,
            )
        )
    return out


def stats(values: Sequence[float]) -> dict:
    if not values:
        return {"n": 0, "median": None, "p90": None, "max": None}
    a = np.asarray(values, dtype=float)
    return {
        "n": len(a),
        "median": float(np.median(a)),
        "p90": float(np.percentile(a, 90)),
        "max": float(a.max()),
    }


def _share(hits: int, n: int) -> float | None:
    return hits / n if n else None


def metrics(
    pairs: Sequence[Pair], thresholds: Sequence[float] = SCORE_THRESHOLDS
) -> dict:
    aiming = [p for p in pairs if p.state == "AIMING" and p.ref_tip]
    found = [p for p in aiming if p.cand_tip]
    detection = {
        "n": len(aiming),
        "hit": len(found),
        "share": _share(len(found), len(aiming)),
        "by_score": {
            f"{th:g}": _share(
                sum(p.cand_tip["score"] >= th for p in found), len(aiming)
            )
            for th in thresholds
        },
    }
    dx_px = [p.cand_tip["x"] - p.ref_tip["x"] for p in found]
    dy_px = [p.cand_tip["y"] - p.ref_tip["y"] for p in found]
    mm = [(p, dx, dy) for p, dx, dy in zip(found, dx_px, dy_px, strict=True)]
    mm = [(dx * p.mm_per_px, dy * p.mm_per_px) for p, dx, dy in mm if p.mm_per_px]
    offset = (
        {
            "dx_mm": float(np.median([d[0] for d in mm])),
            "dy_mm": float(np.median([d[1] for d in mm])),
        }
        if mm
        else {"dx_mm": None, "dy_mm": None}
    )
    offset["size_mm"] = (
        None
        if offset["dx_mm"] is None
        else math.hypot(offset["dx_mm"], offset["dy_mm"])
    )
    error = {
        "px": stats([math.hypot(dx, dy) for dx, dy in zip(dx_px, dy_px, strict=True)]),
        "mm": stats([math.hypot(dx, dy) for dx, dy in mm]),
        "offset_mm": offset,
        "mm_offset_removed": stats(
            [math.hypot(dx - offset["dx_mm"], dy - offset["dy_mm"]) for dx, dy in mm]
        ),
        "no_mm_per_px": len(found) - len(mm),
    }
    calib = [p for p in pairs if p.state == "CALIBRATION"]
    no_ref = {}
    for state in STATES:
        frames = [p for p in pairs if p.state == state and not p.ref_tip]
        if frames:
            hits = sum(1 for p in frames if p.cand_tip)
            no_ref[state] = {"n": len(frames), "share": hits / len(frames)}
    false_tips = {
        "calibration": {
            "n": len(calib),
            "hit": sum(1 for p in calib if p.cand_tip),
            "share": _share(sum(1 for p in calib if p.cand_tip), len(calib)),
        },
        "no_ref_tip_by_state": no_ref,
    }
    return {
        "frames": len(pairs),
        "missing": sum(p.missing for p in pairs),
        "detection": detection,
        "error": error,
        "false_tips": false_tips,
    }


def alerts_of(lines: Sequence[Mapping]) -> list[dict]:
    return [
        {"i": line.get("i", k), "t_ms": line.get("t_ms"), "id": a}
        for k, line in enumerate(lines)
        for a in line.get("alerts") or ()
    ]


def alert_diff(
    ref: Sequence[Mapping], cand: Sequence[Mapping], window_ms: int = ALERT_WINDOW_MS
) -> dict:
    """Each REF alert matched to the first unused candidate alert with the
    same id within window_ms; the rest are listed on their side."""
    used: set[int] = set()
    matched, ref_only = [], []
    for r in ref:
        k = next(
            (
                k
                for k, c in enumerate(cand)
                if k not in used
                and c["id"] == r["id"]
                and abs(c["t_ms"] - r["t_ms"]) <= window_ms
            ),
            None,
        )
        if k is None:
            ref_only.append(r)
        else:
            used.add(k)
            matched.append({**r, "dt_ms": cand[k]["t_ms"] - r["t_ms"]})
    cand_only = [c for k, c in enumerate(cand) if k not in used]
    return {
        "same": not ref_only and not cand_only,
        "matched": matched,
        "ref_only": ref_only,
        "cand_only": cand_only,
        "window_ms": window_ms,
    }


def end_to_end(
    ref_lines: Sequence[Mapping],
    cand_lines: Sequence[Mapping],
    ref_result: Mapping | None,
    cand_result: Mapping | None,
    window_ms: int = ALERT_WINDOW_MS,
) -> dict:
    def reached(lines):
        return any(line.get("state") == "RESULT" for line in lines)

    diffs = None
    if ref_result is not None and cand_result is not None:
        diffs = []
        for key in (*RESULT_FIELDS, "entered_eye"):
            r, c = ref_result.get(key), cand_result.get(key)
            if key == "entered_eye":
                r, c = (r or {}).get("decision"), (c or {}).get("decision")
                key = "entered_eye.decision"
            if r != c:
                diffs.append({"field": key, "ref": r, "cand": c})
    return {
        "ref_reaches_result": reached(ref_lines),
        "cand_reaches_result": reached(cand_lines),
        "result_diff": diffs,
        "alerts": alert_diff(alerts_of(ref_lines), alerts_of(cand_lines), window_ms),
    }


def gate_check(m: Mapping, gate: Gate) -> list[dict]:
    err = m["error"]["mm_offset_removed" if gate.error == "offset_removed" else "mm"]
    rows = [
        ("detection in AIMING", m["detection"]["share"], ">=", gate.detection_min),
        (
            "false tips in CALIBRATION",
            m["false_tips"]["calibration"]["share"],
            "<=",
            gate.false_tips_calibration_max,
        ),
        (
            f"median error mm ({gate.error})",
            err["median"],
            "<=",
            gate.median_error_mm_max,
        ),
        (f"p90 error mm ({gate.error})", err["p90"], "<=", gate.p90_error_mm_max),
        (
            "offset size mm (median dx, dy)",
            m["error"]["offset_mm"]["size_mm"],
            "<=",
            gate.offset_mm_max,
        ),
    ]
    out = []
    for name, value, op, limit in rows:
        ok = value is not None and (value >= limit if op == ">=" else value <= limit)
        out.append(
            {"criterion": name, "value": value, "op": op, "limit": limit, "pass": ok}
        )
    return out


@dataclass(frozen=True)
class RefRun:
    """One REF and its candidate run, as read from their folders."""

    name: str
    ref_lines: Sequence[Mapping]
    cand_lines: Sequence[Mapping]
    ref_result: Mapping | None = None
    cand_result: Mapping | None = None
    warnings: Sequence[str] = ()


def evaluate(
    runs: Sequence[RefRun],
    *,
    model: Mapping,
    gate: Gate = Gate(),
    thresholds: Sequence[float] = SCORE_THRESHOLDS,
    window_ms: int = ALERT_WINDOW_MS,
) -> dict:
    """eval.json content."""
    per_ref, pooled_pairs = [], []
    for run in runs:
        pairs = pair_frames(run.ref_lines, run.cand_lines, run.name)
        pooled_pairs += pairs
        per_ref.append(
            {
                "ref": run.name,
                "warnings": list(run.warnings),
                "metrics": metrics(pairs, thresholds),
                "end_to_end": end_to_end(
                    run.ref_lines,
                    run.cand_lines,
                    run.ref_result,
                    run.cand_result,
                    window_ms,
                ),
            }
        )
    pooled = metrics(pooled_pairs, thresholds)
    gate_rows = gate_check(pooled, gate)
    return {
        "schema": "tip_eval/1",
        "model": dict(model),
        "refs": per_ref,
        "pooled": {
            **pooled,
            "refs": len(runs),
            "cand_reaches_result": sum(
                r["end_to_end"]["cand_reaches_result"] for r in per_ref
            ),
        },
        "gate": {
            "settings": asdict(gate),
            "criteria": gate_rows,
            "pass": all(r["pass"] for r in gate_rows),
        },
    }


# ---- report ----


def _pct(v: float | None) -> str:
    return "-" if v is None else f"{100 * v:.1f} %"


def _num(v: float | None, unit: str = "") -> str:
    return "-" if v is None else f"{v:.1f}{unit}"


def _stats_row(name: str, s: Mapping, unit: str) -> str:
    return (
        f"| {name} | {_num(s['median'], unit)} | {_num(s['p90'], unit)} | "
        f"{_num(s['max'], unit)} | {s['n']} |"
    )


def _metrics_md(m: Mapping) -> list[str]:
    d, e, f = m["detection"], m["error"], m["false_tips"]
    out = [
        "| Metric | Value |",
        "| --- | --- |",
        f"| Frames (REF) / missing in candidate | {m['frames']} / {m['missing']} |",
        f"| Detection in AIMING (REF tip) | {_pct(d['share'])} ({d['hit']}/{d['n']}) |",
    ]
    for th, share in d["by_score"].items():
        out.append(f"| Detection, score >= {th} | {_pct(share)} |")
    c = f["calibration"]
    out += [
        f"| False tips in CALIBRATION | {_pct(c['share'])} ({c['hit']}/{c['n']}) |",
        (
            f"| Offset (median dx, dy) | {_num(e['offset_mm']['dx_mm'], ' mm')}, "
            f"{_num(e['offset_mm']['dy_mm'], ' mm')} "
            f"(size {_num(e['offset_mm']['size_mm'], ' mm')}) |"
        ),
        "",
        "| Error | Median | p90 | Max | n |",
        "| --- | --- | --- | --- | --- |",
        _stats_row("px", e["px"], " px"),
        _stats_row("mm", e["mm"], " mm"),
        _stats_row("mm, offset removed", e["mm_offset_removed"], " mm"),
    ]
    if e["no_mm_per_px"]:
        out.append(f"\n{e['no_mm_per_px']} frame(s) without mm_per_px: px only.")
    if f["no_ref_tip_by_state"]:
        out += [
            "",
            "| REF state, no REF tip | Frames | Candidate tip |",
            "| --- | --- | --- |",
        ]
        for state, v in f["no_ref_tip_by_state"].items():
            out.append(f"| {state} | {v['n']} | {_pct(v['share'])} |")
    return out


def _alert(a: Mapping) -> str:
    return f"{a['id']} @ {a['t_ms'] / 1000:.1f} s"


def _e2e_md(e: Mapping) -> list[str]:
    out = [
        (
            f"- Reaches RESULT: candidate {'yes' if e['cand_reaches_result'] else 'no'}"
            f", REF {'yes' if e['ref_reaches_result'] else 'no'}"
        )
    ]
    if e["result_diff"] is None:
        out.append("- result.json: not compared (missing on one side)")
    elif not e["result_diff"]:
        out.append("- result.json: same as the REF")
    else:
        diff = "; ".join(
            f"{d['field']} {d['ref']} -> {d['cand']}" for d in e["result_diff"]
        )
        out.append(f"- result.json (REF -> candidate): {diff}")
    a = e["alerts"]
    if a["same"]:
        out.append(
            f"- Alerts: the same {len(a['matched'])} (within "
            f"{a['window_ms'] / 1000:g} s)"
        )
    else:
        out.append(f"- Alerts: {len(a['matched'])} matched")
        if a["ref_only"]:
            out.append("  - only REF: " + ", ".join(map(_alert, a["ref_only"])))
        if a["cand_only"]:
            out.append("  - only candidate: " + ", ".join(map(_alert, a["cand_only"])))
    return out


def markdown(ev: Mapping) -> str:
    m = ev["model"]
    out = [
        f"# Tip model evaluation: {m.get('model')} {m.get('version')}",
        "",
        (
            f"Card: {m.get('card')}; postprocess {json.dumps(m.get('postprocess'))}. "
            "Reference: the green-ring tip of each REF's frames.jsonl; phases from "
            "the REF's states. Scores below the card's score_min are never logged."
        ),
    ]
    for r in ev["refs"]:
        out += ["", f"## {r['ref']}", ""]
        out += [f"WARNING: {w}" for w in r["warnings"]]
        if r["warnings"]:
            out.append("")
        out += _metrics_md(r["metrics"]) + [""] + _e2e_md(r["end_to_end"])
    p = ev["pooled"]
    out += ["", f"## Pooled ({p['refs']} REF)", ""]
    out += _metrics_md(p)
    out.append(f"\nCandidate reaches RESULT in {p['cand_reaches_result']}/{p['refs']}.")
    g = ev["gate"]
    out += [
        "",
        f"## Gate: {'PASS' if g['pass'] else 'FAIL'}",
        "",
        "| Criterion | Value | Limit | |",
        "| --- | --- | --- | --- |",
    ]
    for c in g["criteria"]:
        pct = "detection" in c["criterion"] or "false" in c["criterion"]
        fmt = _pct if pct else (lambda v: _num(v, " mm"))
        out.append(
            f"| {c['criterion']} | {fmt(c['value'])} | {c['op']} {fmt(c['limit'])} | "
            f"{'PASS' if c['pass'] else 'FAIL'} |"
        )
    return "\n".join(out) + "\n"


def gate_lines(ev: Mapping) -> list[str]:
    """PASS/FAIL per criterion, for the terminal."""
    out = []
    for c in ev["gate"]["criteria"]:
        v = "-" if c["value"] is None else f"{c['value']:.4g}"
        out.append(
            f"{'PASS' if c['pass'] else 'FAIL'}  {c['criterion']}: {v} "
            f"{c['op']} {c['limit']:g}"
        )
    out.append(f"GATE {'PASS' if ev['gate']['pass'] else 'FAIL'}")
    return out
