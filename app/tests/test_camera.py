"""Camera source tests that need no camera: rotation and pixel format fallback."""

from __future__ import annotations

from typing import ClassVar

import cv2
import numpy as np
import pytest
from isabet.cli import main
from isabet.io.camera import CameraInfo, CameraSettings, CameraSource, rotate_frame
from isabet.record.recorder import RecordOptions, camera_report

W, H = 6, 4  # small landscape frame, like 1920x1080 but cheap


def _frame() -> np.ndarray:
    """A W x H frame with a distinct value in every pixel; top-left marked."""
    f = np.arange(W * H * 3, dtype=np.uint8).reshape(H, W, 3)
    f[0, 0] = (255, 0, 0)
    return f


def _fourcc(code: str) -> float:
    return float(cv2.VideoWriter_fourcc(*code))


class FakeCapture:
    """cv2.VideoCapture stand-in for a V4L2 device that offers only some formats."""

    opened: ClassVar[list[FakeCapture]] = []

    def __init__(self, device, api, *, offered=("MJPG",), native="MJPG") -> None:
        self.device, self.api = device, api
        self.offered = offered
        self.props = {
            cv2.CAP_PROP_FOURCC: _fourcc(native),
            cv2.CAP_PROP_FRAME_WIDTH: float(W),
            cv2.CAP_PROP_FRAME_HEIGHT: float(H),
            cv2.CAP_PROP_FPS: 120.0,
        }
        self.fourcc_requests: list[str] = []
        self.released = False
        FakeCapture.opened.append(self)

    def isOpened(self) -> bool:  # OpenCV's name
        return True

    def set(self, prop, value) -> bool:
        if prop == cv2.CAP_PROP_FOURCC:
            code = "".join(chr((int(value) >> (8 * i)) & 0xFF) for i in range(4))
            self.fourcc_requests.append(code)
            if code not in self.offered:
                return False  # refused: the format stays as it was
        elif prop in (cv2.CAP_PROP_FRAME_WIDTH, cv2.CAP_PROP_FRAME_HEIGHT):
            return False  # fixed size, like v4l2loopback
        self.props[prop] = float(value)
        return True

    def get(self, prop) -> float:
        return self.props.get(prop, 0.0)

    def grab(self) -> bool:
        return True

    def retrieve(self):
        return True, _frame()

    def release(self) -> None:
        self.released = True


def _factory(**kw):
    FakeCapture.opened = []
    return lambda device, api: FakeCapture(device, api, **kw)


# --- rotation ------------------------------------------------------------------


@pytest.mark.parametrize(
    ("rotate", "shape", "marked"),
    [
        (0, (H, W), (0, 0)),
        (90, (W, H), (0, H - 1)),  # clockwise: top-left goes to top-right
        (180, (H, W), (H - 1, W - 1)),
        (270, (W, H), (W - 1, 0)),  # counterclockwise: top-left goes to bottom-left
    ],
)
def test_rotate_frame(rotate, shape, marked):
    out = rotate_frame(_frame(), rotate)
    assert out.shape[:2] == shape
    assert tuple(out[marked]) == (255, 0, 0)


def test_rotate_270_matches_numpy_counterclockwise():
    f = _frame()
    assert np.array_equal(rotate_frame(f, 270), np.rot90(f, k=1))
    assert np.array_equal(rotate_frame(f, 90), np.rot90(f, k=-1))


@pytest.mark.parametrize("rotate", [45, -90, 360])
def test_bad_rotation_is_rejected(rotate):
    with pytest.raises(ValueError):
        rotate_frame(_frame(), rotate)
    with pytest.raises(ValueError):
        CameraSource(CameraSettings(rotate=rotate), capture_factory=_factory())


def test_camera_read_returns_rotated_frames_and_upright_size():
    cam = CameraSource(CameraSettings(rotate=270), capture_factory=_factory())
    info = cam.open()
    assert (info.device_width, info.device_height) == (W, H)
    assert (info.width, info.height) == (H, W)  # what the recorder writes
    bgr, t_ns = cam.read()
    assert bgr.shape[:2] == (W, H)
    assert np.array_equal(bgr, np.rot90(_frame(), k=1))
    assert isinstance(t_ns, int)
    frames = cam.frames()
    assert next(frames).bgr.shape[:2] == (W, H)
    cam.close()


def test_camera_without_rotation_keeps_frames():
    cam = CameraSource(CameraSettings(), capture_factory=_factory())
    info = cam.open()
    assert (info.width, info.height, info.rotate) == (W, H, 0)
    bgr, _ = cam.read()
    assert np.array_equal(bgr, _frame())


# --- pixel format --------------------------------------------------------------


def test_mjpg_is_used_when_offered():
    cam = CameraSource(CameraSettings(), capture_factory=_factory())
    info = cam.open()
    assert info.fourcc == "MJPG"
    assert not info.fourcc_fallback
    assert len(FakeCapture.opened) == 1


def test_native_format_is_used_when_mjpg_is_not_offered():
    cam = CameraSource(
        CameraSettings(), capture_factory=_factory(offered=("YU12",), native="YU12")
    )
    info = cam.open()
    assert info.fourcc == "YU12"
    assert info.fourcc_requested == "MJPG"
    assert info.fourcc_fallback
    first, second = FakeCapture.opened
    assert first.released  # the refused attempt is closed ...
    assert first.fourcc_requests == ["MJPG"]
    assert second.fourcc_requests == []  # ... and the device reopened as it is
    assert not second.released
    assert cam.read() is not None  # still delivers frames
    cam.close()
    assert second.released


def test_camera_report_names_the_format_used_and_the_rotation():
    opts = RecordOptions(
        rec_id="dev02",
        device="/dev/video10",
        width=1920,
        height=1080,
        fps=120.0,
        duration_s=10.0,
        preview=False,
        operator="t",
        focal_px=None,
        focal_px_long_edge=None,
        queue_frames=120,
        rotate=270,
    )
    info = CameraInfo(
        width=1080,
        height=1920,
        fps_reported=120.0,
        fourcc="YU12",
        fourcc_requested="MJPG",
        rotate=270,
        device_width=1920,
        device_height=1080,
    )
    text = camera_report(info, opts)
    assert "driver reports 1920x1080" in text
    assert "format used: YU12 (MJPG not offered" in text
    assert "rotated 270 deg clockwise -> 1080x1920" in text

    plain = CameraInfo(1920, 1080, 60.0, "MJPG", "MJPG", 0, 1920, 1080)
    text = camera_report(plain, opts)
    assert text.splitlines()[1:] == ["format used: MJPG"]  # no rotation line


# --- CLI -----------------------------------------------------------------------


def test_record_rotate_is_not_for_imports(tmp_path, capsys):
    src = tmp_path / "x.mp4"
    src.write_bytes(b"")
    argv = ["record", "--id", "dev02", "--import", str(src), "--rotate", "90"]
    assert main(argv) == 2
    assert "--rotate is for camera recordings" in capsys.readouterr().out


def test_record_rotate_accepts_only_right_angles():
    with pytest.raises(SystemExit):
        main(["record", "--id", "dev02", "--rotate", "45"])
