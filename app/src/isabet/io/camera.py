"""Camera source through OpenCV's V4L2 backend.

The order of the requests matters: first the pixel format (MJPG), then the
resolution, then the frame rate. With another order many webcams stay in a slow
uncompressed format. The values the driver reports back are only what it claims;
the real frame rate is measured from the frame timestamps (isabet.record.timing).
"""

from __future__ import annotations

import time
from collections.abc import Iterator
from dataclasses import dataclass
from typing import Self

import cv2
import numpy as np

from isabet.contracts import Frame

DEFAULT_DEVICE = "/dev/video10"  # phone camera via scrcpy + v4l2loopback


@dataclass(frozen=True)
class CameraSettings:
    device: str = DEFAULT_DEVICE
    width: int = 1920
    height: int = 1080
    fps: float = 60.0
    fourcc: str = "MJPG"


@dataclass(frozen=True)
class CameraInfo:
    """What the driver reports after the requests; not a measurement."""

    width: int
    height: int
    fps_reported: float
    fourcc: str


def _device_arg(device: str) -> int | str:
    # "0" means /dev/video0; a path is passed as is.
    return int(device) if device.isdigit() else device


def _fourcc_str(value: float) -> str:
    code = int(value)
    return "".join(chr((code >> (8 * i)) & 0xFF) for i in range(4)).strip("\x00")


class CameraSource:
    """A V4L2 camera. read() returns (BGR frame, monotonic ns at capture)."""

    def __init__(self, settings: CameraSettings | None = None) -> None:
        self.settings = settings or CameraSettings()
        self._cap: cv2.VideoCapture | None = None
        self.info: CameraInfo | None = None

    def open(self) -> CameraInfo:
        s = self.settings
        cap = cv2.VideoCapture(_device_arg(s.device), cv2.CAP_V4L2)
        if not cap.isOpened():
            raise RuntimeError(
                f"cannot open camera {s.device} (missing, or busy in another program?)"
            )
        cap.set(cv2.CAP_PROP_FOURCC, cv2.VideoWriter_fourcc(*s.fourcc))
        cap.set(cv2.CAP_PROP_FRAME_WIDTH, s.width)
        cap.set(cv2.CAP_PROP_FRAME_HEIGHT, s.height)
        cap.set(cv2.CAP_PROP_FPS, s.fps)
        self._cap = cap
        self.info = CameraInfo(
            width=int(cap.get(cv2.CAP_PROP_FRAME_WIDTH)),
            height=int(cap.get(cv2.CAP_PROP_FRAME_HEIGHT)),
            fps_reported=float(cap.get(cv2.CAP_PROP_FPS)),
            fourcc=_fourcc_str(cap.get(cv2.CAP_PROP_FOURCC)),
        )
        return self.info

    def read(self) -> tuple[np.ndarray, int] | None:
        """Next frame and its capture time; None when the camera stops delivering.

        grab() returns as soon as the driver hands over a frame, so the time is
        taken right after it, before the (slower) JPEG decode in retrieve().
        """
        if self._cap is None:
            raise RuntimeError("camera is not open")
        if not self._cap.grab():
            return None
        t_ns = time.monotonic_ns()
        ok, bgr = self._cap.retrieve()
        if not ok:
            return None
        return bgr, t_ns

    def frames(self) -> Iterator[Frame]:
        """FrameSource interface: frames with ms since the first frame."""
        if self._cap is None:
            self.open()
        idx = 0
        t0: int | None = None
        while (got := self.read()) is not None:
            bgr, t_ns = got
            t0 = t_ns if t0 is None else t0
            yield Frame(idx=idx, t_ms=(t_ns - t0) // 1_000_000, bgr=bgr)
            idx += 1

    def close(self) -> None:
        if self._cap is not None:
            self._cap.release()
            self._cap = None

    def __enter__(self) -> Self:
        self.open()
        return self

    def __exit__(self, *_exc) -> None:
        self.close()
