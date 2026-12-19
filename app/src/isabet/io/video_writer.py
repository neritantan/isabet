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
# a few cores, about visually lossless for review (lower crf = bigger, better).
H264_PRESET = "veryfast"
H264_CRF = 23


class _Backend(Protocol):
    def write(self, bgr: np.ndarray) -> None: ...

    def close(self) -> None: ...


class _FfmpegH264:
    """Raw BGR frames piped to ffmpeg, encoded with libx264 into an .mp4."""

    def __init__(self, path: Path, width: int, height: int, fps: float) -> None:
        ffmpeg = shutil.which("ffmpeg")
        if ffmpeg is None:
            raise OSError("ffmpeg not found")
        self._p = subprocess.Popen(
            [
                ffmpeg, "-y", "-loglevel", "error",
                "-f", "rawvideo", "-pix_fmt", "bgr24",
                "-s", f"{width}x{height}", "-r", f"{fps:g}", "-i", "-",
                "-c:v", "libx264", "-preset", H264_PRESET, "-crf", str(H264_CRF),
                "-pix_fmt", "yuv420p", "-movflags", "+faststart",
                str(path),
            ],
            stdin=subprocess.PIPE,
            # Own session: Ctrl+C in the terminal stops live mode, which then
            # closes stdin; ffmpeg must not get the SIGINT and quit mid-write.
            start_new_session=True,
        )  # fmt: skip

    def write(self, bgr: np.ndarray) -> None:
        assert self._p.stdin is not None
        self._p.stdin.write(np.ascontiguousarray(bgr).tobytes())

    def close(self) -> None:
        if self._p.stdin is not None:
            self._p.stdin.close()
        if self._p.wait() != 0:
            raise OSError(f"ffmpeg exited with {self._p.returncode}")


@dataclass
class RecordingReport:
    path: Path
    frames: int  # written to the file
    dropped: int  # not written: the queue was full (the encoder fell behind)
    seconds: float  # frames / fps
    size_bytes: int

    @property
    def mb_per_min(self) -> float:
        return self.size_bytes / 1e6 / (self.seconds / 60) if self.seconds else 0.0

    def line(self) -> str:
        return (
            f"{self.path.name}: {self.frames} frames, {self.dropped} dropped, "
            f"{self.size_bytes / 1e6:.1f} MB, {self.mb_per_min:.1f} MB/min"
        )


class RecordingWriter:
    """Saves frames to `<stem>.mp4` (H.264 via ffmpeg) or, without ffmpeg,
    `<stem>.avi` (MJPG), on a background thread so the caller never waits for
    the encoder. If the encoder falls `queue_frames` behind, a frame is dropped
    and counted instead of slowing the caller; frame k of the file is then no
    longer frames.jsonl line k, so the report says how many.
    """

    def __init__(
        self,
        stem: Path,
        width: int,
        height: int,
        fps: float,
        *,
        queue_frames: int = 30,
        backend: Callable[[Path, int, int, float], _Backend] | None = None,
    ) -> None:
        self.size = (width, height)
        self.fps = fps
        stem.parent.mkdir(parents=True, exist_ok=True)
        if backend is not None:
            self.path = stem.with_suffix(".mp4")
            self._b = backend(self.path, width, height, fps)
        else:
            try:
                self.path = stem.with_suffix(".mp4")
                self._b = _FfmpegH264(self.path, width, height, fps)
            except OSError:
                self.path = stem.with_suffix(".avi")
                self._b = MjpgWriter(self.path, width, height, fps)
        self.frames = self.dropped = 0
        self.error: BaseException | None = None
        self._q: queue.Queue[np.ndarray | None] = queue.Queue(maxsize=queue_frames)
        self._t = threading.Thread(target=self._run, name=f"rec-{stem.name}")
        self._t.start()

    def _run(self) -> None:
        while (img := self._q.get()) is not None:
            if self.error is not None:
                continue  # keep draining so put() never blocks
            try:
                self._b.write(img)
                self.frames += 1
            except (OSError, ValueError) as exc:
                self.error = exc

    def write(self, bgr: np.ndarray) -> None:
        """Queues a frame (resized to the writer's size); never blocks."""
        if (bgr.shape[1], bgr.shape[0]) != self.size:
            bgr = cv2.resize(bgr, self.size, interpolation=cv2.INTER_AREA)
        try:
            self._q.put_nowait(bgr)
        except queue.Full:
            self.dropped += 1

    def close(self) -> RecordingReport:
        """Waits for the queue to empty and the file to be finished."""
        self._q.put(None)
        self._t.join()
        try:
            self._b.close()
        except OSError as exc:
            self.error = self.error or exc
        size = self.path.stat().st_size if self.path.exists() else 0
        return RecordingReport(
            self.path, self.frames, self.dropped, self.frames / self.fps, size
        )
