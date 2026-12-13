"""Annotated video output: an MJPG .avi while running, then an H.264 .mp4 (ffmpeg)."""

from __future__ import annotations

import shutil
import subprocess
from pathlib import Path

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
