"""Clicked labels as the tip-eval reference (analysis/tip_clicks.py and the
video REFs of tools/tip_eval.py), on synthetic labels, logs and grey videos:
no faces, nothing from a recording."""

import json

import pytest
from isabet.analysis.tip_clicks import (
    ClickRun,
    ClicksError,
    clicks_markdown,
    evaluate_clicks,
    find_clicks,
    read_clicks,
)
from synthetic import write_video
from test_tip_eval import _card, _tool, make_ref

W, H, N = 64, 48, 12  # as synthetic.write_video
MM = 0.5


def ok(frame, x=20, y=10):
    return {
        "frame": frame,
        "status": "ok",
        "tip": [x, y],
        "bottle": [x - 5, y, x + 5, y + 20],
    }


def other(frame, status):
    return {"frame": frame, "status": status, "tip": None, "bottle": None}


def write_clicks(path, labels, **fields):
    """A click file with every top-level field of the labeling tool."""
    video, labeler = path.name.removesuffix(".clicks.json").rsplit(".", 1)
    data = {
        "version": 1,
        "video": f"{video}.mp4",
        "labeler": labeler,
        "fps": 30.0,
        "frames": N,
        "width": W,
        "height": H,
        "keyframe_step": 1,
        "n_keyframes": len(labels),
        "n_labeled": len(labels),
        "labels": labels,
    }
    path.write_text(json.dumps(data | fields))
    return path


def log(tips=None, no_scale=(), n=N):
    """frames.jsonl of a run that never leaves CALIBRATION; {frame: (x, y)}."""
    return [
        {
            "i": i,
            "t_ms": i * 33,
            "state": "CALIBRATION",
            "tip": {"x": tips[i][0], "y": tips[i][1], "score": 0.8}
            if i in (tips or {})
            else None,
            "mm_per_px": None if i in no_scale else MM,
            "alerts": [],
        }
        for i in range(n)
    ]


def run_of(tmp_path, labels, lines, mirrored=False, second=None):
    clicks = [read_clicks(write_clicks(tmp_path / "v.a.clicks.json", labels), "a")]
    if second is not None:
        path = write_clicks(tmp_path / "v.b.clicks.json", second)
        clicks.append(read_clicks(path, "b"))
    return ClickRun("v", clicks, lines, mirrored)


def ev_of(*args, **kw):
    model = {"model": "uc", "version": "0.1.0"}
    return evaluate_clicks([run_of(*args, **kw)], model=model)


def test_measured_without_aiming_and_offset_is_not_removed(tmp_path):
    """The log never reaches AIMING; a constant 12 px (6 mm) offset stays in
    the error and fails the 5 mm median."""
    labels = [ok(i) for i in range(10)]
    ev = ev_of(tmp_path, labels, log({i: (20, 22) for i in range(10)}))
    m = ev["pooled"]
    assert (m["detection"]["n"], m["detection"]["share"]) == (10, 1.0)
    assert m["error"]["px"]["median"] == pytest.approx(12)
    assert m["error"]["mm"]["median"] == pytest.approx(6)
    assert [c["pass"] for c in ev["gate"]["criteria"]] == [True, False, True]
    assert not ev["gate"]["pass"]


def test_matched_by_frame_number_not_order(tmp_path):
    tips = {3: (30, 10), 7: (20, 10)}
    ev = ev_of(tmp_path, [ok(7), ok(3, x=30)], log(tips)[::-1])
    assert ev["pooled"]["error"]["px"]["max"] == 0


def test_statuses(tmp_path):
    labels = [
        ok(0),
        ok(1),
        other(2, "tip_hidden"),
        other(3, "tip_hidden"),
        other(4, "no_bottle"),
        other(5, "skip"),
    ]
    tips = {i: (20, 10) for i in (0, 1, 2, 4, 5, 6)}  # 6 has no label
    ev = ev_of(tmp_path, labels, log(tips))
    m = ev["pooled"]
    assert m["labeled"] == 5
    assert m["detection"] == {"n": 2, "hit": 2, "share": 1.0}
    assert m["false_tips"] == {
        "tip_hidden": {"n": 2, "hit": 1},
        "no_bottle": {"n": 1, "hit": 1},
    }
    assert ev["gate"]["pass"]  # false tips are not in the gate
    assert ev["videos"][0]["labelers"][0]["status"]["skip"] == 1


@pytest.mark.parametrize("hits, passes", [(9, True), (8, False)])
def test_detection_limit(tmp_path, hits, passes):
    labels = [ok(i) for i in range(10)]
    ev = ev_of(tmp_path, labels, log({i: (20, 10) for i in range(hits)}))
    assert ev["gate"]["criteria"][0]["pass"] is passes


def test_p90_limit_is_10_mm(tmp_path):
    tips = {i: (20, 10) for i in range(10)} | {0: (50, 10), 1: (50, 10)}
    ev = ev_of(tmp_path, [ok(i) for i in range(10)], log(tips))
    assert [c["pass"] for c in ev["gate"]["criteria"]] == [True, True, False]


def test_frames_without_scale_are_counted(tmp_path):
    tips = {i: (20, 10) for i in range(3)}
    ev = ev_of(tmp_path, [ok(i) for i in range(4)], log(tips, no_scale=(0, 3)))
    e = ev["pooled"]["error"]
    assert (e["px"]["n"], e["mm"]["n"]) == (3, 2)
    assert (e["no_scale_ok"], e["no_scale_found"]) == (2, 1)
    text = clicks_markdown(ev)
    assert "| ok frames without a scale | 2 |" in text
    assert "| Found tips without a scale (in no mm figure) | 1 of 3 |" in text


def test_no_scale_anywhere_fails_the_gate(tmp_path):
    ev = ev_of(tmp_path, [ok(0)], log({0: (20, 10)}, no_scale=range(N)))
    assert [c["pass"] for c in ev["gate"]["criteria"]] == [True, False, False]


def test_mirrored_run_flips_the_clicks(tmp_path):
    lines = log({0: (W - 1 - 20, 10)})
    ev = ev_of(tmp_path, [ok(0)], lines, mirrored=True)
    assert ev["pooled"]["error"]["px"]["max"] == 0


def test_two_labelers(tmp_path):
    a = [ok(0), ok(1), ok(2), ok(3), other(4, "skip")]
    b = [ok(0, x=24), ok(1, x=24), ok(2, x=28), other(3, "tip_hidden"), ok(4), ok(5)]
    lines = log({i: (20, 10) for i in range(6)}, no_scale=(1,))
    ev = ev_of(tmp_path, a, lines, second=b)
    (d,) = ev["videos"][0]["agreement"]
    assert d["labelers"] == ["a", "b"]
    assert (d["both_labeled"], d["status_differs"]) == (4, 1)
    assert (d["px"]["n"], d["mm"]["n"], d["no_scale"]) == (3, 2, 1)
    assert d["mm"]["median"] == pytest.approx(3)  # 2 mm and 4 mm
    assert d["mm"]["p90"] == pytest.approx(3.8)
    # The gate: 0, 1, 2 once each, 5 from b alone; 3 and 4 differ in status.
    assert ev["pooled"]["detection"]["n"] == 4
    assert ev["pooled"]["status_differs"] == 2
    assert "### a against b" in clicks_markdown(ev)
    json.dumps(ev)


def test_frame_of_two_labelers_counts_once_against_the_mean(tmp_path):
    lines = log({0: (22, 10), 1: (20, 10), 3: (5, 5)})
    a = [ok(0), ok(1), other(2, "skip"), other(3, "tip_hidden")]
    b = [ok(0, x=24), other(1, "tip_hidden"), other(2, "skip"), other(3, "tip_hidden")]
    ev = ev_of(tmp_path, a, lines, second=b)
    m = ev["pooled"]
    assert m["detection"] == {"n": 1, "hit": 1, "share": 1.0}
    assert m["error"]["px"]["max"] == pytest.approx(0)  # the mean of 20 and 24
    assert m["status_differs"] == 1  # both skipping is not a difference
    assert m["false_tips"]["tip_hidden"] == {"n": 1, "hit": 1}
    assert "1 frame(s) left out: their statuses differ" in clicks_markdown(ev)


@pytest.mark.parametrize("without, warns", [(1, False), (2, True)])
def test_warning_when_too_many_frames_have_no_scale(tmp_path, without, warns):
    labels = [ok(i) for i in range(10)]
    tips = {i: (20, 10) for i in range(10)}
    ev = ev_of(tmp_path, labels, log(tips, no_scale=range(without)))
    assert ev["gate"]["pass"]  # a warning, not a criterion
    assert bool(ev["warnings"]) is warns
    assert ("measurement unreliable: 20.0 %" in clicks_markdown(ev)) is warns


def test_labeled_frame_missing_from_the_log(tmp_path):
    with pytest.raises(ClicksError, match="frame 9 is not in"):
        ev_of(tmp_path, [ok(9)], log(n=5))


@pytest.mark.parametrize(
    "labels, message",
    [
        ([ok(N)], "is not in 0..11"),
        ([ok(1), ok(1)], "labeled twice"),
        ([other(0, "maybe")], "status 'maybe'"),
        ([other(0, "ok")], "ok without a tip"),
        ([ok(0, x=W + 1)], "outside"),
        ([{**ok(0), "tip": [1]}], "tip must be 2 numbers"),
        ([{**ok(0), "bottle": [1, 2, 3]}], "bottle must be 4 numbers"),
    ],
)
def test_bad_labels(tmp_path, labels, message):
    path = write_clicks(tmp_path / "v.a.clicks.json", labels)
    with pytest.raises(ClicksError, match=message):
        read_clicks(path, "a")


@pytest.mark.parametrize("name", ["width", "height", "frames"])
def test_video_size_and_frame_count_are_required(tmp_path, name):
    path = write_clicks(tmp_path / "v.a.clicks.json", [], **{name: None})
    with pytest.raises(ClicksError, match=f"no usable `{name}`"):
        read_clicks(path, "a")


def test_file_that_names_another_video_or_labeler_warns(tmp_path):
    path = write_clicks(tmp_path / "v.a.clicks.json", [])
    assert read_clicks(path, "a").warnings == ()
    write_clicks(path, [], video="w.mp4", labeler="b")
    text = " ".join(read_clicks(path, "a").warnings)
    assert "labels video w.mp4" in text and "labeler is b" in text


def test_find_clicks(tmp_path):
    names = ("v.ayse.clicks.json", "v.mp4.can.clicks.json")
    for name in (*names, "v.2.x.clicks.json", "w.ayse.clicks.json"):
        (tmp_path / name).write_text("{}")
    assert {k: p.name for k, p in find_clicks(tmp_path / "v.mp4").items()} == {
        "ayse": names[0],
        "can": names[1],
    }
    (tmp_path / "v.can.clicks.json").write_text("{}")
    with pytest.raises(ClicksError, match="second click file"):
        find_clicks(tmp_path / "v.mp4")


# ---- tools/tip_eval.py ----


@pytest.fixture
def video(tmp_path):
    """A grey video with the clicks of one labeler, and a model card."""
    path = write_video(tmp_path / "v.avi", n=N, size=(W, H))
    write_clicks(tmp_path / "v.a.clicks.json", [ok(i) for i in range(N)])
    _card(tmp_path / "uc")
    return path


def fake_isabet(monkeypatch, *, lines=None, frames=N, tip="onnx:uc-0.1.0"):
    """isabet.cli.main replaced: writes a candidate run without any model."""
    from pathlib import Path

    import isabet.cli

    seen = []

    def main(argv):
        seen.append(argv)
        out = Path(argv[argv.index("--out-dir") + 1])
        info = {"path": argv[argv.index("--video") + 1], "width": W, "height": H}
        info |= {"frames_total": frames, "mirrored": None}
        (out / "run.json").write_text(json.dumps({"video": info}))
        (out / "result.json").write_text(json.dumps({"models": {"tip_detector": tip}}))
        rows = lines if lines is not None else log({i: (20, 12) for i in range(N)})
        (out / "frames.jsonl").write_text("".join(json.dumps(r) + "\n" for r in rows))
        return 0

    monkeypatch.setattr(isabet.cli, "main", main)
    return seen


def argv_for(video, *more):
    root = video.parent
    card = root / "uc" / "model_card.json"
    return ["--card", str(card), str(video), "--out", str(root / "out"), *more]


def test_tool_runs_a_video_against_its_clicks(video, monkeypatch, capsys):
    seen = fake_isabet(monkeypatch)
    assert _tool().main(argv_for(video)) == 0
    (argv,) = seen
    assert argv[:3] == ["run", "--source", "file"]
    assert argv[argv.index("--audio") + 1] == "none"
    assert "--events-from" not in argv
    ev = json.loads((video.parent / "out" / "eval.json").read_text())
    assert ev["schema"] == "tip_eval_clicks/1" and ev["gate"]["pass"]
    assert "PASS  median error mm (raw): 1 <= 5" in capsys.readouterr().out
    # The same run again without running; and a stricter limit.
    assert _tool().main(argv_for(video, "--no-run")) == 0
    assert _tool().main(argv_for(video, "--no-run", "--median-mm-max", "0.5")) == 1
    assert len(seen) == 1


@pytest.mark.parametrize(
    "size, message",
    [
        ({"width": H, "height": W}, "labeled at 48x64, v.avi is 64x48"),
        ({"frames": N + 1}, "labeled on 13 frames, v.avi has 12"),
    ],
)
def test_tool_refuses_clicks_of_another_video(
    video, monkeypatch, capsys, size, message
):
    seen = fake_isabet(monkeypatch)
    write_clicks(video.parent / "v.a.clicks.json", [ok(0)], **size)
    assert _tool().main(argv_for(video)) == 2
    assert message in capsys.readouterr().err
    assert seen == []  # checked before anything runs


def test_tool_refuses_a_run_that_does_not_fit(video, monkeypatch, capsys):
    fake_isabet(monkeypatch, frames=N - 1)
    assert _tool().main(argv_for(video)) == 2
    assert "labeled on 12 frames, the run in" in capsys.readouterr().err
    fake_isabet(monkeypatch, tip="onnx:uc-0.2.0")
    assert _tool().main(argv_for(video)) == 2
    assert "the run used onnx:uc-0.2.0" in capsys.readouterr().err


def test_tool_prints_the_scale_warning(video, monkeypatch, capsys):
    rows = log({i: (20, 10) for i in range(N)}, no_scale=range(3))
    fake_isabet(monkeypatch, lines=rows)
    assert _tool().main(argv_for(video)) == 0
    assert "WARNING: measurement unreliable: 25.0 %" in capsys.readouterr().out


def test_tool_video_without_clicks(video, capsys):
    (video.parent / "v.a.clicks.json").unlink()
    assert _tool().main(argv_for(video)) == 2
    assert "no v.<labeler>.clicks.json" in capsys.readouterr().err


def test_tool_clicks_dir(video, monkeypatch, tmp_path):
    fake_isabet(monkeypatch)
    folder = tmp_path / "labels"
    folder.mkdir()
    (video.parent / "v.a.clicks.json").rename(folder / "v.a.clicks.json")
    assert _tool().main(argv_for(video, "--clicks-dir", str(folder))) == 0


def test_tool_flags_of_the_other_mode_are_refused(video, tmp_path):
    ref = make_ref(tmp_path / "ring")
    for more in ([str(ref)], ["--offset-mm-max", "7"], ["--gate-error", "raw"]):
        with pytest.raises(SystemExit) as e:
            _tool().main(argv_for(video, *more))
        assert e.value.code == 2


def test_tool_default_out_is_not_the_ring_folder(video, monkeypatch, tmp_path):
    fake_isabet(monkeypatch)
    monkeypatch.setenv("ISABET_DATA", str(tmp_path / "data"))
    argv = argv_for(video)
    k = argv.index("--out")
    assert _tool().main(argv[:k] + argv[k + 2 :]) == 0
    out = tmp_path / "data" / "derived" / "eval" / "uc_0.1.0_clicks"
    assert (out / "report.md").is_file()
