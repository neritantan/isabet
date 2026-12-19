"""--tip-model log:<frames.jsonl> (infer/log_tip.py): a demo replay takes the
tips the live run found instead of searching its compressed raw video again.
Synthetic runs only."""

import json

import pytest
from isabet.cli import main
from isabet.contracts import Box, Event, Frame
from isabet.infer.log_tip import log_tip_model
from isabet.pipeline import events_from_frames_log
from test_pipeline import needs_ffmpeg, write_video
from test_replay import RecordAudio, TipAboveLeftEye


def write_log(d, lines, raw=None):
    d.mkdir(exist_ok=True)
    path = d / "frames.jsonl"
    path.write_text("".join(json.dumps(x) + "\n" for x in lines))
    if raw is not None:
        (d / "run.json").write_text(json.dumps({"videos": [raw]}))
    return path


def test_tips_and_p_drop_by_line_index(tmp_path):
    # `i` is ignored: line k is frame k (the --events-from rule).
    lines = [
        {"i": 100, "tip": None},
        {"i": 101, "tip": {"x": 10.0, "y": 20.0, "score": 0.7}, "p_drop": 0.4},
    ]
    model = log_tip_model(write_log(tmp_path / "run", lines))
    img = None
    assert model.detect(Frame(0, 0, img)) == []
    assert model.detect(Frame(1, 33, img)) == [Box(10.0, 20.0, 10.0, 20.0, 0.7, "tip")]
    assert model.p_drop(Frame(1, 33, img), None) == 0.4
    assert model.detect(Frame(5, 0, img)) == []  # past the log
    assert model.name.startswith("log:")


def raw(frames=2, dropped=0):
    return {"file": "raw.mp4", "frames": frames, "dropped": dropped, "error": None}


def test_refuses_dropped_frames_and_a_frame_count_mismatch(tmp_path):
    lines = [{"tip": None}, {"tip": None}]
    with pytest.raises(ValueError, match="2 frame\\(s\\) dropped"):
        log_tip_model(write_log(tmp_path / "a", lines, raw(dropped=2)))
    with pytest.raises(ValueError, match="has 3 frames but frames.jsonl 2 lines"):
        log_tip_model(write_log(tmp_path / "b", lines, raw(frames=3)))
    assert log_tip_model(write_log(tmp_path / "c", lines, raw()))


def test_cli_refuses_a_bad_log(tmp_path, capsys):
    path = write_log(tmp_path / "run", [{"tip": None}], raw(frames=1, dropped=1))
    video = write_video(tmp_path / "v.avi", n=1, size=(64, 48))
    code = main(
        ["run", "--source", "file", "--video", str(video), "--out-dir",
         str(tmp_path / "o"), "--tip-model", f"log:{path}"]
    )  # fmt: skip
    assert code == 2
    assert "dropped" in capsys.readouterr().err


class FadedTip(TipAboveLeftEye):
    """The same tip, lost on frames 8..45 (SETUP, long enough for the sound
    playing before to end): the marker faded by compression."""

    def detect(self, frame):
        return [] if 8 <= frame.idx <= 45 else super().detect(frame)


def run(tmp_path, name, tip_detector, events_by_frame, n=90):
    from isabet import pipeline
    from isabet.guidance.rules import merge_overrides
    from test_session import FAST, RULES, PoseTracker

    video = tmp_path / "raw.avi"
    if not video.exists():
        write_video(video, n=n, size=(800, 600), fps=10.0)
    model = tmp_path / "m.task"
    model.write_bytes(b"x")
    out = tmp_path / name
    pipeline.run_file(
        video,
        out,
        tracker=PoseTracker(),
        model=model,
        mirrored=False,
        tip_detector=tip_detector,
        rules=merge_overrides(RULES, FAST),
        audio=RecordAudio(),
        events_by_frame=events_by_frame,
        log=lambda _: None,
    )
    lines = [json.loads(x) for x in (out / "frames.jsonl").read_text().splitlines()]
    return out / "frames.jsonl", lines


@needs_ffmpeg
def test_replay_with_the_logged_tips_and_events_matches_the_live_run(tmp_path):
    # The "live" run: tips found on every frame, a DROP key press on frame 55.
    live_log, live = run(tmp_path, "live", TipAboveLeftEye(), {55: [Event("DROP", 0)]})
    assert "DROP" in [x["state"] for x in live] and live[-1]["state"] == "RESULT"
    _, replay = run(
        tmp_path, "replay", log_tip_model(live_log), events_from_frames_log(live_log)
    )
    assert len(replay) == len(live)
    for a, b in zip(live, replay, strict=True):
        assert (b["state"], b["alerts"], b["tip"]) == (
            a["state"],
            a["alerts"],
            a["tip"],
        )

    # Searching the faded video again instead: the tip is lost in SETUP, so
    # BOTTLE_NOT_VISIBLE plays, which the live run never did, and AIMING comes
    # late.
    _, faded = run(tmp_path, "faded", FadedTip(), events_from_frames_log(live_log))
    played = {a for x in live for a in x["alerts"]}
    assert "BOTTLE_NOT_VISIBLE" not in played
    assert "BOTTLE_NOT_VISIBLE" in {a for x in faded for a in x["alerts"]}
    first = [
        next(k for k, x in enumerate(r) if x["state"] == "AIMING")
        for r in (live, faded)
    ]
    assert first[1] > first[0]
