"""Camera source through OpenCV's V4L2 backend.

The order of the requests matters: first the pixel format (MJPG), then the
resolution, then the frame rate. With another order many webcams stay in a slow
uncompressed format. The values the driver reports back are only what it claims;
the real frame rate is measured from the frame timestamps (isabet.record.timing).

Not every device offers MJPG: a v4l2loopback device (the phone camera through
scrcpy) only offers the format its writer uses. Then the device is reopened in
its own (native) format; CameraInfo.fourcc says which format is in use.

Frames can be rotated by a multiple of 90 degrees (clockwise) right after they
are read, in the thread that reads them, so every consumer gets upright frames.
"""

from __future__ import annotations

import time
from collections.abc import Callable, Iterator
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
    rotate: int = 0  # clockwise degrees: 0, 90, 180 or 270


ROTATIONS = (0, 90, 180, 270)
_ROTATE_CODE = {
    90: cv2.ROTATE_90_CLOCKWISE,
    180: cv2.ROTATE_180,
    270: cv2.ROTATE_90_COUNTERCLOCKWISE,
}


def rotate_frame(bgr: np.ndarray, rotate: int) -> np.ndarray:
    """Rotates clockwise by `rotate` degrees (0, 90, 180 or 270)."""
    if rotate not in ROTATIONS:
        raise ValueError(f"rotate must be one of {ROTATIONS}, got {rotate}")
    return bgr if rotate == 0 else cv2.rotate(bgr, _ROTATE_CODE[rotate])


@dataclass(frozen=True)
class CameraInfo:
    """What the driver reports after the requests; not a measurement.

    width and height are those of the frames read() returns, after the rotation;
    the device's own size is device_width x device_height.
    """

    width: int
    height: int
    fps_reported: float
    fourcc: str  # the pixel format in use
    fourcc_requested: str
    rotate: int = 0
    device_width: int = 0
    device_height: int = 0

    @property
    def fourcc_fallback(self) -> bool:
        """True if the requested format was not offered and the native one is used."""
        return self.fourcc != self.fourcc_requested


def _device_arg(device: str) -> int | str:
    # "0" means /dev/video0; a path is passed as is.
    return int(device) if device.isdigit() else device


def _fourcc_str(value: float) -> str:
    code = int(value)
    return "".join(chr((code >> (8 * i)) & 0xFF) for i in range(4)).strip("\x00")


class CameraSource:
    """A V4L2 camera. read() returns (BGR frame, monotonic ns at capture)."""

    def __init__(
        self,
        settings: CameraSettings | None = None,
        capture_factory: Callable[[int | str, int], cv2.VideoCapture] | None = None,
    ) -> None:
        self.settings = settings or CameraSettings()
        if self.settings.rotate not in ROTATIONS:
            raise ValueError(
                f"rotate must be one of {ROTATIONS}, got {self.settings.rotate}"
            )
        self._capture_factory = capture_factory or cv2.VideoCapture
        self._cap: cv2.VideoCapture | None = None
        self.info: CameraInfo | None = None

    def _open_capture(self, *, fourcc: str | None) -> cv2.VideoCapture:
        """Opens the device; requests `fourcc` first (None: keep the native one)."""
        s = self.settings
        cap = self._capture_factory(_device_arg(s.device), cv2.CAP_V4L2)
        if not cap.isOpened():
            raise RuntimeError(
                f"cannot open camera {s.device} (missing, or busy in another program?)"
            )
        if fourcc is not None:
            cap.set(cv2.CAP_PROP_FOURCC, cv2.VideoWriter_fourcc(*fourcc))
        cap.set(cv2.CAP_PROP_FRAME_WIDTH, s.width)
        cap.set(cv2.CAP_PROP_FRAME_HEIGHT, s.height)
        cap.set(cv2.CAP_PROP_FPS, s.fps)
        return cap

    def open(self) -> CameraInfo:
        s = self.settings
        cap = self._open_capture(fourcc=s.fourcc)
        if _fourcc_str(cap.get(cv2.CAP_PROP_FOURCC)) != s.fourcc:
            # The format was refused (e.g. v4l2loopback offers only what its
            # writer produces). A refused request can leave the device in an
            # odd state, so start again without asking for a format.
            cap.release()
            cap = self._open_capture(fourcc=None)
        self._cap = cap
        dev_w = int(cap.get(cv2.CAP_PROP_FRAME_WIDTH))
        dev_h = int(cap.get(cv2.CAP_PROP_FRAME_HEIGHT))
        swap = s.rotate in (90, 270)
        self.info = CameraInfo(
            width=dev_h if swap else dev_w,
            height=dev_w if swap else dev_h,
            fps_reported=float(cap.get(cv2.CAP_PROP_FPS)),
            fourcc=_fourcc_str(cap.get(cv2.CAP_PROP_FOURCC)),
            fourcc_requested=s.fourcc,
            rotate=s.rotate,
            device_width=dev_w,
            device_height=dev_h,
        )
        return self.info

    def read(self) -> tuple[np.ndarray, int] | None:
        """Next frame and its capture time; None when the camera stops delivering.

        grab() returns as soon as the driver hands over a frame, so the time is
        taken right after it, before the (slower) decode in retrieve(). The
        rotation is applied here, in the caller's (reader) thread.
        """
        if self._cap is None:
            raise RuntimeError("camera is not open")
        if not self._cap.grab():
            return None
        t_ns = time.monotonic_ns()
        ok, bgr = self._cap.retrieve()
        if not ok:
            return None
        return rotate_frame(bgr, self.settings.rotate), t_ns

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
