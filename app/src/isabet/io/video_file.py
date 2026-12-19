"""Video file source (`isabet run --source file`).

Frames come out upright (rotation metadata applied exactly once) and with
strictly increasing integer millisecond timestamps. Timestamp sources, in order:

1. `<video stem>.frames.csv` next to the video (frame_idx,t_ns; written by
   `isabet record`, see shared/contracts/README.md);
2. the container's presentation timestamps (CAP_PROP_POS_MSEC);
3. frame index x 1000 / fps.

A timestamp that is not above the previous one is set to previous + 1 ms and
counted (`fixes`). Mirroring cannot be detected from the file: the caller
says whether it is mirrored (`mirrored=True` flips every frame horizontally
after the rotation, before anything else sees it); None leaves frames as they
are.
"""

from __future__ import annotations

import csv
import math
from collections.abc import Iterator
from dataclasses import dataclass
from pathlib import Path
from typing import Self

import cv2
import numpy as np

from isabet.contracts import Frame

# Clockwise degrees -> cv2.rotate code.
_ROTATE = {
    90: cv2.ROTATE_90_CLOCKWISE,
    180: cv2.ROTATE_180,
    270: cv2.ROTATE_90_COUNTERCLOCKWISE,
}


class MonotonicMs:
    """Rounds times to integer ms and keeps them strictly increasing."""

    def __init__(self) -> None:
        self.prev: int | None = None
        self.fixes = 0

    def __call__(self, t_ms: float) -> int:
        t = round(t_ms)
        if self.prev is not None and t <= self.prev:
            t = self.prev + 1
            self.fixes += 1
        self.prev = t
        return t


def frames_csv_path(video: Path) -> Path:
    return video.with_name(video.stem + ".frames.csv")


def read_frames_csv(path: Path) -> list[float]:
    """t in ms per frame index from a frames.csv (header frame_idx,t_ns)."""
    with path.open(newline="", encoding="utf-8") as f:
        reader = csv.reader(f)
        header = next(reader, None)
        if header != ["frame_idx", "t_ns"]:
            raise ValueError(f"{path}: header must be frame_idx,t_ns, got {header}")
        times = []
        for n, row in enumerate(reader):
            if len(row) != 2 or int(row[0]) != n:
                raise ValueError(f"{path}: row {n + 2} is not frame_idx={n}: {row}")
            times.append(int(row[1]) / 1e6)
    return times


@dataclass
class VideoInfo:
    """What run.json reports about the input (shared/contracts/run.schema.json)."""

    path: str
    width: int  # upright frame
    height: int
    fps: float | None
    rotation_applied: int  # clockwise degrees, applied once
    mirrored: bool | None  # True: flipped back horizontally; None: unknown
    ts_source: str  # "frames_csv" | "container" | "fps"
    frames_total: int = 0  # frames decoded so far
    ts_fixes: int = 0


def _rotation_meta(cap: cv2.VideoCapture) -> int:
    meta = cap.get(cv2.CAP_PROP_ORIENTATION_META)
    if not math.isfinite(meta):
        return 0
    rot = round(meta) % 360
    if rot not in (0, 90, 180, 270):
        raise ValueError(f"unsupported rotation metadata: {meta}")
    return rot


def _raw_size(path: str) -> tuple[int, int] | None:
    """Coded (un-rotated) frame size, read with auto-orientation off."""
    cap = cv2.VideoCapture(path)
    try:
        cap.set(cv2.CAP_PROP_ORIENTATION_AUTO, 0)
        ok, frame = cap.read()
        return (frame.shape[1], frame.shape[0]) if ok else None
    finally:
        cap.release()


class VideoFileSource:
    """FrameSource for a video file. Read `info` after iterating for totals."""

    def __init__(self, path: str | Path, mirrored: bool | None = None) -> None:
        self.path = Path(path)
        self._mirrored = mirrored
        if not self.path.is_file():
            raise FileNotFoundError(self.path)
        self._cap = cv2.VideoCapture(str(self.path))
        if not self._cap.isOpened():
            raise ValueError(f"OpenCV cannot open {self.path}")
        fps = self._cap.get(cv2.CAP_PROP_FPS)
        self._fps = fps if math.isfinite(fps) and fps > 0 else None
        self._rotation = _rotation_meta(self._cap)
        self._own_rotate = self._decide_rotation()
        ok, first = self._cap.read()
        if not ok:
            raise ValueError(f"{self.path}: no frames")
        self._first = first
        first = self._upright(first)
        csv_path = frames_csv_path(self.path)
        self._csv = read_frames_csv(csv_path) if csv_path.is_file() else None
        self.info = VideoInfo(
            path=str(path),
            width=int(first.shape[1]),
            height=int(first.shape[0]),
            fps=self._fps,
            rotation_applied=self._rotation,
            mirrored=mirrored,
            ts_source="frames_csv" if self._csv is not None else "container",
        )

    def _decide_rotation(self) -> bool:
        """True if this class must rotate frames itself (the decoder did not).

        OpenCV's FFmpeg backend applies the rotation itself when
        CAP_PROP_ORIENTATION_AUTO is on (the default). For 90/270 this is
        checked against the coded size so that no frame is rotated twice.
        """
        if self._rotation == 0:
            return False
        auto = bool(self._cap.get(cv2.CAP_PROP_ORIENTATION_AUTO))
        if self._rotation == 180:
            return not auto
        raw = _raw_size(str(self.path))
        probe = cv2.VideoCapture(str(self.path))
        ok, frame = probe.read()
        probe.release()
        if raw is None or not ok:
            raise ValueError(f"{self.path}: cannot read a frame")
        decoded = (frame.shape[1], frame.shape[0])
        if decoded == (raw[1], raw[0]) and raw[0] != raw[1]:
            return False  # decoder already rotated
        if decoded == raw:
            return True
        raise ValueError(f"{self.path}: decoded size {decoded} vs coded {raw}")

    def _upright(self, bgr: np.ndarray) -> np.ndarray:
        if self._own_rotate:
            bgr = cv2.rotate(bgr, _ROTATE[self._rotation])
        return cv2.flip(bgr, 1) if self._mirrored else bgr

    def frames(self) -> Iterator[Frame]:
        clock = MonotonicMs()
        t0 = None
        source = self.info.ts_source
        idx = 0
        bgr = self._first
        while bgr is not None:
            if source == "frames_csv":
                if idx >= len(self._csv):
                    raise ValueError(
                        f"{frames_csv_path(self.path)} has {len(self._csv)} rows, "
                        "the video has more frames"
                    )
                t = self._csv[idx]
            else:
                pos = self._cap.get(cv2.CAP_PROP_POS_MSEC)
                if (
                    source == "container"
                    and idx == 1
                    and not (math.isfinite(pos) and pos > (t0 or 0.0))
                ):
                    source = self.info.ts_source = "fps"
                if source == "fps":
                    if self._fps is None:
                        raise ValueError(f"{self.path}: no timestamps and no fps")
                    t = idx * 1000.0 / self._fps
                else:
                    if t0 is None:
                        t0 = pos if math.isfinite(pos) else 0.0
                    t = pos - t0
            frame = Frame(idx=idx, t_ms=clock(t), bgr=self._upright(bgr))
            self.info.frames_total = idx + 1
            self.info.ts_fixes = clock.fixes
            yield frame
            idx += 1
            ok, nxt = self._cap.read()
            bgr = nxt if ok else None
        if source == "frames_csv" and idx != len(self._csv):
            raise ValueError(
                f"{frames_csv_path(self.path)} has {len(self._csv)} rows, "
                f"the video has {idx} frames"
            )

    def close(self) -> None:
        self._cap.release()

    def __enter__(self) -> Self:
        return self

    def __exit__(self, *_exc) -> None:
        self.close()
