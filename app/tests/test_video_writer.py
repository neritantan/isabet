"""RecordingWriter: H.264 through ffmpeg on a background thread, MJPG fallback."""

from __future__ import annotations

import json
import shutil
import subprocess
import threading
import time

import cv2
import numpy as np
import pytest
from isabet.io import video_writer
from isabet.io.video_writer import (
    DIAGNOSIS_QUALITY,
    REVIEW_QUALITY,
    RecordingWriter,
)

needs_ffmpeg = pytest.mark.skipif(shutil.which("ffmpeg") is None, reason="no ffmpeg")


def _frames(n, w=64, h=48):
    for k in range(n):
        img = np.zeros((h, w, 3), np.uint8)
        img[:, : (k * 7) % w] = (0, 200, 0)
        yield img


def _count(path):
    cap = cv2.VideoCapture(str(path))
    n = 0
    while cap.read()[0]:
        n += 1
    cap.release()
    return n


@needs_ffmpeg
def test_writes_h264_mp4(tmp_path):
    w = RecordingWriter(tmp_path / "raw", 64, 48, 30.0)
    for img in _frames(20):
        w.write(img)
    rep = w.close()
    assert rep.path == tmp_path / "raw.mp4" and w.error is None
    assert (rep.frames, rep.dropped) == (20, 0)
    assert rep.seconds == pytest.approx(20 / 30)
    assert rep.size_bytes == rep.path.stat().st_size > 0
    assert rep.mb_per_min > 0
    assert _count(rep.path) == 20
    assert "raw.mp4: 20 frames, 0 dropped" in rep.line()


def _pix_fmt(path):
    out = subprocess.run(
        ["ffprobe", "-v", "error", "-select_streams", "v:0",
         "-show_entries", "stream=pix_fmt", "-of", "json", str(path)],
        capture_output=True, text=True, check=True,
    ).stdout  # fmt: skip
    return json.loads(out)["streams"][0]["pix_fmt"]


@needs_ffmpeg
@pytest.mark.skipif(shutil.which("ffprobe") is None, reason="no ffprobe")
@pytest.mark.parametrize(
    ("quality", "pix_fmt"),
    [(None, "yuv420p"), (REVIEW_QUALITY, "yuv420p"), (DIAGNOSIS_QUALITY, "yuv444p")],
)
def test_quality_sets_the_pixel_format(tmp_path, quality, pix_fmt):
    kw = {} if quality is None else {"quality": quality}
    w = RecordingWriter(tmp_path / "v", 64, 48, 30.0, **kw)
    for img in _frames(10):
        w.write(img)
    rep = w.close()
    assert rep.error is None and _count(rep.path) == 10
    assert _pix_fmt(rep.path) == pix_fmt


def test_diagnosis_quality_is_finer_than_review():
    assert DIAGNOSIS_QUALITY.crf < REVIEW_QUALITY.crf
    assert (DIAGNOSIS_QUALITY.pix_fmt, REVIEW_QUALITY.pix_fmt) == ("yuv444p", "yuv420p")


@needs_ffmpeg
def test_frames_of_another_size_are_resized(tmp_path):
    w = RecordingWriter(tmp_path / "a", 32, 24, 30.0)
    for img in _frames(3, 64, 48):
        w.write(img)
    rep = w.close()
    cap = cv2.VideoCapture(str(rep.path))
    ok, img = cap.read()
    assert ok and img.shape == (24, 32, 3)


def test_mjpg_avi_without_ffmpeg(tmp_path, monkeypatch):
    monkeypatch.setattr(video_writer.shutil, "which", lambda _name: None)
    w = RecordingWriter(tmp_path / "raw", 64, 48, 30.0)
    for img in _frames(5):
        w.write(img)
    rep = w.close()
    assert rep.path == tmp_path / "raw.avi"
    assert rep.frames == 5 and _count(rep.path) == 5


class SlowBackend:
    """Blocks on the first frame until released: the queue fills up."""

    def __init__(self, path, width, height, fps):
        self.release = threading.Event()
        self.written = 0
        self.aborted = False
        SlowBackend.last = self

    def write(self, bgr):
        self.release.wait(5)
        if self.aborted:
            raise OSError("killed")
        self.written += 1

    def close(self, timeout_s):
        pass

    def abort(self):
        self.aborted = True
        self.release.set()


def test_a_slow_encoder_drops_frames_instead_of_blocking(tmp_path):
    w = RecordingWriter(
        tmp_path / "raw", 64, 48, 30.0, queue_frames=2, backend=SlowBackend
    )
    for img in _frames(10):
        w.write(img)  # returns at once even though nothing is written yet
    assert w.dropped >= 6
    SlowBackend.last.release.set()
    rep = w.close()
    assert rep.frames + rep.dropped == 10
    assert rep.frames == SlowBackend.last.written


def test_a_backend_error_is_kept_and_does_not_block(tmp_path):
    class Broken(SlowBackend):
        def write(self, bgr):
            raise OSError("disk full")

    w = RecordingWriter(tmp_path / "raw", 64, 48, 30.0, backend=Broken)
    for img in _frames(50):
        w.write(img)
    rep = w.close()
    assert w.error == rep.error == "OSError: disk full" and rep.frames == 0
    assert rep.dropped == 50


def test_ffmpeg_does_not_get_the_terminal_ctrl_c(tmp_path, monkeypatch):
    seen = {}

    class FakePopen:
        def __init__(self, cmd, **kw):
            seen.update(kw, cmd=cmd)
            self.stdin = None
            self.returncode = 0

        def wait(self, timeout=None):
            return 0

        def poll(self):
            return None

    monkeypatch.setattr(video_writer.shutil, "which", lambda _name: "/usr/bin/ffmpeg")
    monkeypatch.setattr(video_writer.subprocess, "Popen", FakePopen)
    RecordingWriter(tmp_path / "raw", 64, 48, 30.0).close()
    assert seen["start_new_session"] is True
    assert "libx264" in seen["cmd"]


# --- the recording thread cannot hang or keep the process alive ------------------


def test_the_thread_is_a_daemon(tmp_path):
    w = RecordingWriter(tmp_path / "raw", 64, 48, 30.0, backend=SlowBackend)
    assert w._t.daemon
    SlowBackend.last.release.set()
    w.close()


def test_close_is_bounded_when_the_encoder_hangs(tmp_path):
    w = RecordingWriter(
        tmp_path / "raw", 64, 48, 30.0, backend=SlowBackend, close_timeout_s=0.3
    )
    for img in _frames(5):
        w.write(img)
    t0 = time.monotonic()
    rep = w.close()  # the encoder never finishes on its own
    assert time.monotonic() - t0 < 2.5
    assert SlowBackend.last.aborted
    assert rep.error and "did not finish within 0.3 s" in rep.error
    assert rep.frames + rep.dropped == 5


@needs_ffmpeg
def test_ffmpeg_dying_while_writing_is_reported(tmp_path):
    w = RecordingWriter(tmp_path / "raw", 64, 48, 30.0)
    frames = list(_frames(40))
    for img in frames[:10]:
        w.write(img)
    time.sleep(0.3)
    w._b._p.kill()  # ffmpeg dies mid-recording
    w._b._p.wait()
    for img in frames[10:]:
        w.write(img)
        time.sleep(0.005)
    rep = w.close()
    assert rep.error is not None
    assert "ffmpeg exited" in rep.error or "BrokenPipe" in rep.error
    assert rep.frames + rep.dropped == 40 and rep.dropped > 0
    assert "ERROR:" in rep.line() and rep.entry()["error"] == rep.error


@needs_ffmpeg
def test_a_clean_file_has_no_error(tmp_path):
    w = RecordingWriter(tmp_path / "raw", 64, 48, 30.0)
    for img in _frames(5):
        w.write(img)
    rep = w.close()
    assert rep.error is None and rep.entry() == {
        "file": "raw.mp4", "codec": "h264", "frames": 5, "dropped": 0,
        "size_bytes": rep.size_bytes, "error": None,
    }  # fmt: skip
