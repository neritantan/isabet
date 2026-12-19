"""Fake tip model (infer/fake_marker.py) on synthetic images, and with Session."""

import json

import cv2
import numpy as np
import pytest
from isabet.cli import main
from isabet.contracts import Frame
from isabet.infer.fake_marker import FakeMarker, MarkerSettings

GREEN = (0, 255, 0)  # BGR, HSV hue 60
RED = (0, 0, 255)  # HSV hue 0
GREY = (128, 128, 128)

# A face box (200,150)-(440,330); default scale 2 -> search (80,60)-(560,420).
FACE = np.array([[200.0, 150.0], [440.0, 330.0]])


def image(w=640, h=480, color=GREY):
    return np.full((h, w, 3), color, np.uint8)


def rect(img, x, y, w, h, color):
    cv2.rectangle(img, (x, y), (x + w - 1, y + h - 1), color, thickness=-1)
    return img


def frame(img, i=0):
    return Frame(i, i * 33, img)


def find(img, settings=None, face=FACE):
    return FakeMarker(settings).detect(frame(img), face=face)


def test_finds_the_sticker_box():
    img = rect(image(), 300, 200, 20, 12, GREEN)
    (box,) = find(img)
    assert (box.x1, box.y1, box.x2, box.y2) == (300, 200, 320, 212)
    assert box.cls == "tip" and box.score == pytest.approx(1.0)


def test_nothing_without_the_colour():
    assert find(image()) == []
    # A grey-ish green (low saturation) is not the sticker.
    assert find(rect(image(), 100, 100, 40, 40, (110, 140, 110))) == []


def test_small_blobs_and_specks_are_ignored():
    img = rect(image(), 120, 120, 8, 8, GREEN)  # 64 px < min_area_px 100
    rng = np.random.default_rng(0)
    for x, y in rng.integers(100, 400, size=(200, 2)):
        img[y, x] = GREEN  # single-pixel noise, removed by the opening
    assert find(img) == []
    assert find(img, MarkerSettings(min_area_px=50))


def test_largest_blob_wins():
    img = rect(image(), 120, 120, 15, 15, GREEN)
    rect(img, 400, 300, 30, 20, GREEN)
    (box,) = find(img)
    assert (box.x1, box.y1) == (400, 300)


def test_score_is_the_fill_of_the_box():
    img = image()
    cv2.circle(img, (200, 200), 15, GREEN, thickness=-1)
    (box,) = find(img)
    # A disc fills about pi/4 of its box (a little more once drawn in pixels).
    assert 0.75 < box.score < 0.9


def test_red_hue_wraps_around_zero():
    img = rect(image(), 100, 100, 20, 20, RED)
    assert find(img) == []
    (box,) = find(img, MarkerSettings(hue_min=170, hue_max=10))
    assert (box.x1, box.y1) == (100, 100)


# ---- search near the face only ----


def test_bigger_green_outside_the_face_region_is_ignored():
    img = rect(image(), 300, 200, 12, 12, GREEN)  # sticker near the face
    rect(img, 570, 10, 60, 60, GREEN)  # 25x bigger, in the background
    (box,) = find(img)
    assert (box.x1, box.y1) == (300, 200)
    # Searching the whole image would have taken the background object.
    (box,) = find(img, face=np.array([[0.0, 0.0], [640.0, 480.0]]))
    assert (box.x1, box.y1) == (570, 10)


def test_no_face_no_search():
    img = rect(image(), 300, 200, 20, 20, GREEN)
    assert find(img, face=None) == []
    assert find(img, face=np.full((478, 3), np.nan)) == []  # no usable landmark
    assert FakeMarker().detect(frame(img)) == []  # called without a face


def test_face_region_scale_setting():
    img = rect(image(), 570, 400, 20, 20, GREEN)  # outside (80,60)-(560,420)
    assert find(img) == []
    (box,) = find(img, MarkerSettings(face_region_scale=3.0))
    assert (box.x1, box.y1) == (570, 400)


def test_search_region_is_clipped_to_the_image():
    fm = FakeMarker()
    assert fm.search_region(FACE, 640, 480) == (80, 60, 560, 420)
    edge = np.array([[500.0, 400.0], [640.0, 480.0]])
    assert fm.search_region(edge, 640, 480) == (430, 360, 640, 480)


# ---- settings ----


def test_settings_file(tmp_path):
    path = tmp_path / "marker.json"
    path.write_text(
        json.dumps(
            {"hue_min": 170, "hue_max": 10, "min_area_px": 30, "face_region_scale": 3}
        )
    )
    s = MarkerSettings.from_file(path)
    assert (s.hue_min, s.hue_max, s.min_area_px, s.sat_min) == (170, 10, 30, 120)
    assert s.face_region_scale == 3
    path.write_text(json.dumps({"hue": 3}))
    with pytest.raises(ValueError, match="unknown"):
        MarkerSettings.from_file(path)


@pytest.mark.parametrize(
    "bad",
    [
        {"hue_max": 180},
        {"sat_min": 300},
        {"val_min": 200, "val_max": 100},
        {"min_area_px": 0},
        {"face_region_scale": 0.5},
    ],
)
def test_bad_settings(bad):
    with pytest.raises(ValueError):
        MarkerSettings(**bad)


def test_cli_fake_marker_settings_errors(tmp_path, capsys):
    argv = ["run", "--source", "file", "--video", "x", "--out-dir", "o"]
    assert main([*argv, "--tip-model", f"fake-marker:{tmp_path / 'none.json'}"]) == 2
    bad = tmp_path / "bad.json"
    bad.write_text(json.dumps({"colour": "green"}))
    assert main([*argv, "--tip-model", f"fake-marker:{bad}"]) == 2
    assert "fake-marker settings" in capsys.readouterr().err


# ---- with Session ----


def test_session_with_the_fake_marker():
    """A sticker 30 mm above the left eye: SETUP -> AIMING with no aiming alert;
    moved onto the eye: TIP_TOO_CLOSE."""
    from test_session import DT, LEFT_EYE, RULES, PoseTracker, session

    mm = RULES["measures"]["iris_diameter_mm"] / 40  # face_points: 40 px iris

    def with_sticker(above_mm):
        img = image(800, 600)
        cx, cy = LEFT_EYE[0], LEFT_EYE[1] - above_mm / mm
        return rect(img, int(cx) - 5, int(cy) - 5, 11, 11, GREEN)

    s = session(tracker=PoseTracker())
    s.tip_detector = FakeMarker()
    above = [s.process(Frame(i, i * DT, with_sticker(30))) for i in range(20)]
    assert above[-1].step.state.value == "AIMING"
    assert above[-1].tip.cls == "tip" and above[-1].step.conditions == ()
    close = s.process(Frame(20, 20 * DT, with_sticker(2)))
    assert close.step.conditions == ("TIP_TOO_CLOSE",)
    # Box edges in continuous pixel coordinates (pixel i spans i..i+1, as the
    # landmarks): the 11 px sticker drawn from 495 is centred at 500.5.
    assert close.line()["tip"]["x"] == pytest.approx(LEFT_EYE[0], abs=1)


def test_session_no_face_no_tip():
    from test_session import DT, LEFT_EYE, PoseTracker, session

    img = rect(image(800, 600), int(LEFT_EYE[0]) - 5, 300, 11, 11, GREEN)
    s = session(tracker=PoseTracker(face_until_ms=5 * DT))
    s.tip_detector = FakeMarker()
    outs = [s.process(Frame(i, i * DT, img)) for i in range(8)]
    assert all(o.tip is not None for o in outs[:5])
    assert all(o.tip is None for o in outs[5:])
