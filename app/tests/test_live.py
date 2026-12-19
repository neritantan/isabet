"""Live mode without camera, window or speaker: fake sources, synthetic faces."""

from __future__ import annotations

import json
import os
import signal
from datetime import datetime
from pathlib import Path
from typing import ClassVar

import numpy as np
import pytest
from isabet import live
from isabet.cli import main
from isabet.contracts import Box, Frame
from isabet.guidance.alerts import Started
from isabet.io.audio import SpeakerAudio, read_wav
from isabet.io.camera import CameraInfo
from isabet.io.video_writer import RecordingReport
from isabet.io.window import NO_KEY, has_display
from isabet.live import (
    KEY_SPACE,
    FpsMeter,
    draw_disconnected,
    draw_live,
    eye_boxes,
    play_started,
    run_live,
)
from isabet.paths import SHARED, load_alerts, load_rules
from isabet.perception.face import FaceResult
from isabet.pipeline import Focal
from synthetic import face_points

W, H = 1080, 1920  # scrcpy normal mode: portrait, upright


class FakeCamera:
    """`n` frames 33 ms apart (or at the given times); can raise Ctrl+C."""

    def __init__(self, n=20, times=None, interrupt_at=None, size=(W, H), fail_at=None):
        self.times = list(times) if times is not None else [33 * k for k in range(n)]
        self.interrupt_at = interrupt_at
        self.fail_at = fail_at
        self.size = size
        self.opened = self.closed = False

    def open(self):
        self.opened = True
        return CameraInfo(self.size[0], self.size[1], 30.0, "YU12", "MJPG")

    def frames(self):
        img = np.zeros((self.size[1], self.size[0], 3), np.uint8)
        for k, t in enumerate(self.times):
            if k == self.interrupt_at:
                raise KeyboardInterrupt
            if k == self.fail_at:
                raise OSError("device lost")
            yield Frame(idx=k, t_ms=t, bgr=img)

    def close(self):
        self.closed = True


class FaceTracker:
    """Always the same synthetic face; records the times it was given."""

    def __init__(self, face=True):
        self.face = face
        self.t = []

    def detect(self, bgr, t_ms):
        self.t.append(t_ms)
        if not self.face:
            return None
        return FaceResult(points=face_points(), blendshapes={}, matrix=None)


class FakeAudio:
    def __init__(self):
        self.calls = []

    def play(self, alert_id):
        self.calls.append(("play", alert_id))

    def stop(self):
        self.calls.append(("stop",))


class FakeWindow:
    """Returns `keys[k]` after showing frame k."""

    def __init__(self, keys=None):
        self.keys = dict(keys or {})
        self.shown = []
        self.images = []
        self.closed = False

    def show(self, img):
        k = len(self.shown)
        self.shown.append(img.shape)
        self.images.append(img)
        return self.keys.get(k, NO_KEY)

    def close(self):
        self.closed = True


class FakeRecorder:
    """Stands in for RecordingWriter: keeps the frames it is given."""

    made: ClassVar[list[FakeRecorder]] = []
    error_for: ClassVar[dict[str, str]] = {}  # stem name -> error at close
    codec = "h264"
    dropped = 0

    def __init__(self, stem, width, height, fps):
        self.stem, self.size, self.fps = stem, (width, height), fps
        self.path = stem.with_suffix(".mp4")
        self.images = []
        self.closed = False
        self.error = FakeRecorder.error_for.get(stem.name)
        FakeRecorder.made.append(self)

    @property
    def frames(self):
        return len(self.images)

    def write(self, bgr):
        self.images.append(bgr)

    def close(self):
        self.closed = True
        n = len(self.images)
        return RecordingReport(self.path, "h264", n, 0, n / 30, 1000, self.error)


class FixedTip:
    name = "fixed"

    def detect(self, frame):
        return [Box(520, 200, 540, 220, 0.9, "tip")]


@pytest.fixture
def model(tmp_path):
    p = tmp_path / "face_landmarker.task"
    p.write_bytes(b"not a real model")
    return p


@pytest.fixture(autouse=True)
def _fresh_recorders():
    FakeRecorder.made.clear()
    FakeRecorder.error_for.clear()


def _run(tmp_path, model, camera=None, **kw):
    out = tmp_path / "live"
    kw.setdefault("tracker", FaceTracker())
    kw.setdefault("log", lambda _s: None)
    kw.setdefault("disconnect_hold_s", 0)
    kw.setdefault("recorder", FakeRecorder)
    summary = run_live(
        camera or FakeCamera(),
        out,
        model=model,
        focal=Focal(1360.7, "cli"),
        device="/dev/video10",
        **kw,
    )
    lines = [json.loads(x) for x in (out / "frames.jsonl").read_text().splitlines()]
    return summary, out, lines


# --- files ---------------------------------------------------------------------


def test_writes_schema_valid_files(tmp_path, model, schema_errors):
    cam = FakeCamera(n=10)
    summary, out, lines = _run(tmp_path, model, cam)
    assert cam.opened and cam.closed
    assert summary.frames == 10 and summary.faces == 10
    assert len(lines) == 10
    for line in lines:
        assert schema_errors("frame_log", line) == []
    run = json.loads((out / "run.json").read_text())
    assert schema_errors("run", run) == []
    assert run["video"]["path"] == "/dev/video10"
    assert (run["video"]["width"], run["video"]["height"]) == (W, H)
    assert run["video"]["mirrored"] is False
    assert run["video"]["mirror_source"] == "camera"
    assert run["timestamps"] == {"source": "camera", "fixes": 0}
    assert (run["f_px"], run["f_source"]) == (1360.7, "cli")
    assert (run["frames_processed"], run["faces_found"]) == (10, 10)
    result = json.loads((out / "result.json").read_text())
    assert schema_errors("session_result", result) == []


def test_frames_processed_with_distance_from_f_px(tmp_path, model):
    _summary, _out, lines = _run(tmp_path, model)
    iris_mm = load_rules()["measures"]["iris_diameter_mm"]
    assert lines[0]["dist_mm"] == pytest.approx(1360.7 * iris_mm / 40.0, rel=0.01)


def test_times_that_do_not_increase_are_fixed(tmp_path, model):
    tracker = FaceTracker()
    cam = FakeCamera(times=[0, 33, 33, 66, 60, 100])
    _summary, out, lines = _run(tmp_path, model, cam, tracker=tracker)
    assert tracker.t == [0, 33, 34, 66, 67, 100]
    assert [x["t_ms"] for x in lines] == tracker.t
    assert json.loads((out / "run.json").read_text())["timestamps"]["fixes"] == 2


def test_ctrl_c_still_writes_the_files(tmp_path, model):
    cam = FakeCamera(n=10, interrupt_at=4)
    summary, out, lines = _run(tmp_path, model, cam)
    assert summary.frames == len(lines) == 4
    assert cam.closed
    assert (out / "run.json").is_file() and (out / "result.json").is_file()
    assert _stop(out) == {"reason": "interrupted", "detail": None}


def test_max_frames(tmp_path, model):
    summary, out, lines = _run(tmp_path, model, FakeCamera(n=10), max_frames=3)
    assert summary.frames == len(lines) == 3
    assert _stop(out) == {"reason": "max_frames", "detail": None}


# --- saved video --------------------------------------------------------------------


def _validate_run(run):
    from jsonschema import Draft202012Validator

    Draft202012Validator(
        json.loads((SHARED / "contracts" / "run.schema.json").read_text())
    ).validate(run)


class InterruptingRecorder(FakeRecorder):
    """Gets a second Ctrl+C (a real SIGINT) while its video is closing, and
    keeps what the run folder held at that moment."""

    seen: ClassVar[dict[str, object]] = {}

    def close(self):
        out = self.stem.parent
        InterruptingRecorder.seen[self.stem.name] = {
            "run": json.loads((out / "run.json").read_text()),
            "result": (out / "result.json").exists(),
            "lines": len((out / "frames.jsonl").read_text().splitlines()),
        }
        os.kill(os.getpid(), signal.SIGINT)
        return super().close()


def test_a_second_ctrl_c_during_shutdown_keeps_all_files(tmp_path, model):
    InterruptingRecorder.seen = {}
    logs = []
    before = signal.getsignal(signal.SIGINT)
    summary, out, lines = _run(
        tmp_path,
        model,
        FakeCamera(n=10, interrupt_at=4),  # the first Ctrl+C
        recorder=InterruptingRecorder,
        log=logs.append,
    )
    assert summary.stop_reason == "interrupted" and len(lines) == 4
    assert logs.count(live.SHUTTING_DOWN) == 2  # one per video close
    assert any(x.startswith("done: 4 frames") for x in logs)
    assert signal.getsignal(signal.SIGINT) is before  # Ctrl+C works again
    run = json.loads((out / "run.json").read_text())
    assert run["stop"] == {"reason": "interrupted", "detail": None}
    assert [(v["file"], v["frames"], v["error"]) for v in run["videos"]] == [
        ("raw.mp4", 4, None),
        ("annotated.mp4", 4, None),
    ]
    assert json.loads((out / "result.json").read_text())["drop_count"] == 0


def test_results_are_written_before_the_videos_are_closed(tmp_path, model):
    InterruptingRecorder.seen = {}
    _run(
        tmp_path, model, FakeCamera(n=10, interrupt_at=4), recorder=InterruptingRecorder
    )
    seen = InterruptingRecorder.seen["raw"]
    assert seen["result"] and seen["lines"] == 4  # frames.jsonl flushed
    assert seen["run"]["stop"]["reason"] == "interrupted"
    # if the video close were cut short, run.json would say so
    assert [(v["file"], v["frames"], v["error"]) for v in seen["run"]["videos"]] == [
        ("raw.mp4", 4, live.NOT_FINALISED),
        ("annotated.mp4", 4, live.NOT_FINALISED),
    ]
    _validate_run(seen["run"])


def test_saves_raw_and_annotated_video_by_default(tmp_path, model):
    logs = []
    summary, out, lines = _run(tmp_path, model, FakeCamera(n=5), log=logs.append)
    raw, ann = FakeRecorder.made
    assert (raw.stem, ann.stem) == (out / "raw", out / "annotated")
    assert raw.size == (W, H) and ann.size == (540, 960)
    assert raw.frames == ann.frames == len(lines) == 5
    assert raw.images[0].shape == (H, W, 3)  # as received, not scaled
    assert raw.closed and ann.closed
    assert [r.frames for r in summary.videos] == [5, 5]
    assert any(x.startswith("saved raw.mp4: 5 frames") for x in logs)


def test_no_save_video(tmp_path, model):
    summary, _out, _lines = _run(tmp_path, model, save_video=False)
    assert FakeRecorder.made == [] and summary.videos == []


def test_annotated_video_is_the_window_image(tmp_path, model):
    window = FakeWindow()
    _run(tmp_path, model, FakeCamera(n=3), window=window)
    ann = FakeRecorder.made[1]
    assert all(
        np.array_equal(a, b) for a, b in zip(ann.images, window.images[:3], strict=True)
    )


def _frame_output():
    from isabet.contracts import FrameMeasures
    from isabet.guidance.state import State, Step
    from isabet.pipeline import FrameOutput

    return FrameOutput(
        FrameMeasures(0, 0, False), None, None, None, (), Step(0, State.SETUP), None
    )


def test_rec_mark_only_while_recording():
    out = _frame_output()
    bgr = np.zeros((H, W, 3), np.uint8)
    plain = draw_live(bgr, out, fps=30, f_source="cli")
    rec = draw_live(bgr, out, fps=30, f_source="cli", recording=True)
    top_right = (slice(0, 30), slice(470, 540))
    assert not np.array_equal(plain[top_right], rec[top_right])
    assert (rec[top_right][..., 2] > 200).any()  # red


def test_cli_no_save_video_flag():
    from isabet.cli import build_parser

    args = build_parser().parse_args(["run", "--source", "camera", "--no-save-video"])
    assert args.save_video is False
    args = build_parser().parse_args(["run", "--source", "camera"])
    assert args.save_video is True


def test_run_json_lists_the_videos(tmp_path, model, schema_errors):
    _summary, out, _lines = _run(tmp_path, model, FakeCamera(n=4))
    run = json.loads((out / "run.json").read_text())
    assert schema_errors("run", run) == []
    assert run["videos"] == [
        {"file": f, "codec": "h264", "frames": 4, "dropped": 0, "size_bytes": 1000,
         "error": None}
        for f in ("raw.mp4", "annotated.mp4")
    ]  # fmt: skip
    _s, out2, _l = _run(tmp_path / "b", model, save_video=False)
    assert "videos" not in json.loads((out2 / "run.json").read_text())


def test_encoder_error_is_reported_at_once(tmp_path, model, schema_errors):
    FakeRecorder.error_for["raw"] = "OSError: ffmpeg exited with 1 while writing"
    logs = []
    _summary, out, _lines = _run(tmp_path, model, FakeCamera(n=4), log=logs.append)
    run = json.loads((out / "run.json").read_text())
    assert schema_errors("run", run) == []
    assert run["videos"][0]["error"] == "OSError: ffmpeg exited with 1 while writing"
    assert run["videos"][1]["error"] is None
    assert any("ERROR: OSError: ffmpeg exited" in x for x in logs)
    assert any(x.startswith("WARNING: raw.mp4 may be incomplete") for x in logs)


class ExplodingCloseRecorder(FakeRecorder):
    def close(self):
        self.closed = True
        raise RuntimeError("boom")


def test_one_failing_close_does_not_stop_the_others(tmp_path, model):
    made = []

    def recorder(stem, *a):
        cls = ExplodingCloseRecorder if stem.name == "raw" else FakeRecorder
        made.append(cls(stem, *a))
        return made[-1]

    summary, out, _lines = _run(tmp_path, model, FakeCamera(n=3), recorder=recorder)
    assert all(r.closed for r in made)
    assert summary.videos[0].error == "RuntimeError: boom"
    assert summary.videos[1].error is None and summary.videos[1].frames == 3
    assert (out / "run.json").is_file()


@pytest.mark.parametrize("how", ["error", "ctrl_c"])
def test_writers_are_closed_when_the_run_breaks(tmp_path, model, how):
    cam = (
        FakeCamera(n=10, fail_at=4)
        if how == "error"
        else FakeCamera(n=10, interrupt_at=4)
    )
    summary, out, _lines = _run(tmp_path, model, cam)
    assert [r.closed for r in FakeRecorder.made] == [True, True]
    assert [v.frames for v in summary.videos] == [4, 4]
    assert len(json.loads((out / "run.json").read_text())["videos"]) == 2


def test_a_writer_that_cannot_start_is_an_error(tmp_path, model):
    def recorder(stem, *a):
        if stem.name == "annotated":
            raise OSError("no space left")
        return FakeRecorder(stem, *a)

    summary, out, lines = _run(tmp_path, model, FakeCamera(n=3), recorder=recorder)
    assert summary.stop_reason == "error" and "no space left" in summary.stop_detail
    assert FakeRecorder.made[0].closed  # the raw writer already made is finished
    assert (out / "run.json").is_file() and lines == []


# --- why the run stopped ------------------------------------------------------------


def _stop(out):
    return json.loads((out / "run.json").read_text())["stop"]


def test_camera_end_is_reported_and_shown(tmp_path, model, schema_errors):
    logs = []
    window = FakeWindow()
    summary, out, lines = _run(
        tmp_path, model, FakeCamera(n=8), window=window, log=logs.append
    )
    assert summary.stop_reason == "camera_ended"
    assert _stop(out) == {"reason": "camera_ended", "detail": None}
    assert schema_errors("run", json.loads((out / "run.json").read_text())) == []
    assert "stopped: camera_ended" in logs
    # 8 frames, then the "camera disconnected" image over the last frame.
    assert len(window.images) == 9 and window.closed
    assert window.images[-1].shape == window.images[-2].shape
    assert not np.array_equal(window.images[-1], window.images[-2])
    assert len(lines) == 8 and (out / "result.json").is_file()


def test_disconnect_screen_without_any_frame():
    img = draw_disconnected(None)
    assert img.shape[1] == 540 and img.any()


def test_disconnect_screen_closes_on_a_key(tmp_path, model):
    window = FakeWindow({3: ord("x")})  # a key on the disconnect screen
    _run(tmp_path, model, FakeCamera(n=3), window=window, disconnect_hold_s=60)
    assert len(window.images) == 4  # did not wait 60 s


def test_error_keeps_what_ran(tmp_path, model, schema_errors):
    logs = []
    summary, out, lines = _run(
        tmp_path, model, FakeCamera(n=10, fail_at=5), log=logs.append
    )
    assert summary.frames == len(lines) == 5
    assert _stop(out) == {"reason": "error", "detail": "OSError: device lost"}
    assert schema_errors("run", json.loads((out / "run.json").read_text())) == []
    assert (out / "result.json").is_file()
    assert "stopped: error (OSError: device lost)" in logs


# --- states, alerts and sound ------------------------------------------------------


def test_no_face_plays_an_alert_and_logs_it(tmp_path, model):
    audio = FakeAudio()
    summary, _out, lines = _run(
        tmp_path, model, FakeCamera(n=90), tracker=FaceTracker(face=False), audio=audio
    )
    played = [c[1] for c in audio.calls if c[0] == "play"]
    assert played, "a session without a face must ask for the face"
    assert played == summary.alerts
    assert [a for x in lines for a in x["alerts"]] == played
    assert audio.calls[-1] == ("stop",)  # silence at the end
    assert summary.states[0] == lines[0]["state"]


def test_tip_model_output_is_logged(tmp_path, model):
    _summary, _out, lines = _run(tmp_path, model, tip_detector=FixedTip())
    assert lines[0]["tip"] == {"x": 530.0, "y": 210.0, "score": 0.9}


def test_interrupting_alert_stops_the_playing_sound_first():
    audio = FakeAudio()
    play_started(audio, Started(0, "FACE_NOT_VISIBLE"))
    play_started(audio, Started(500, "TIP_TOO_CLOSE", interrupted="FACE_NOT_VISIBLE"))
    assert audio.calls == [
        ("play", "FACE_NOT_VISIBLE"),
        ("stop",),
        ("play", "TIP_TOO_CLOSE"),
    ]


# --- keys --------------------------------------------------------------------------


def test_space_gives_a_drop_event_on_the_next_frame(tmp_path, model):
    window = FakeWindow({3: KEY_SPACE})
    _summary, _out, lines = _run(tmp_path, model, window=window)
    assert [(e["kind"], e["t_ms"]) for e in lines[4]["events"]] == [
        ("DROP", lines[4]["t_ms"])
    ]
    assert all(x["events"] == [] for i, x in enumerate(lines) if i != 4)
    assert window.closed


def test_q_quits(tmp_path, model):
    window = FakeWindow({5: ord("q")})
    summary, out, lines = _run(tmp_path, model, window=window)
    assert summary.frames == len(lines) == 6
    assert _stop(out) == {"reason": "q_pressed", "detail": None}
    assert len(window.images) == 6  # no disconnect screen after q


def test_r_restarts_the_session(tmp_path, model, schema_errors):
    summary, out, lines = _run(
        tmp_path, model, window=FakeWindow({4: ord("r"), 9: ord("r")})
    )
    assert summary.restarts == 2
    assert summary.frames == len(lines) == 20  # one frames.jsonl for the whole run
    for name in ("result_1.json", "result_2.json", "result.json"):
        assert (
            schema_errors("session_result", json.loads((out / name).read_text())) == []
        )


def test_window_gets_a_scaled_frame(tmp_path, model):
    window = FakeWindow()
    _run(tmp_path, model, FakeCamera(n=2), window=window)
    # two frames, then the disconnect screen at the same size
    assert window.shown == [(960, 540, 3)] * 3


# --- drawing -------------------------------------------------------------------------


def test_draw_live_with_and_without_a_face():
    from isabet.contracts import FrameMeasures, Point
    from isabet.guidance.state import State, Step
    from isabet.pipeline import FrameOutput

    bgr = np.zeros((H, W, 3), np.uint8)
    m = FrameMeasures(0, 0, True, eye_l=Point(500, 400), eye_r=Point(300, 400))
    out = FrameOutput(
        m,
        face_points(),
        Box(520, 200, 540, 220, 0.9, "tip"),
        None,
        (),
        Step(0, State.SETUP, ("BOTTLE_NOT_VISIBLE",)),
        Started(0, "BOTTLE_NOT_VISIBLE"),
    )
    img = draw_live(bgr, out, fps=29.9, f_source="cli")
    assert img.shape == (960, 540, 3)
    assert img.any()
    empty = FrameOutput(
        FrameMeasures(0, 0, False), None, None, None, (), Step(0, State.SETUP), None
    )
    assert draw_live(bgr, empty, fps=0.0, f_source="none").shape == (960, 540, 3)


def test_eye_boxes_surround_the_eyes():
    (r, l) = eye_boxes(face_points())
    assert r[0] < 300 - 15 < 300 + 15 < r[2]  # right eye at x=300, 30 px wide
    assert l[0] < 500 - 15 < 500 + 15 < l[2]
    assert r[1] < 400 < r[3]


def test_fps_meter():
    meter = FpsMeter(window=5)
    fps = [meter.update(t) for t in range(0, 400, 40)]
    assert fps[0] == 0.0
    assert fps[-1] == pytest.approx(25.0)


# --- audio and window ------------------------------------------------------------


class FakeBackend:
    def __init__(self):
        self.calls = []

    def play(self, data, samplerate):
        self.calls.append(("play", len(data), samplerate))

    def stop(self):
        self.calls.append(("stop",))


def test_speaker_plays_the_alert_wav():
    backend = FakeBackend()
    audio = SpeakerAudio(backend=backend)
    alert = load_alerts()[0]
    data, rate = read_wav(SHARED / "audio" / load_rules()["language"] / alert["audio"])
    audio.play(alert["id"])
    audio.stop()
    assert backend.calls == [("play", len(data), rate), ("stop",)]
    assert set(audio.sounds) == {a["id"] for a in load_alerts()}


def test_read_wav_rejects_stereo(tmp_path):
    import wave

    p = tmp_path / "x.wav"
    with wave.open(str(p), "wb") as w:
        w.setnchannels(2)
        w.setsampwidth(2)
        w.setframerate(16000)
        w.writeframes(b"\0" * 400)
    with pytest.raises(ValueError):
        read_wav(p)


def test_has_display(monkeypatch):
    monkeypatch.delenv("DISPLAY", raising=False)
    monkeypatch.delenv("WAYLAND_DISPLAY", raising=False)
    assert not has_display()
    monkeypatch.setenv("DISPLAY", ":0")
    assert has_display()


# --- CLI -----------------------------------------------------------------------------


def test_default_out_dir(monkeypatch, tmp_path):
    monkeypatch.setenv("ISABET_DATA", str(tmp_path))
    d = live.default_out_dir(datetime(2026, 12, 19, 15, 4, 5))
    assert d == tmp_path / "derived" / "live_20261219_150405"


def test_cli_camera_goes_to_live_mode(monkeypatch):
    seen = []
    monkeypatch.setattr(live, "cmd_live", lambda args: seen.append(args) or 0)
    argv = ["run", "--source", "camera", "--out-dir", "o", "--focal-px", "1000"]
    assert main(argv) == 0
    (args,) = seen
    assert (args.out_dir, args.focal_px) == ("o", 1000.0)


@pytest.mark.parametrize(
    ("extra", "message"),
    [
        (["--video", "x.mp4"], "takes no --video"),
        (["--mirrored", "true"], "not mirrored"),
        (["--tip-model", "scripted:x.json"], "not available in live mode"),
        (["--tip-model", "fake-marker:missing.json"], "isabet run"),
    ],
)
def test_cli_camera_rejects_before_opening_the_camera(extra, message, capsys):
    assert main(["run", "--source", "camera", *extra]) == 2
    assert message in capsys.readouterr().err


# --- make demo -----------------------------------------------------------------------


def test_make_demo_runs_live_without_video_and_with_the_red_preset():
    import shlex
    import shutil
    import subprocess

    from isabet.cli import build_parser
    from isabet.guidance.rules import load_rules_override
    from isabet.infer.fake_marker import MarkerSettings
    from isabet.paths import REPO

    if shutil.which("make") is None:
        pytest.skip("no make")
    printed = subprocess.run(
        ["make", "-n", "--no-print-directory", "demo"],
        cwd=REPO,
        capture_output=True,
        text=True,
        check=True,
    ).stdout
    lines = printed.replace("\\\n", " ").splitlines()  # join continued lines
    (cmd,) = [x for x in lines if "isabet run" in x]
    words = shlex.split(cmd)
    args = build_parser().parse_args(words[words.index("isabet") + 1 :])
    assert (args.source, args.show, args.audio) == ("camera", True, "speaker")
    assert args.save_video is False
    assert args.tip_model == "fake-marker:red"
    assert args.rules_override == "shared/rules/demo.json"
    rules, override = load_rules_override(str(REPO / args.rules_override))
    assert override is not None and rules["timers_s"]["close_eye"] == 10
    tip, name = live._tip_model(args.tip_model)  # the preset resolves
    assert name == "fake-marker"
    assert tip.s == MarkerSettings.from_file(Path("red"))


def test_demo_checklist_has_the_privacy_line():
    from isabet.paths import REPO

    text = (REPO / "docs" / "demo.md").read_text(encoding="utf-8")
    assert "video saving off, or consent from everyone in view" in text


def test_demo_args_hold_no_live_only_flags():
    """make demo-replay (file mode) reuses DEMO_ARGS: they must parse there too."""
    import shlex
    import shutil
    import subprocess

    from isabet.cli import build_parser
    from isabet.paths import REPO

    if shutil.which("make") is None:
        pytest.skip("no make")
    value = subprocess.run(
        ["make", "-s", "--no-print-directory", "--eval=print-demo-args: ; @echo $(DEMO_ARGS)",
         "print-demo-args"],
        cwd=REPO, capture_output=True, text=True, check=True,
    ).stdout.strip()  # fmt: skip
    words = shlex.split(value)
    assert words == [
        "--tip-model", "fake-marker:red", "--rules-override", "shared/rules/demo.json"
    ]  # fmt: skip
    args = build_parser().parse_args(
        ["run", "--source", "file", "--video", "x.mp4", *words]
    )
    assert args.save_video is True  # no --no-save-video in DEMO_ARGS
