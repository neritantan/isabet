"""Video output.

File mode: the annotated video as an MJPG .avi while running, then an H.264
.mp4 (ffmpeg). Live mode: RecordingWriter, H.264 .mp4 written on a background
thread while running (MJPG .avi without ffmpeg).
"""

from __future__ import annotations

import queue
import shutil
import subprocess
import threading
import time
from collections.abc import Callable
from dataclasses import dataclass
from pathlib import Path
from typing import Protocol

import cv2
import numpy as np


class MjpgWriter:
    """Writes frames of a fixed size to an MJPG .avi."""

    def __init__(self, path: Path, width: int, height: int, fps: float) -> None:
        self.path = path
        self.size = (width, height)
        path.parent.mkdir(parents=True, exist_ok=True)
        self._w = cv2.VideoWriter(
            str(path), cv2.VideoWriter_fourcc(*"MJPG"), fps, self.size
        )
        if not self._w.isOpened():
            raise OSError(f"cannot write {path}")

    def write(self, bgr: np.ndarray) -> None:
        if (bgr.shape[1], bgr.shape[0]) != self.size:
            bgr = cv2.resize(bgr, self.size, interpolation=cv2.INTER_AREA)
        self._w.write(bgr)

    def close(self) -> None:
        self._w.release()


def to_h264(src: Path, dst: Path) -> None:
    """Re-encodes `src` to H.264 (yuv420p, plays in browsers and phones)."""
    ffmpeg = shutil.which("ffmpeg")
    if ffmpeg is None:
        raise OSError("ffmpeg not found; it is needed for the .mp4 output")
    subprocess.run(
        [
            ffmpeg,
            "-y",
            "-loglevel",
            "error",
            "-i",
            str(src),
            "-c:v",
            "libx264",
            "-pix_fmt",
            "yuv420p",
            "-movflags",
            "+faststart",
            str(dst),
        ],
        check=True,
    )


# --- live recording ------------------------------------------------------------


# libx264 settings for live recordings: fast enough for 1080x1920 at 30 fps on
# a few cores (lower crf = bigger, better).
H264_PRESET = "veryfast"


@dataclass(frozen=True)
class H264Quality:
    crf: int = 23
    pix_fmt: str = "yuv420p"  # yuv420p plays in browsers and phones


# The annotated video is for watching: small, plays anywhere.
REVIEW_QUALITY = H264Quality()
# The raw video is for diagnosis: small colour details such as the tip band
# must survive, so full chroma (4:4:4) and a lower crf. It plays in ffmpeg,
# VLC and OpenCV, not in most browsers.
DIAGNOSIS_QUALITY = H264Quality(crf=18, pix_fmt="yuv444p")


class _Backend(Protocol):
    def write(self, bgr: np.ndarray) -> None: ...

    def close(self, timeout_s: float) -> None: ...

    def abort(self) -> None: ...


class _FfmpegH264:
    """Raw BGR frames piped to ffmpeg, encoded with libx264 into an .mp4."""

    codec = "h264"

    def __init__(
        self,
        path: Path,
        width: int,
        height: int,
        fps: float,
        quality: H264Quality = REVIEW_QUALITY,
    ) -> None:
        ffmpeg = shutil.which("ffmpeg")
        if ffmpeg is None:
            raise OSError("ffmpeg not found")
        self._p = subprocess.Popen(
            [
                ffmpeg, "-y", "-loglevel", "error",
                "-f", "rawvideo", "-pix_fmt", "bgr24",
                "-s", f"{width}x{height}", "-r", f"{fps:g}", "-i", "-",
                "-c:v", "libx264", "-preset", H264_PRESET,
                "-crf", str(quality.crf), "-pix_fmt", quality.pix_fmt,
                "-movflags", "+faststart",
                str(path),
            ],
            stdin=subprocess.PIPE,
            # Own session: Ctrl+C in the terminal stops live mode, which then
            # closes stdin; ffmpeg must not get the SIGINT and quit mid-write.
            start_new_session=True,
        )  # fmt: skip

    def write(self, bgr: np.ndarray) -> None:
        if self._p.poll() is not None:
            raise OSError(f"ffmpeg exited with {self._p.returncode} while writing")
        assert self._p.stdin is not None
        self._p.stdin.write(np.ascontiguousarray(bgr).tobytes())

    def close(self, timeout_s: float) -> None:
        try:
            if self._p.stdin is not None and not self._p.stdin.closed:
                self._p.stdin.close()
        except OSError:
            pass  # ffmpeg already gone; its exit code says so below
        try:
            code = self._p.wait(timeout=timeout_s)
        except subprocess.TimeoutExpired:
            self.abort()
            raise OSError(f"ffmpeg did not finish within {timeout_s:g} s; killed")
        if code != 0:
            raise OSError(f"ffmpeg exited with {code}")

    def abort(self) -> None:
        self._p.kill()
        self._p.wait()


class _Mjpg(MjpgWriter):
    codec = "mjpg"

    def close(self, timeout_s: float = 0) -> None:
        super().close()

    def abort(self) -> None:
        super().close()


@dataclass
class RecordingReport:
    path: Path
    codec: str  # "h264" or "mjpg"
    frames: int  # written to the file
    dropped: int  # not written: the encoder fell behind, or after an error
    seconds: float  # frames / fps
    size_bytes: int
    error: str | None = None  # the encoder failed: the file may be cut short

    @property
    def mb_per_min(self) -> float:
        return self.size_bytes / 1e6 / (self.seconds / 60) if self.seconds else 0.0

    def line(self) -> str:
        text = (
            f"{self.path.name}: {self.frames} frames, {self.dropped} dropped, "
            f"{self.size_bytes / 1e6:.1f} MB, {self.mb_per_min:.1f} MB/min"
        )
        return text + (f"; ERROR: {self.error}" if self.error else "")

    def entry(self) -> dict:
        """run.json `videos` item (shared/contracts/run.schema.json)."""
        return {
            "file": self.path.name,
            "codec": self.codec,
            "frames": self.frames,
            "dropped": self.dropped,
            "size_bytes": self.size_bytes,
            "error": self.error,
        }


def _describe(exc: BaseException) -> str:
    return f"{type(exc).__name__}: {exc}"


class RecordingWriter:
    """Saves frames to `<stem>.mp4` (H.264 via ffmpeg) or, without ffmpeg,
    `<stem>.avi` (MJPG), on a background thread so the caller never waits for
    the encoder. If the encoder falls `queue_frames` behind, a frame is dropped
    and counted instead of slowing the caller; frame k of the file is then no
    longer frames.jsonl line k, so the report says how many.

    The thread is a daemon and close() waits at most `close_timeout_s` (the
    encoder is killed after that), so a stuck encoder can neither keep the
    process alive nor hang the end of a run. An encoder error (e.g. ffmpeg
    died) ends the writing, and the report's `error` says so.
    """

    def __init__(
        self,
        stem: Path,
        width: int,
        height: int,
        fps: float,
        *,
        queue_frames: int = 30,
        close_timeout_s: float = 10.0,
        quality: H264Quality = REVIEW_QUALITY,
        backend: Callable[[Path, int, int, float], _Backend] | None = None,
    ) -> None:
        self.size = (width, height)
        self.fps = fps
        self.close_timeout_s = close_timeout_s
        stem.parent.mkdir(parents=True, exist_ok=True)
        if backend is not None:
            self.path = stem.with_suffix(".mp4")
            self._b = backend(self.path, width, height, fps)
        else:
            try:
                self.path = stem.with_suffix(".mp4")
                self._b = _FfmpegH264(self.path, width, height, fps, quality)
            except OSError:
                self.path = stem.with_suffix(".avi")
                self._b = _Mjpg(self.path, width, height, fps)
        self.codec = getattr(self._b, "codec", "h264")
        self.frames = 0
        # dropped frames, counted apart per thread (no shared counter to race on)
        self._dropped_caller = self._dropped_worker = 0
        self.error: str | None = None
        self._q: queue.Queue[np.ndarray | None] = queue.Queue(maxsize=queue_frames)
        self._t = threading.Thread(
            target=self._run, name=f"rec-{stem.name}", daemon=True
        )
        self._t.start()

    def _run(self) -> None:
        while (img := self._q.get()) is not None:
            if self.error is not None:
                self._dropped_worker += 1  # keep draining so write() never blocks
                continue
            try:
                self._b.write(img)
                self.frames += 1
            except (OSError, ValueError) as exc:
                self.error = self.error or _describe(exc)
                self._dropped_worker += 1

    def write(self, bgr: np.ndarray) -> None:
        """Queues a frame (resized to the writer's size); never blocks."""
        if self.error is not None:
            self._dropped_caller += 1
            return
        if (bgr.shape[1], bgr.shape[0]) != self.size:
            bgr = cv2.resize(bgr, self.size, interpolation=cv2.INTER_AREA)
        try:
            self._q.put_nowait(bgr)
        except queue.Full:
            self._dropped_caller += 1

    @property
    def dropped(self) -> int:
        return self._dropped_caller + self._dropped_worker

    def close(self) -> RecordingReport:
        """Finishes the file: waits for the queue, at most close_timeout_s."""
        end = time.monotonic() + self.close_timeout_s
        try:
            self._q.put(None, timeout=self.close_timeout_s)
        except queue.Full:
            pass
        self._t.join(timeout=max(0.0, end - time.monotonic()))
        if self._t.is_alive():
            self.error = self.error or (
                f"encoder did not finish within {self.close_timeout_s:g} s; stopped"
            )
            self._b.abort()  # the stuck write fails; the thread drains and counts
            try:
                self._q.put_nowait(None)
            except queue.Full:
                pass
            self._t.join(timeout=1.0)
        else:
            try:
                self._b.close(max(0.1, end - time.monotonic()))
            except OSError as exc:
                self.error = self.error or _describe(exc)
        size = self.path.stat().st_size if self.path.exists() else 0
        return RecordingReport(
            self.path,
            self.codec,
            self.frames,
            self.dropped,
            self.frames / self.fps,
            size,
            self.error,
        )
