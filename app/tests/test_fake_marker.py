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


def image(w=640, h=480, color=GREY):
    return np.full((h, w, 3), color, np.uint8)


def rect(img, x, y, w, h, color):
    cv2.rectangle(img, (x, y), (x + w - 1, y + h - 1), color, thickness=-1)
    return img


def frame(img, i=0):
    return Frame(i, i * 33, img)


def test_finds_the_sticker_box():
    img = rect(image(), 300, 200, 20, 12, GREEN)
    (box,) = FakeMarker().detect(frame(img))
    assert (box.x1, box.y1, box.x2, box.y2) == (300, 200, 320, 212)
    assert box.cls == "tip" and box.score == pytest.approx(1.0)


def test_nothing_without_the_colour():
    assert FakeMarker().detect(frame(image())) == []
    # A grey-ish green (low saturation) is not the sticker.
    dull = rect(image(), 100, 100, 40, 40, (110, 140, 110))
    assert FakeMarker().detect(frame(dull)) == []


def test_small_blobs_and_specks_are_ignored():
    img = rect(image(), 50, 50, 8, 8, GREEN)  # 64 px < min_area_px 100
    rng = np.random.default_rng(0)
    for x, y in rng.integers(100, 400, size=(200, 2)):
        img[y, x] = GREEN  # single-pixel noise, removed by the opening
    assert FakeMarker().detect(frame(img)) == []
    assert FakeMarker(MarkerSettings(min_area_px=50)).detect(frame(img))


def test_largest_blob_wins():
    img = rect(image(), 50, 50, 15, 15, GREEN)
    rect(img, 400, 300, 30, 20, GREEN)
    (box,) = FakeMarker().detect(frame(img))
    assert (box.x1, box.y1) == (400, 300)


def test_score_is_the_fill_of_the_box():
    img = image()
    cv2.circle(img, (200, 200), 15, GREEN, thickness=-1)
    (box,) = FakeMarker().detect(frame(img))
    # A disc fills about pi/4 of its box (a little more once drawn in pixels).
    assert 0.75 < box.score < 0.9


def test_red_hue_wraps_around_zero():
    img = rect(image(), 100, 100, 20, 20, RED)
    assert FakeMarker().detect(frame(img)) == []
    red = MarkerSettings(hue_min=170, hue_max=10)
    (box,) = FakeMarker(red).detect(frame(img))
    assert (box.x1, box.y1) == (100, 100)


def test_settings_file(tmp_path):
    path = tmp_path / "marker.json"
    path.write_text(json.dumps({"hue_min": 170, "hue_max": 10, "min_area_px": 30}))
    s = MarkerSettings.from_file(path)
    assert (s.hue_min, s.hue_max, s.min_area_px, s.sat_min) == (170, 10, 30, 120)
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
