"""Fake-marker diagnostics (analysis/marker_diag.py, tools/marker_diag.py) on
synthetic runs: a scenario from shared/fixtures/scenarios drawn as a video with
a red strip at the logged tip; no real recording."""

import dataclasses
import importlib.util
import json
from pathlib import Path

import cv2
import numpy as np
import pytest
from isabet.analysis import marker_diag as md
from isabet.contracts import Event
from isabet.guidance.rules import GuidanceRules, merge_overrides
from isabet.guidance.scenario import measures_from, tip_from
from isabet.guidance.state import GuidanceMachine
from isabet.infer.fake_marker import MarkerSettings
from isabet.paths import SHARED, load_rules
from synthetic import face_points

RED = MarkerSettings.from_file(Path("red"))
TOOL = Path(__file__).resolve().parents[2] / "tools" / "marker_diag.py"
SIZE = (640, 480)


def blob(area=100, aspect=1.7, fill=0.8, ratio=1.0, strict=True):
    return md.Blob(area, aspect, fill, ratio, (0, 0, 10, 10), strict)


@pytest.mark.parametrize(
    ("b", "why"),
    [
        (blob(), "accepted"),
        (blob(strict=False), "colour"),
        (blob(area=RED.min_area_px - 1), "min_area"),
        (blob(ratio=RED.area_ratio_min / 2), "size_ratio"),
        (blob(ratio=RED.area_ratio_max * 2), "size_ratio"),
        (blob(ratio=None), "accepted"),  # no scale: no size check, like the marker
        (blob(aspect=RED.aspect_max + 1), "aspect"),
        (blob(fill=RED.fill_min - 0.1), "fill"),
    ],
)
def test_reason_is_the_first_failed_check(b, why):
    assert md.reason(b, RED) == why


def test_detected_is_the_largest_accepted_and_closest_prefers_the_colour():
    small, big, loose = blob(area=80), blob(area=150), blob(area=900, strict=False)
    f = md.FrameBlobs(0, "AIMING", False, 0.3, [small, big, loose])
    assert md.detected(f, RED) is big
    refused = [blob(area=RED.min_area_px - 5), loose]
    assert md.closest(refused) is refused[0]


def scene():
    """frames.jsonl lines and run.json of a run of drop_yes_left."""
    sc = json.loads((SHARED / "fixtures/scenarios/drop_yes_left.json").read_text())
    rules = merge_overrides(load_rules(), sc.get("rules_overrides"))
    machine = GuidanceMachine(GuidanceRules.from_rules(rules), events_available=True)
    lines = []
    for f in sc["frames"]:
        events = [Event(e["kind"], e["t_ms"], e.get("p")) for e in f.get("events", [])]
        step = machine.step(measures_from(f), tip_from(f), f.get("p_drop"), events)
        lines.append(
            {
                **f,
                "tip": f.get("tip"),
                "events": [{"kind": e.kind, "t_ms": e.t_ms, "p": e.p} for e in events],
                "state": step.state.value,
            }
        )
    run = {
        "video": {"mirrored": False},
        "rules_override": {"path": "x.json", "values": sc.get("rules_overrides", {})},
        "videos": [{"file": "raw.avi", "frames": len(lines), "dropped": 0}],
    }
    return lines, run


def test_calibrated_scales_are_none_before_calibration():
    lines, run = scene()
    scales = md.calibrated_scales(lines, run, md.run_rules(run))
    assert scales[0] is None
    aiming = [s for s, x in zip(scales, lines, strict=True) if x["state"] == "AIMING"]
    assert aiming and all(s == pytest.approx(lines[0]["mm_per_px"]) for s in aiming)


def test_negatives_leave_out_the_frames_before_aiming():
    t = [0, 1000, 2000, 2500, 3000]
    frames = [
        md.FrameBlobs(k, s, tip, None, [])
        for k, (s, tip) in enumerate(
            [
                ("CALIBRATION", False),
                ("SETUP", True),
                ("SETUP", False),
                ("SETUP", False),
                ("AIMING", True),
            ]
        )
    ]
    md.mark_negatives(frames, t, margin_ms=1000)
    # frame 1 has a logged tip; 2 is 1000 ms and 3 is 500 ms before AIMING
    assert [f.negative for f in frames] == [True, False, False, False, False]


def strip(img, cx, cy, w, h, bgr=(0, 0, 255)):
    x0, y0 = round(cx - w / 2), round(cy - h / 2)
    img[y0 : y0 + h, x0 : x0 + w] = bgr


def test_frame_blobs_measures_the_strip_and_the_loose_colour():
    img = np.full((SIZE[1], SIZE[0], 3), 90, np.uint8)
    scale = 0.3  # expected 15 mm2 / 0.09 = 167 px
    strip(img, 500, 300, 17, 10)  # 170 px, aspect 1.7
    strip(img, 200, 300, 40, 40)  # far too big: size_ratio
    strip(img, 100, 100, 3, 3)  # under the noise floor: not kept
    pink = cv2.cvtColor(np.uint8([[[175, 110, 200]]]), cv2.COLOR_HSV2BGR)[0, 0]
    strip(img, 300, 150, 20, 20, tuple(int(v) for v in pink))  # loose range only
    blobs = md.frame_blobs(img, face_points(), scale, RED)
    by_x = {b.box[0] + b.box[2] // 2: b for b in blobs}
    assert len(blobs) == 3
    s = by_x[500]
    assert (
        s.strict
        and s.area == 170
        and s.ratio == pytest.approx(170 / (15 / 0.09), abs=0.01)
    )
    assert md.reason(s, RED) == "accepted"
    assert md.reason(by_x[200], RED) == "size_ratio"
    assert md.reason(by_x[300], RED) == "colour"


def test_score_counts_aiming_hits_and_false_positives():
    hit = md.FrameBlobs(0, "AIMING", True, 0.3, [blob()])
    miss = md.FrameBlobs(1, "AIMING", True, 0.3, [blob(area=20)])
    fp = md.FrameBlobs(2, "SETUP", False, 0.3, [blob()], negative=True)
    clean = md.FrameBlobs(3, "CALIBRATION", False, None, [], negative=True)
    sc = md.score([hit, miss, fp, clean], RED)
    assert (sc.aiming, sc.aiming_found, sc.negative, sc.false_pos) == (2, 1, 2, 1)
    assert sc.false_pos_frames == [2] and sc.rate == 0.5
    assert md.missed_reasons([hit, miss], RED) == {"min_area": 1}
    assert md.agreement([hit, miss], RED) == {(True, True): 1, (True, False): 1}
    assert md.areas_mm2([hit], RED) == [pytest.approx(100 * 0.09)]


def test_tune_finds_settings_without_false_positives():
    small = md.FrameBlobs(0, "AIMING", True, 0.3, [blob(area=35, ratio=0.25)])
    decoy = md.FrameBlobs(1, "SETUP", False, 0.3, [blob(area=25, ratio=0.15)], True)
    ranked = md.tune([small, decoy], RED)
    best_score, best = ranked[0]
    assert best_score.aiming_found == 1 and best_score.false_pos == 0
    assert best.min_area_px <= 35 and best.area_ratio_min <= 0.25
    assert all(sc.false_pos == 0 for sc, _ in ranked)


def write_run(d: Path):
    lines, run = scene()
    d.mkdir()
    (d / "frames.jsonl").write_text("".join(json.dumps(x) + "\n" for x in lines))
    (d / "run.json").write_text(json.dumps(run))
    w = cv2.VideoWriter(str(d / "raw.avi"), cv2.VideoWriter_fourcc(*"MJPG"), 30, SIZE)
    scale = lines[0]["mm_per_px"]
    for x in lines:
        img = np.full((SIZE[1], SIZE[0], 3), 90, np.uint8)
        if x["tip"]:
            strip(img, x["tip"]["x"], x["tip"]["y"], round(5 / scale), round(3 / scale))
        w.write(img)
    w.release()
    # Landmarks found earlier (the tool's cache): no FaceLandmarker needed.
    check = d / "check"
    check.mkdir()
    np.save(check / "landmarks.npy", np.repeat(face_points()[None], len(lines), axis=0))
    return lines


def _tool():
    spec = importlib.util.spec_from_file_location("marker_diag_tool", TOOL)
    mod = importlib.util.module_from_spec(spec)
    spec.loader.exec_module(mod)
    return mod


def test_tool_on_a_synthetic_run(tmp_path, capsys):
    d = tmp_path / "live_x"
    lines = write_run(d)
    aiming = sum(x["state"] == "AIMING" for x in lines)
    assert _tool().main([str(d), "--marker", "red", "--save", "2"]) == 0
    text = capsys.readouterr().out
    assert f"AIMING frames: {aiming}; tip found {aiming} (100%)" in text
    assert "false positives 0" in text
    assert (d / "check" / "marker_diag.md").read_text() == text
    rows = (d / "check" / "blobs.csv").read_text().splitlines()
    assert rows[0].startswith("frame,state,scale,area") and len(rows) > aiming
    # nothing missed and no false positive: no frame to look at
    assert not list((d / "check").glob("*.jpg"))


def test_tool_takes_a_settings_file_and_reports_misses(tmp_path, capsys):
    d = tmp_path / "live_y"
    lines = write_run(d)
    green = tmp_path / "green.json"
    green.write_text(json.dumps({"hue_min": 40, "hue_max": 85}))  # the strip is red
    assert _tool().main([str(d), "--marker", str(green), "--save", "3"]) == 0
    text = capsys.readouterr().out
    assert "tip found 0 (0%)" in text
    assert len(list((d / "check").glob("aiming_*.jpg"))) == 3
    assert sum(x["state"] == "AIMING" for x in lines) > 3


def test_tool_refuses_a_video_with_dropped_frames(tmp_path):
    d = tmp_path / "live_z"
    write_run(d)
    run = json.loads((d / "run.json").read_text())
    run["videos"][0]["dropped"] = 2
    (d / "run.json").write_text(json.dumps(run))
    with pytest.raises(SystemExit, match="dropped"):
        _tool().main([str(d)])


def test_tune_on_the_tool_writes_proposed_json(tmp_path, capsys):
    d = tmp_path / "live_t"
    write_run(d)
    loose = dataclasses.asdict(RED) | {"min_area_px": 500}  # misses the strip
    f = tmp_path / "big.json"
    f.write_text(json.dumps(loose))
    assert _tool().main([str(d), "--marker", str(f), "--tune"]) == 0
    assert "tip found 0" in capsys.readouterr().out
    proposed = json.loads((d / "check" / "proposed.json").read_text())
    assert proposed["min_area_px"] < 500


def test_parse_ranges():
    assert md.parse_ranges("40-320, 700") == [(40, 320), (700, 700)]
    for bad in ("5-2", "-3", "a-b"):
        with pytest.raises(ValueError):
            md.parse_ranges(bad)


def test_negative_ranges_replace_the_log_rule():
    # A run whose log had no tip model while the bottle was shown in SETUP:
    # only the frames checked by eye are negative, and never AIMING ones.
    frames = [
        md.FrameBlobs(k, s, False, None, [])
        for k, s in enumerate(["CALIBRATION", "SETUP", "SETUP", "AIMING", "EYE_CLOSED"])
    ]
    md.mark_negatives(frames, [0, 1, 2, 3, 4], ranges=[(0, 0), (3, 4)])
    assert [f.negative for f in frames] == [True, False, False, False, True]


def test_tool_with_negative_ranges(tmp_path, capsys):
    d = tmp_path / "live_n"
    lines = write_run(d)
    clean = [k for k, x in enumerate(lines) if x["state"] != "AIMING" and not x["tip"]]
    strip_seen = next(
        k for k, x in enumerate(lines) if x["state"] != "AIMING" and x["tip"]
    )
    rng = f"{clean[0]}-{clean[0] + 2}"
    assert _tool().main([str(d), "--negatives", rng]) == 0
    text = capsys.readouterr().out
    assert (
        f"frames {rng}, checked by eye to have no bottle): 3; false positives 0" in text
    )
    # A frame with the strip in view, marked negative by mistake, is counted.
    assert _tool().main([str(d), "--negatives", f"{rng},{strip_seen}"]) == 0
    assert "false positives 1" in capsys.readouterr().out
