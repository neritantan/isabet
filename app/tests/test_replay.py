"""Demo replay: the guidance overlay on the annotated video, the alert being
spoken, real-time pacing, and --show / --audio speaker in file mode. No test
uses the real speaker or a real window."""

import numpy as np
import pytest
from isabet.cli import main
from isabet.contracts import Box, Point
from isabet.guidance.alerts import Started
from isabet.perception import draw
from isabet.perception.draw import draw_guidance, wrap
from isabet.pipeline import NowSpeaking, Pacer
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
