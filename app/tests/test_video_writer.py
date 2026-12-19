"""RecordingWriter: H.264 through ffmpeg on a background thread, MJPG fallback."""

from __future__ import annotations

import shutil
import threading

import cv2
import numpy as np
import pytest
from isabet.io import video_writer
from isabet.io.video_writer import RecordingWriter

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
        SlowBackend.last = self

    def write(self, bgr):
        self.release.wait(5)
        self.written += 1

    def close(self):
        pass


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
    assert isinstance(w.error, OSError) and rep.frames == 0


def test_ffmpeg_does_not_get_the_terminal_ctrl_c(tmp_path, monkeypatch):
    seen = {}

    class FakePopen:
        def __init__(self, cmd, **kw):
            seen.update(kw, cmd=cmd)
            self.stdin = None
            self.returncode = 0

        def wait(self):
            return 0

    monkeypatch.setattr(video_writer.shutil, "which", lambda _name: "/usr/bin/ffmpeg")
    monkeypatch.setattr(video_writer.subprocess, "Popen", FakePopen)
    RecordingWriter(tmp_path / "raw", 64, 48, 30.0).close()
    assert seen["start_new_session"] is True
    assert "libx264" in seen["cmd"]
