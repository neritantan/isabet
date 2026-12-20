"""Tip model evaluation (analysis/tip_eval.py, tools/tip_eval.py) on small
synthetic frames.jsonl pairs: no video, no faces, nothing from a recording."""

import importlib.util
import json
from pathlib import Path

import pytest
from isabet.analysis.tip_eval import (
    Gate,
    RefRun,
    alert_diff,
    evaluate,
    gate_check,
    markdown,
    metrics,
    pair_frames,
)

ROOT = Path(__file__).resolve().parents[2]
TOOL = ROOT / "tools" / "tip_eval.py"
MM = 0.25  # mm per px


def _tool():
    spec = importlib.util.spec_from_file_location("tip_eval_tool", TOOL)
    mod = importlib.util.module_from_spec(spec)
    spec.loader.exec_module(mod)
    return mod


def line(i, state, tip=None, alerts=(), mm=MM):
    return {
        "i": i,
        "t_ms": i * 100,
        "state": state,
        "tip": None if tip is None else {"x": tip[0], "y": tip[1], "score": tip[2]},
        "mm_per_px": mm,
        "alerts": list(alerts),
    }


def ref_log():
    """10 CALIBRATION frames, 10 AIMING with a ring tip at (100, 200), 5 RESULT."""
    return (
        [line(i, "CALIBRATION") for i in range(10)]
        + [line(i, "AIMING", (100, 200, 0.9)) for i in range(10, 20)]
        + [line(i, "RESULT") for i in range(20, 25)]
    )


def cand_log(offset=(8, -4), noise=None, scores=None, drop=(), extra=()):
    """The candidate: tips offset from the ring by `offset` px on AIMING."""
    out = []
    for r in ref_log():
        i = r["i"]
        if i in drop:
            continue
        tip = None
        if r["state"] == "AIMING":
            nx, ny = (noise or {}).get(i, (0, 0))
            s = (scores or {}).get(i, 0.8)
            tip = (100 + offset[0] + nx, 200 + offset[1] + ny, s)
        if i in extra:
            tip = (50, 50, 0.3)
        out.append(line(i, r["state"], tip))
    return out


def test_detection_and_constant_offset_is_removed():
    m = metrics(pair_frames(ref_log(), cand_log(offset=(8, -4))))
    assert m["detection"]["share"] == 1.0 and m["detection"]["n"] == 10
    raw = (8**2 + 4**2) ** 0.5
    assert m["error"]["px"]["median"] == pytest.approx(raw)
    assert m["error"]["mm"]["median"] == pytest.approx(raw * MM)
    assert m["error"]["offset_mm"] == pytest.approx(
        {"dx_mm": 2.0, "dy_mm": -1.0, "size_mm": 5**0.5}
    )
    assert m["error"]["mm_offset_removed"]["max"] == pytest.approx(0)


def test_error_percentiles_after_offset_removal():
    noise = {10: (40, 0)}  # one far-off frame: 10 px from the offset
    m = metrics(pair_frames(ref_log(), cand_log(offset=(0, 0), noise=noise)))
    e = m["error"]["mm_offset_removed"]
    assert e["median"] == pytest.approx(0)
    assert e["max"] == pytest.approx(40 * MM)
    assert 0 < e["p90"] <= e["max"]
    assert m["error"]["offset_mm"]["dx_mm"] == pytest.approx(0)  # median ignores it


def test_missing_candidate_frames_count_as_no_tip():
    m = metrics(pair_frames(ref_log(), cand_log(drop={10, 11})))
    assert m["missing"] == 2
    assert m["detection"]["share"] == pytest.approx(0.8)
    assert m["error"]["mm"]["n"] == 8


def test_false_tips_and_per_state_shares():
    m = metrics(pair_frames(ref_log(), cand_log(extra={0, 21})))
    calib = m["false_tips"]["calibration"]
    assert (calib["hit"], calib["n"], calib["share"]) == (1, 10, 0.1)
    by_state = m["false_tips"]["no_ref_tip_by_state"]
    assert by_state["RESULT"] == {"n": 5, "share": 0.2}
    assert "AIMING" not in by_state  # every AIMING frame has a REF tip


def test_detection_by_score_threshold():
    scores = {i: 0.3 for i in range(10, 15)}  # half the AIMING tips at 0.3
    m = metrics(pair_frames(ref_log(), cand_log(scores=scores)))
    assert m["detection"]["by_score"] == {
        "0.25": 1.0,
        "0.4": 0.5,
        "0.5": 0.5,
        "0.6": 0.5,
    }


def test_phases_come_from_the_ref_state():
    cand = cand_log()
    for c in cand:
        c["state"] = "SETUP"  # the candidate's machine went its own way
    m = metrics(pair_frames(ref_log(), cand))
    assert m["detection"]["share"] == 1.0


def test_gate_pass_and_fail():
    good = metrics(pair_frames(ref_log(), cand_log()))
    assert all(r["pass"] for r in gate_check(good, Gate()))
    # Raw error 2.2 mm also passes; with a 2 mm limit only the raw gate fails.
    assert all(r["pass"] for r in gate_check(good, Gate(median_error_mm_max=2)))
    raw = gate_check(good, Gate(median_error_mm_max=2, error="raw"))
    assert [r["pass"] for r in raw] == [True, True, False, True, True]
    bad = metrics(pair_frames(ref_log(), cand_log(drop=set(range(10, 12)), extra={0})))
    rows = {r["criterion"]: r["pass"] for r in gate_check(bad, Gate())}
    assert rows["detection in AIMING"] is False  # 0.8 < 0.9
    assert rows["false tips in CALIBRATION"] is False  # 0.1 > 0.005


def test_gate_fails_on_a_large_constant_offset():
    """20 mm above the ring on every frame: zero error once the offset is taken
    off, but the offset limit fails the gate."""
    far = metrics(pair_frames(ref_log(), cand_log(offset=(0, -20 / MM))))
    assert far["error"]["mm_offset_removed"]["max"] == pytest.approx(0)
    assert far["error"]["offset_mm"]["size_mm"] == pytest.approx(20)
    rows = {r["criterion"]: r for r in gate_check(far, Gate())}
    assert rows["offset size mm (median dx, dy)"]["pass"] is False
    assert [r["pass"] for r in gate_check(far, Gate())] == [
        True,
        True,
        True,
        True,
        False,
    ]
    # The limit is a setting.
    assert all(r["pass"] for r in gate_check(far, Gate(offset_mm_max=25)))


def test_tool_large_offset_fails_and_shows_in_report(tmp_path, capsys):
    ref = make_ref(tmp_path / "r")
    out = tmp_path / "eval"
    (out / "r").mkdir(parents=True)
    (out / "r" / "frames.jsonl").write_text(
        "".join(json.dumps(x) + "\n" for x in cand_log(offset=(0, -20 / MM)))
    )
    card = _card(tmp_path / "uc")
    argv = ["--card", str(card), str(ref), "--out", str(out), "--no-run"]
    assert _tool().main(argv) == 1
    printed = capsys.readouterr().out
    assert "FAIL  offset size mm (median dx, dy): 20 <= 10" in printed
    assert "GATE FAIL" in printed
    report = (out / "report.md").read_text()
    assert "| offset size mm (median dx, dy) | 20.0 mm | <= 10.0 mm | FAIL |" in report
    assert "(size 20.0 mm)" in report
    assert _tool().main([*argv, "--offset-mm-max", "25"]) == 0


def test_gate_fails_without_frames_to_measure():
    empty = metrics(pair_frames([line(0, "CALIBRATION")], [line(0, "CALIBRATION")]))
    rows = gate_check(empty, Gate())
    assert [r["pass"] for r in rows] == [False, True, False, False, False]


def test_alert_diff():
    ref = [{"i": 1, "t_ms": 1000, "id": "A"}, {"i": 5, "t_ms": 5000, "id": "B"}]
    cand = [{"i": 2, "t_ms": 1500, "id": "A"}, {"i": 9, "t_ms": 9000, "id": "C"}]
    d = alert_diff(ref, cand, window_ms=2000)
    assert [a["dt_ms"] for a in d["matched"]] == [500]
    assert [a["id"] for a in d["ref_only"]] == ["B"]
    assert [a["id"] for a in d["cand_only"]] == ["C"]
    assert not d["same"]


def test_evaluate_pools_and_compares_results():
    ref = ref_log()
    ref[10]["alerts"] = ["TIP_NOT_OVER_EYE"]
    cand = cand_log()
    cand[10]["alerts"] = ["TIP_NOT_OVER_EYE"]
    res = {"eye": "right", "drop_count": 1, "entered_eye": {"decision": "unsure"}}
    runs = [
        RefRun("a", ref, cand, res, {**res, "drop_count": 0}),
        RefRun("b", ref_log(), cand_log(drop={10})),
    ]
    ev = evaluate(runs, model={"model": "uc", "version": "0.1.0"})
    a, b = ev["refs"]
    assert a["end_to_end"]["result_diff"] == [
        {"field": "drop_count", "ref": 1, "cand": 0}
    ]
    assert a["end_to_end"]["alerts"]["same"] and a["end_to_end"]["cand_reaches_result"]
    assert b["end_to_end"]["result_diff"] is None
    assert ev["pooled"]["detection"]["n"] == 20
    assert ev["pooled"]["detection"]["share"] == pytest.approx(19 / 20)
    assert ev["gate"]["pass"]
    text = markdown(ev)
    assert "## a" in text and "## Pooled (2 REF)" in text and "Gate: PASS" in text
    json.dumps(ev)  # eval.json


# ---- tools/tip_eval.py ----


def make_ref(folder, *, raw=True, listed=True, dropped=0):
    folder.mkdir()
    videos = [{"file": "raw.mp4", "frames": 25, "dropped": dropped}] if listed else []
    run = {"video": {"mirrored": False}, "f_px": 1360.7, "videos": videos}
    (folder / "run.json").write_text(json.dumps(run))
    (folder / "frames.jsonl").write_text(
        "".join(json.dumps(r) + "\n" for r in ref_log())
    )
    if raw:
        (folder / "raw.mp4").write_bytes(b"not a video")
    return folder


def test_ref_without_raw_video_is_a_clear_error(tmp_path):
    tool = _tool()
    with pytest.raises(tool.RefError, match="raw video raw.mp4 .* missing"):
        tool.check_ref(make_ref(tmp_path / "gone", raw=False))
    with pytest.raises(tool.RefError, match="no raw video in `videos`"):
        tool.check_ref(make_ref(tmp_path / "unlisted", listed=False))
    with pytest.raises(tool.RefError, match="dropped"):
        tool.check_ref(make_ref(tmp_path / "dropped", dropped=3))
    with pytest.raises(tool.RefError, match="no such folder"):
        tool.check_ref(tmp_path / "nothing")


def test_check_ref_gives_the_replay_arguments(tmp_path):
    ref = make_ref(tmp_path / "r")
    args, run, _ = _tool().check_ref(ref)
    assert args == [
        "--video",
        str(ref / "raw.mp4"),
        "--mirrored",
        "false",
        "--focal-px",
        "1360.7",
    ]
    assert run["f_px"] == 1360.7


def _card(folder, classes=("uc",)):
    import hashlib

    folder.mkdir()
    (folder / "uc.onnx").write_bytes(b"dummy")
    card = {
        "schema_version": 1,
        "model": "uc",
        "model_no": 2,
        "version": "0.1.0",
        "files": {"onnx": "uc.onnx"},
        "sha256": {"onnx": hashlib.sha256(b"dummy").hexdigest()},
        "mindspore_lite_version": "unknown",
        "input": {
            "shape": [1, 3, 640, 640],
            "dtype": "float32",
            "layout": "NCHW",
            "color": "RGB",
            "range": [0, 1],
            "resize": "letterbox",
        },
        "output": {
            "format": "xyxy_score_class",
            "classes": list(classes),
            "coords": "input_pixels",
        },
        "postprocess": {"score_min": 0.25, "nms_iou": 0.5},
    }
    (folder / "model_card.json").write_text(json.dumps(card))
    return folder / "model_card.json"


def test_tool_no_run_writes_eval_and_report(tmp_path, capsys):
    ref = make_ref(tmp_path / "rehearsal")
    out = tmp_path / "eval"
    (out / "rehearsal").mkdir(parents=True)
    (out / "rehearsal" / "frames.jsonl").write_text(
        "".join(json.dumps(r) + "\n" for r in cand_log())
    )
    card = _card(tmp_path / "uc")
    code = _tool().main(["--card", str(card), str(ref), "--out", str(out), "--no-run"])
    assert code == 0
    ev = json.loads((out / "eval.json").read_text())
    assert ev["gate"]["pass"] and ev["refs"][0]["ref"] == "rehearsal"
    assert "Gate: PASS" in (out / "report.md").read_text()
    assert "GATE PASS" in capsys.readouterr().out


def test_tool_gate_fail_exits_1(tmp_path):
    ref = make_ref(tmp_path / "r")
    out = tmp_path / "eval"
    (out / "r").mkdir(parents=True)
    (out / "r" / "frames.jsonl").write_text(
        "".join(json.dumps(x) + "\n" for x in cand_log(extra={0, 1}))
    )
    card = _card(tmp_path / "uc")
    argv = ["--card", str(card), str(ref), "--out", str(out), "--no-run"]
    assert _tool().main(argv) == 1


def test_tool_refuses_a_model_without_tip_class(tmp_path):
    card = _card(tmp_path / "uc", classes=("bottle",))
    out = tmp_path / "eval"
    ref = make_ref(tmp_path / "r")
    assert _tool().main(["--card", str(card), str(ref), "--out", str(out)]) == 2
    assert "out of scope" in (out / "report.md").read_text()


def test_tool_checks_every_ref_before_running(tmp_path, monkeypatch):
    tool = _tool()
    ran = []
    monkeypatch.setattr(tool, "run_candidate", lambda *a: ran.append(a) or 0)
    good = make_ref(tmp_path / "good")
    bad = make_ref(tmp_path / "bad", raw=False)
    card = _card(tmp_path / "uc")
    argv = ["--card", str(card), str(good), str(bad), "--out", str(tmp_path / "e")]
    assert tool.main(argv) == 2
    assert ran == []


def test_run_candidate_command(tmp_path, monkeypatch):
    import isabet.cli

    seen = []
    monkeypatch.setattr(isabet.cli, "main", lambda argv: seen.append(argv) or 0)
    ref = make_ref(tmp_path / "r")
    tool = _tool()
    args, run, _ = tool.check_ref(ref)
    run["rules_override"] = {
        "path": "x.json",
        "values": {"timers_s": {"close_eye": 10}},
    }
    out = tmp_path / "out"
    assert tool.run_candidate(ref, args, run, Path("/c/model_card.json"), out) == 0
    (argv,) = seen
    assert argv[:3] == ["run", "--source", "file"]
    assert argv[argv.index("--tip-model") + 1] == "onnx:/c/model_card.json"
    assert argv[argv.index("--events-from") + 1] == str(ref / "frames.jsonl")
    assert argv[argv.index("--audio") + 1] == "none"
    assert argv[argv.index("--out-dir") + 1] == str(out)
    override = Path(argv[argv.index("--rules-override") + 1])
    assert json.loads(override.read_text()) == {"timers_s": {"close_eye": 10}}
