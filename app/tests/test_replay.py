"""Demo replay: the guidance overlay on the annotated video, the alert being
spoken, real-time pacing, and --show / --audio speaker in file mode. No test
uses the real speaker or a real window."""

import json

import numpy as np
import pytest
from isabet.cli import main
from isabet.contracts import Box, Event, Point
from isabet.guidance.alerts import Started
from isabet.perception import draw
from isabet.perception.draw import draw_guidance, wrap
from isabet.pipeline import NowSpeaking, Pacer, events_from_frames_log
from test_pipeline import FakeTracker, needs_ffmpeg, write_video


def blank(w=540, h=960):
    return np.full((h, w, 3), 90, np.uint8)


def test_wrap():
    assert wrap("Başını biraz daha geriye yatır.", 12) == [
        "Başını biraz",
        "daha geriye",
        "yatır.",
    ]
    assert wrap("", 10) == []


@pytest.mark.parametrize("font", [True, False], ids=["ttf", "ascii-fallback"])
def test_draw_guidance_marks_state_alert_eyes_and_tip(font, monkeypatch):
    if not font:
        monkeypatch.setattr(draw, "_ttf", lambda _size: None)
    img = blank()
    out = draw_guidance(
        img,
        state="AIMING",
        eyes=(Point(400.0, 500.0), Point(200.0, 500.0)),
        tip=Box(380.0, 300.0, 420.0, 330.0, 0.9, "tip"),
        conditions=("TIP_NOT_OVER_EYE",),
        alert_text="Şişenin ucu gözünün tam üstünde değil.",
        scale=0.5,
    )
    assert out is img
    # Eye centre (scaled by 0.5) is ringed in magenta, the tip box is orange.
    assert (img[250, 200 - 4 : 200 + 5] != 90).any()
    assert (img[150:166, 190] == draw._ORANGE).all(axis=1).any()
    # The alert band darkens the bottom; text is drawn in white inside it.
    bottom = img[-60:]
    assert bottom.mean() < 90
    assert (bottom == 255).all(axis=2).any()
    # The state at the top right.
    assert (img[:60, -220:] != 90).any()


def test_no_alert_no_band():
    img = blank()
    draw_guidance(img, state="SETUP")
    assert (img[-100:] == 90).all()


def test_now_speaking():
    ns = NowSpeaking({"A": 1000, "B": 500}, {"A": "a text", "B": "b text"})
    assert ns.update(0, None) is None
    assert ns.update(100, Started(100, "A")) == "a text"
    assert ns.update(1099, None) == "a text"
    assert ns.update(1100, None) is None  # the sound has ended
    assert ns.update(1200, Started(1200, "A")) == "a text"
    assert ns.update(1300, Started(1300, "B", interrupted="A")) == "b text"
    assert ns.update(1800, None) is None


def test_pacer_holds_frames_to_their_times():
    now = [10.0]
    slept = []

    def sleep(s):
        slept.append(round(s, 3))
        now[0] += s

    p = Pacer(clock=lambda: now[0], sleep=sleep)
    p.wait(5000)  # the first frame starts the clock
    p.wait(5100)
    now[0] += 0.3  # processing fell behind
    p.wait(5200)  # already late: no sleep
    p.wait(5600)  # due at 10.6 s on the recording's clock, now 10.4 s
    assert slept == [0.1, 0.2]


class FakeWindow:
    def __init__(self, quit_after=None):
        self.shown = []
        self.quit_after = quit_after

    def show(self, img):
        self.shown.append(img.shape)
        return ord("q") if len(self.shown) == self.quit_after else -1


class RecordAudio:
    def __init__(self):
        self.played = []

    def play(self, alert_id):
        self.played.append(alert_id)


@needs_ffmpeg
def test_run_file_window_and_pacing(tmp_path, monkeypatch):
    from isabet import pipeline

    waits = []

    class FakePacer:
        def wait(self, t_ms):
            waits.append(t_ms)

    monkeypatch.setattr(pipeline, "Pacer", FakePacer)
    video = write_video(tmp_path / "in.avi", n=10, size=(320, 240))
    model = tmp_path / "m.task"
    model.write_bytes(b"x")
    window = FakeWindow(quit_after=6)
    run = pipeline.run_file(
        video,
        tmp_path / "out",
        tracker=FakeTracker(),
        model=model,
        focal_px=1000,
        window=window,
        realtime=True,
        audio=RecordAudio(),
        log=lambda _: None,
    )
    assert len(window.shown) == 6 and run["frames_processed"] == 6  # q stopped it
    assert len(waits) == 6 and waits == sorted(waits)


@needs_ffmpeg
def test_run_file_not_realtime_by_default(tmp_path, monkeypatch):
    from isabet import pipeline

    monkeypatch.setattr(pipeline, "Pacer", lambda: pytest.fail("paced"))
    video = write_video(tmp_path / "in.avi", n=3, size=(320, 240))
    model = tmp_path / "m.task"
    model.write_bytes(b"x")
    pipeline.run_file(
        video, tmp_path / "o", tracker=FakeTracker(), model=model, log=lambda _: None
    )


def test_cli_file_mode_speaker_and_show(tmp_path, monkeypatch):
    """--audio speaker and --show reach run_file as SpeakerAudio, a window and
    realtime; nothing real is opened."""
    import contextlib

    import isabet.io.audio
    import isabet.io.window
    import isabet.perception.face
    import isabet.pipeline

    got = {}

    class Speaker:
        pass

    monkeypatch.setattr(isabet.io.audio, "SpeakerAudio", Speaker)
    monkeypatch.setattr(isabet.io.window, "has_display", lambda: True)
    monkeypatch.setattr(isabet.io.window, "Window", lambda name: FakeWindowCM())
    monkeypatch.setattr(
        isabet.perception.face,
        "FaceLandmarkerVideo",
        lambda _m: contextlib.nullcontext("tracker"),
    )
    monkeypatch.setattr(isabet.pipeline, "run_file", lambda *a, **kw: got.update(kw))

    class FakeWindowCM(FakeWindow):
        closed = False

        def close(self):
            FakeWindowCM.closed = True

    argv = ["run", "--source", "file", "--video", "v.mp4", "--out-dir", str(tmp_path)]
    assert main([*argv, "--audio", "speaker"]) == 0
    assert isinstance(got["audio"], Speaker) and got["realtime"] is True
    assert got["window"] is None
    assert main([*argv, "--audio", "none", "--show"]) == 0
    assert got["window"] is not None and got["realtime"] is True
    assert FakeWindowCM.closed
    assert main(argv) == 0
    assert got["realtime"] is False and got["window"] is None


# ---- --events-from: the live run's key-press DROP, replayed ----


def _live_log(path, n, drop_at):
    """A live run's frames.jsonl: line k <-> raw.mp4 frame k; a DROP key press
    logged on line `drop_at` (live clock times differ from the replay's)."""
    with path.open("w") as f:
        for k in range(n):
            events = (
                [{"kind": "DROP", "t_ms": 987654, "p": None}] if k == drop_at else []
            )
            f.write(json.dumps({"i": k, "t_ms": 900000 + k, "events": events}) + "\n")
    return path


def test_events_from_frames_log(tmp_path):
    log = _live_log(tmp_path / "frames.jsonl", 5, drop_at=3)
    assert events_from_frames_log(log) == {3: [Event("DROP", 987654, None)]}


class TipAboveLeftEye:
    """A tip 30 mm above the synthetic face's left eye on every frame."""

    name = "fake-tip"

    def detect(self, frame):
        from test_session import LEFT_EYE, RULES

        mm = RULES["measures"]["iris_diameter_mm"] / 40  # face_points: 40 px iris
        x, y = LEFT_EYE[0], LEFT_EYE[1] - 30 / mm
        return [Box(x - 5, y - 5, x + 5, y + 5, 0.9, "tip")]


def _replay(tmp_path, events_by_frame, n=60, window=None):
    from isabet import pipeline
    from isabet.guidance.rules import merge_overrides
    from test_session import FAST, RULES, PoseTracker

    video = write_video(tmp_path / "raw.avi", n=n, size=(800, 600), fps=10.0)
    model = tmp_path / "m.task"
    model.write_bytes(b"x")
    out = tmp_path / "replay"
    pipeline.run_file(
        video,
        out,
        tracker=PoseTracker(),
        model=model,
        mirrored=False,
        tip_detector=TipAboveLeftEye(),
        rules=merge_overrides(RULES, FAST),
        audio=RecordAudio(),
        window=window,
        events_by_frame=events_by_frame,
        log=lambda _: None,
    )
    lines = [json.loads(x) for x in (out / "frames.jsonl").read_text().splitlines()]
    return lines, json.loads((out / "result.json").read_text())


@needs_ffmpeg
def test_live_drop_is_replayed_on_the_same_frame_and_reaches_result(tmp_path):
    drop_at = 25  # 2.5 s: calibrated, tip over the eye, AIMING
    log = _live_log(tmp_path / "frames.jsonl", 60, drop_at)
    lines, result = _replay(tmp_path, events_from_frames_log(log))
    assert lines[drop_at - 1]["state"] == "AIMING"
    assert lines[drop_at]["events"] == [
        {"kind": "DROP", "t_ms": lines[drop_at]["t_ms"], "p": None}
    ]  # same frame, re-timed to the replay's clock
    assert all(not x["events"] for k, x in enumerate(lines) if k != drop_at)
    states = [x["state"] for x in lines]
    assert states[drop_at] == "DROP"
    assert "EYE_CLOSED" in states and states[-1] == "RESULT"
    assert result["drop_count"] == 1 and result["eye"] == "left"


@needs_ffmpeg
def test_events_after_the_video_are_reported(tmp_path):
    from isabet import pipeline

    logged = []
    video = write_video(tmp_path / "v.avi", n=3, size=(320, 240))
    model = tmp_path / "m.task"
    model.write_bytes(b"x")
    pipeline.run_file(
        video,
        tmp_path / "o",
        tracker=FakeTracker(),
        model=model,
        events_by_frame={1: [Event("DROP", 0)], 7: [Event("DROP", 0)]},
        log=logged.append,
    )
    assert any("1 frame(s) with events after the last frame" in s for s in logged)


@needs_ffmpeg
def test_without_the_events_the_replay_stays_in_aiming(tmp_path):
    # The bug: the key-press DROP was lost and the session never left AIMING.
    lines, result = _replay(tmp_path, None)
    assert lines[-1]["state"] == "AIMING" and result["drop_count"] == 0


@needs_ffmpeg
def test_d_key_in_the_window_adds_a_drop(tmp_path):
    class PressD(FakeWindow):
        def show(self, img):
            super().show(img)
            return ord("d") if len(self.shown) == 25 else -1

    lines, result = _replay(tmp_path, None, window=PressD())
    assert lines[25]["events"][0]["kind"] == "DROP"  # the frame after the key
    assert lines[-1]["state"] == "RESULT" and result["drop_count"] == 1


def test_cli_events_from(tmp_path, monkeypatch):
    import contextlib

    import isabet.perception.face
    import isabet.pipeline

    got = {}
    monkeypatch.setattr(
        isabet.perception.face,
        "FaceLandmarkerVideo",
        lambda _m: contextlib.nullcontext("tracker"),
    )
    monkeypatch.setattr(isabet.pipeline, "run_file", lambda *a, **kw: got.update(kw))
    log = _live_log(tmp_path / "frames.jsonl", 4, drop_at=2)
    argv = ["run", "--source", "file", "--video", "v.mp4", "--out-dir", str(tmp_path)]
    assert main([*argv, "--events-from", str(log)]) == 0
    assert got["events_by_frame"] == {2: [Event("DROP", 987654, None)]}
    assert main([*argv, "--events-from", str(tmp_path / "none.jsonl")]) == 2
    bad = tmp_path / "bad.jsonl"
    bad.write_text("not json\n")
    assert main([*argv, "--events-from", str(bad)]) == 2
