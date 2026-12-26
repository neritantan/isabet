"""Tip model evaluation against clicked labels (tools/tip_eval.py, video REFs).

The reference is one or more <video>.<labeler>.clicks.json files (<video> is
the video's stem or its full file name):

    {"version": .., "video": "<name>", "labeler": "<name>", "fps": ..,
     "frames": 1646, "width": 1080, "height": 1920,
     "keyframe_step": .., "n_keyframes": .., "n_labeled": ..,
     "labels": [{"frame": 0, "status": "ok", "tip": [x, y],
                 "bottle": [x1, y1, x2, y2]}, ...]}

`frames` (the video's frame count), `width`, `height` and `labels` are
required: a click file that cannot be matched to the video is an error, never a
guess. The other top-level fields are not used, except that a `video` or
`labeler` that disagrees with the file's name gives a warning.

- `frame` is the 0-based frame index, as `i` in frames.jsonl.
- `tip` and `bottle` are pixels of the original video: upright, before any
  mirror correction. When the run flipped a mirrored video, the clicks are
  flipped the same way before they are compared.
- `status`: ok (the tip was clicked), tip_hidden, no_bottle, or skip (left out
  of everything).

Every labeled frame is measured, whatever the state machine did. Metrics, per
video and labeler, and for the gate over all videos with one reference per
frame (`merge_labels`: a frame that several labelers labeled counts once):
- detection: share of ok frames with a candidate tip;
- error: candidate tip - clicked tip on those frames, raw (no offset is taken
  off), in px and in mm with the frame's own mm_per_px from the candidate run.
  Frames without a scale have no mm error; they are counted, not hidden;
- false tips: tip_hidden and no_bottle frames with a candidate tip, as counts.
  They are reported but not part of the gate.
Two labelers of the same video are also compared with each other. When more than
NO_SCALE_SHARE_MAX of the gate's ok frames have no scale, the report says that
the measurement is unreliable.
"""

from __future__ import annotations

import json
import math
from collections import Counter
from collections.abc import Mapping, Sequence
from dataclasses import dataclass
from itertools import combinations
from pathlib import Path

from isabet.analysis.tip_eval import Gate, _num, _pct, _share, _stats_row, stats

STATUSES = ("ok", "tip_hidden", "no_bottle", "skip")
FALSE_TIP_STATUSES = ("tip_hidden", "no_bottle")
SUFFIX = ".clicks.json"
# Above this share of ok frames without mm_per_px the mm errors are unreliable.
NO_SCALE_SHARE_MAX = 0.10


class ClicksError(ValueError):
    """A click file that cannot be used, or does not belong to the video."""


@dataclass(frozen=True)
class Label:
    frame: int
    status: str
    tip: tuple[float, float] | None
    bottle: tuple[float, float, float, float] | None


@dataclass(frozen=True)
class Clicks:
    path: Path
    labeler: str
    width: int
    height: int
    frames_total: int
    labels: Mapping[int, Label]
    warnings: tuple[str, ...] = ()


def find_clicks(video: Path, folder: Path | None = None) -> dict[str, Path]:
    """{labeler: click file} of a video; the files are next to it, or in
    `folder`."""
    out: dict[str, Path] = {}
    for path in sorted((folder or video.parent).glob("*" + SUFFIX)):
        name = path.name.removesuffix(SUFFIX)
        for prefix in (video.name + ".", video.stem + "."):
            labeler = name.removeprefix(prefix)
            if labeler != name and labeler and "." not in labeler:
                if labeler in out:
                    raise ClicksError(
                        f"{path}: a second click file of {labeler} for {video.name}"
                    )
                out[labeler] = path
                break
    return out


def _is_int(v) -> bool:
    return isinstance(v, int) and not isinstance(v, bool)


def _numbers(value, n: int, where: str) -> tuple[float, ...] | None:
    if value is None:
        return None
    if (
        not isinstance(value, list)
        or len(value) != n
        or not all(
            isinstance(v, int | float) and not isinstance(v, bool) and math.isfinite(v)
            for v in value
        )
    ):
        raise ClicksError(f"{where} must be {n} numbers, got {value!r}")
    return tuple(float(v) for v in value)


def _video_numbers(data: Mapping, path: Path) -> tuple[int, int, int]:
    values = tuple(data.get(name) for name in ("width", "height", "frames"))
    for name, v in zip(("width", "height", "frames"), values, strict=True):
        if not _is_int(v) or v <= 0:
            raise ClicksError(
                f"{path}: no usable `{name}` of the video (got {v!r}); the clicks "
                "cannot be checked against the video"
            )
    return values


def _name_warnings(data: Mapping, path: Path, labeler: str) -> tuple[str, ...]:
    """The file's own `video` and `labeler` against its name."""
    out = []
    video, own = data.get("video"), data.get("labeler")
    if isinstance(video, str) and not path.name.startswith(Path(video).stem + "."):
        out.append(f"{path.name}: the file says it labels video {video}")
    if isinstance(own, str) and own != labeler:
        out.append(f"{path.name}: the file says its labeler is {own}")
    return tuple(out)


def read_clicks(path: Path, labeler: str) -> Clicks:
    path = Path(path)
    try:
        data = json.loads(path.read_text(encoding="utf-8"))
    except (OSError, ValueError) as exc:
        raise ClicksError(f"{path}: {exc}") from exc
    if not isinstance(data, Mapping) or not isinstance(data.get("labels"), list):
        raise ClicksError(f"{path}: no `labels` list")
    width, height, total = _video_numbers(data, path)
    labels: dict[int, Label] = {}
    for k, raw in enumerate(data["labels"]):
        where = f"{path}: labels[{k}]"
        if not isinstance(raw, Mapping):
            raise ClicksError(f"{where} is not an object")
        frame, status = raw.get("frame"), raw.get("status")
        if not _is_int(frame) or not 0 <= frame < total:
            raise ClicksError(f"{where}: frame {frame!r} is not in 0..{total - 1}")
        if frame in labels:
            raise ClicksError(f"{where}: frame {frame} is labeled twice")
        if status not in STATUSES:
            raise ClicksError(f"{where}: status {status!r} is not one of {STATUSES}")
        tip = _numbers(raw.get("tip"), 2, f"{where}.tip")
        bottle = _numbers(raw.get("bottle"), 4, f"{where}.bottle")
        if status == "ok":
            if tip is None:
                raise ClicksError(f"{where}: status ok without a tip")
            if not (0 <= tip[0] <= width and 0 <= tip[1] <= height):
                raise ClicksError(f"{where}: tip {tip} is outside {width}x{height}")
        labels[frame] = Label(frame, status, tip, bottle)
    warnings = _name_warnings(data, path, labeler)
    return Clicks(path, labeler, width, height, total, labels, warnings)


def check_video(
    clicks: Clicks, width: int, height: int, frames: int, what: str
) -> None:
    """ClicksError unless the clicks were made on a video of this size and
    frame count (otherwise frame numbers or pixels mean something else)."""
    if (clicks.width, clicks.height) != (width, height):
        raise ClicksError(
            f"{clicks.path}: labeled at {clicks.width}x{clicks.height}, "
            f"{what} is {width}x{height}"
        )
    if clicks.frames_total != frames:
        raise ClicksError(
            f"{clicks.path}: labeled on {clicks.frames_total} frames, "
            f"{what} has {frames}"
        )


def merge_labels(clicks: Sequence[Clicks]) -> tuple[dict[int, Label], int]:
    """One reference per frame from every labeler of a video, for the gate, and
    the number of frames left out because their labelers gave different
    statuses (skip is a status here too). When all say ok, the reference is the
    mean of their tips."""
    out, differs = {}, 0
    for frame in sorted(set().union(*(c.labels for c in clicks))):
        labels = [c.labels[frame] for c in clicks if frame in c.labels]
        if len({label.status for label in labels}) > 1:
            differs += 1
            continue
        tip = None
        if labels[0].status == "ok":
            tip = tuple(sum(v) / len(labels) for v in zip(*(x.tip for x in labels)))
        out[frame] = Label(frame, labels[0].status, tip, None)
    return out, differs


@dataclass(frozen=True)
class ClickPair:
    """One labeled frame: the click and what the candidate run logged there.
    `tip` is in the run's pixels, as the candidate's."""

    status: str
    tip: tuple[float, float] | None
    cand_tip: Mapping | None
    mm_per_px: float | None


def lines_by_frame(lines: Sequence[Mapping]) -> dict[int, Mapping]:
    return {int(line["i"]): line for line in lines}


def pair_clicks(
    labels: Mapping[int, Label],
    lines: Mapping[int, Mapping],
    width: int,
    mirrored: bool | None = False,
) -> list[ClickPair]:
    """Labels matched to frames.jsonl by frame number, skip left out.
    `mirrored`: the run flipped the video of `width` px (run.json
    video.mirrored)."""
    out = []
    for frame, label in sorted(labels.items()):
        if label.status == "skip":
            continue
        line = lines.get(frame)
        if line is None:
            raise ClicksError(
                f"labeled frame {frame} is not in the candidate's frames.jsonl"
            )
        tip = label.tip
        if tip is not None and mirrored:
            tip = (width - 1 - tip[0], tip[1])  # as cv2.flip
        out.append(ClickPair(label.status, tip, line.get("tip"), line.get("mm_per_px")))
    return out


def click_metrics(pairs: Sequence[ClickPair]) -> dict:
    ok = [p for p in pairs if p.status == "ok"]
    found = [p for p in ok if p.cand_tip]
    px = [
        math.hypot(p.cand_tip["x"] - p.tip[0], p.cand_tip["y"] - p.tip[1])
        for p in found
    ]
    mm = [d * p.mm_per_px for d, p in zip(px, found, strict=True) if p.mm_per_px]
    false_tips = {}
    for status in FALSE_TIP_STATUSES:
        frames = [p for p in pairs if p.status == status]
        false_tips[status] = {
            "n": len(frames),
            "hit": sum(1 for p in frames if p.cand_tip),
        }
    return {
        "labeled": len(pairs),
        "detection": {
            "n": len(ok),
            "hit": len(found),
            "share": _share(len(found), len(ok)),
        },
        "error": {
            "px": stats(px),
            "mm": stats(mm),
            # ok frames without mm_per_px: all of them, and those among them
            # that have a candidate tip, whose error is therefore not in `mm`.
            "no_scale_ok": sum(1 for p in ok if not p.mm_per_px),
            "no_scale_found": len(found) - len(mm),
        },
        "false_tips": false_tips,
    }


def agreement(a: Clicks, b: Clicks, lines: Mapping[int, Mapping]) -> dict:
    """The distance between two labelers' clicks on the frames both call ok."""
    both = [
        (a.labels[f], b.labels[f])
        for f in sorted(a.labels.keys() & b.labels.keys())
        if "skip" not in (a.labels[f].status, b.labels[f].status)
    ]
    px, mm = [], []
    for la, lb in both:
        if la.status == lb.status == "ok":
            d = math.dist(la.tip, lb.tip)
            px.append(d)
            scale = (lines.get(la.frame) or {}).get("mm_per_px")
            if scale:
                mm.append(d * scale)
    return {
        "labelers": [a.labeler, b.labeler],
        "both_labeled": len(both),
        "status_differs": sum(1 for la, lb in both if la.status != lb.status),
        "px": stats(px),
        "mm": stats(mm),
        "no_scale": len(px) - len(mm),
    }


def click_gate(m: Mapping, gate: Gate) -> list[dict]:
    mm = m["error"]["mm"]
    out = []
    for name, value, op, limit in (
        ("detection on ok frames", m["detection"]["share"], ">=", gate.detection_min),
        ("median error mm (raw)", mm["median"], "<=", gate.median_error_mm_max),
        ("p90 error mm (raw)", mm["p90"], "<=", gate.p90_error_mm_max),
    ):
        ok = value is not None and (value >= limit if op == ">=" else value <= limit)
        out.append(
            {"criterion": name, "value": value, "op": op, "limit": limit, "pass": ok}
        )
    return out


@dataclass(frozen=True)
class ClickRun:
    """One video: its click files and the candidate run's frames.jsonl."""

    name: str
    clicks: Sequence[Clicks]
    lines: Sequence[Mapping]
    mirrored: bool | None = False


def evaluate_clicks(
    runs: Sequence[ClickRun], *, model: Mapping, gate: Gate | None = None
) -> dict:
    """eval.json content."""
    gate = gate or Gate()
    videos, pooled, differs = [], [], 0
    for run in runs:
        lines = lines_by_frame(run.lines)
        labelers = []
        for c in run.clicks:
            pairs = pair_clicks(c.labels, lines, c.width, run.mirrored)
            status = Counter(label.status for label in c.labels.values())
            labelers.append(
                {
                    "labeler": c.labeler,
                    "file": str(c.path),
                    "warnings": list(c.warnings),
                    "status": {s: status[s] for s in STATUSES},
                    "metrics": click_metrics(pairs),
                }
            )
        merged, n = merge_labels(run.clicks)
        pooled += pair_clicks(merged, lines, run.clicks[0].width, run.mirrored)
        differs += n
        videos.append(
            {
                "video": run.name,
                "labelers": labelers,
                "agreement": [
                    agreement(a, b, lines) for a, b in combinations(run.clicks, 2)
                ],
            }
        )
    total = {**click_metrics(pooled), "status_differs": differs}
    no_scale = _share(total["error"]["no_scale_ok"], total["detection"]["n"])
    warnings = []
    if no_scale is not None and no_scale > NO_SCALE_SHARE_MAX:
        warnings.append(
            f"measurement unreliable: {_pct(no_scale)} of the ok frames have no "
            f"scale (limit {_pct(NO_SCALE_SHARE_MAX)}), so the mm errors leave "
            "them out"
        )
    rows = click_gate(total, gate)
    return {
        "schema": "tip_eval_clicks/1",
        "model": dict(model),
        "videos": videos,
        "pooled": total,
        "warnings": warnings,
        "gate": {
            "settings": {
                "detection_min": gate.detection_min,
                "median_error_mm_max": gate.median_error_mm_max,
                "p90_error_mm_max": gate.p90_error_mm_max,
                "error": "raw",
            },
            "criteria": rows,
            "pass": all(r["pass"] for r in rows),
        },
    }


# ---- report ----


def _metrics_md(m: Mapping) -> list[str]:
    d, e = m["detection"], m["error"]
    out = [
        "| Metric | Value |",
        "| --- | --- |",
        f"| Detection on ok frames | {_pct(d['share'])} ({d['hit']}/{d['n']}) |",
    ]
    for status, v in m["false_tips"].items():
        out.append(f"| False tips on {status} frames | {v['hit']} of {v['n']} |")
    out += [
        f"| ok frames without a scale | {e['no_scale_ok']} |",
        (
            "| Found tips without a scale (in no mm figure) "
            f"| {e['no_scale_found']} of {d['hit']} |"
        ),
        "",
        "| Error (raw) | Median | p90 | Max | n |",
        "| --- | --- | --- | --- | --- |",
        _stats_row("px", e["px"], " px"),
        _stats_row("mm", e["mm"], " mm"),
    ]
    return out


def _agreement_md(a: Mapping) -> list[str]:
    return [
        "",
        f"### {a['labelers'][0]} against {a['labelers'][1]}",
        "",
        "| Distance | Median | p90 | Max | n |",
        "| --- | --- | --- | --- | --- |",
        _stats_row("px", a["px"], " px"),
        _stats_row("mm", a["mm"], " mm"),
        "",
        (
            f"{a['both_labeled']} frame(s) labeled by both, "
            f"{a['status_differs']} with a different status; "
            f"{a['no_scale']} ok frame(s) without a scale: px only."
        ),
    ]


def clicks_markdown(ev: Mapping) -> str:
    m = ev["model"]
    out = [
        f"# Tip model evaluation: {m.get('model')} {m.get('version')}",
        "",
        (
            f"Card: {m.get('card')}; postprocess {json.dumps(m.get('postprocess'))}. "
            "Reference: clicked labels, matched by frame number; every labeled "
            "frame counts, whatever the state machine did. Errors are raw (no "
            "offset taken off); mm uses the frame's own mm_per_px."
        ),
    ]
    for v in ev["videos"]:
        out += ["", f"## {v['video']}"]
        for lab in v["labelers"]:
            counts = ", ".join(f"{s} {n}" for s, n in lab["status"].items())
            out += ["", f"### Labeler {lab['labeler']}", "", f"Labels: {counts}.", ""]
            out += [f"WARNING: {w}\n" for w in lab["warnings"]]
            out += _metrics_md(lab["metrics"])
        for a in v["agreement"]:
            out += _agreement_md(a)
    out += ["", "## Pooled (all videos, one reference per frame)", ""]
    out += [f"WARNING: {w}\n" for w in ev["warnings"]]
    out += [
        (
            "A frame labeled by several people counts once, against the mean of "
            f"their tips. {ev['pooled']['status_differs']} frame(s) left out: "
            "their statuses differ."
        ),
        "",
    ]
    out += _metrics_md(ev["pooled"])
    g = ev["gate"]
    out += [
        "",
        f"## Gate: {'PASS' if g['pass'] else 'FAIL'}",
        "",
        "| Criterion | Value | Limit | |",
        "| --- | --- | --- | --- |",
    ]
    for c in g["criteria"]:
        fmt = _pct if "detection" in c["criterion"] else (lambda v: _num(v, " mm"))
        out.append(
            f"| {c['criterion']} | {fmt(c['value'])} | {c['op']} {fmt(c['limit'])} | "
            f"{'PASS' if c['pass'] else 'FAIL'} |"
        )
    return "\n".join(out) + "\n"
