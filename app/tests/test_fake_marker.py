"""Fake tip model (infer/fake_marker.py) on synthetic images, and with Session."""

import dataclasses
import json
from pathlib import Path

import cv2
import numpy as np
import pytest
from isabet.cli import main
from isabet.contracts import Frame
from isabet.infer.fake_marker import PRESETS, FakeMarker, MarkerSettings, presets
from isabet.measures.scale import scaled_mm_per_px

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


# ---- red preset, size and shape (feat/fake-marker-robust) ----

MM = 0.25  # mm per px: the 5 x 3 mm strip is 20 x 12 px, 240 px
RED_S = MarkerSettings.from_file(Path("red"))


def red(img, **kw):
    return FakeMarker(RED_S).detect(frame(img), face=FACE, **kw)


def strip(img, cx, cy, angle_deg=0.0, size_px=(20, 12), color=RED):
    pts = cv2.boxPoints(((cx, cy), size_px, angle_deg)).astype(np.int32)
    cv2.fillPoly(img, [pts], color)
    return img


def plant(img, x=150, y=250):
    """One irregular blob: crossing stems with leaves on them, low fill. (A
    loose piece of the same colour, size and shape as the sticker cannot be
    told from it.)"""
    cv2.line(img, (x, y), (x + 90, y - 80), RED, 6)
    cv2.line(img, (x + 20, y - 70), (x + 80, y), RED, 5)
    for t, angle in ((0.25, 20), (0.5, 120), (0.75, 60)):
        c = (x + int(90 * t), y - int(80 * t))
        cv2.ellipse(img, c, (16, 6), angle, 0, 360, RED, -1)
    cv2.ellipse(img, (x + 50, y - 35), (16, 6), 150, 0, 360, RED, -1)
    return img


def test_red_preset_is_enes_measurement():
    assert "red" in presets()
    assert json.loads((PRESETS / "red.json").read_text()) == {
        "hue_min": 170,
        "hue_max": 1,
        "sat_min": 170,
        "sat_max": 255,
        "val_min": 110,
        "val_max": 255,
        "min_area_px": 60,
        "open_px": 3,
        "face_region_scale": 2.0,
    }
    # Size and shape keep their defaults.
    assert RED_S.marker_size_mm == (5.0, 3.0) and RED_S.fill_min == 0.6


def test_preset_name_and_file(tmp_path, monkeypatch):
    from isabet.live import _tip_model

    detector, name = _tip_model("fake-marker:red")
    assert name == "fake-marker" and detector.s == RED_S
    # A file of that name in the working folder wins over the preset.
    monkeypatch.chdir(tmp_path)
    Path("red").write_text(json.dumps({"min_area_px": 5}))
    assert MarkerSettings.from_file(Path("red")).min_area_px == 5
    with pytest.raises(OSError):
        MarkerSettings.from_file(Path("blue"))


def test_finds_the_5x3_mm_strip():
    img = strip(image(), 300, 220)
    (box,) = red(img, mm_per_px=MM)
    assert (box.x2 - box.x1, box.y2 - box.y1) == pytest.approx((20, 12), abs=1)
    assert box.score == pytest.approx(1.0, abs=0.05)
    assert red(img) == [red(img, mm_per_px=MM)[0]]  # no scale: min_area_px only


@pytest.mark.parametrize("angle", [15, 30, 45, 60, 90, 135])
def test_finds_the_strip_when_tilted(angle):
    (box,) = red(strip(image(), 300, 220, angle), mm_per_px=MM)
    assert box.x1 < 300 < box.x2 and box.y1 < 220 < box.y2
    assert box.score > 0.8  # fill of the rotated box, not of the upright one


def test_a_plant_is_rejected():
    assert red(plant(image()), mm_per_px=MM) == []
    assert red(plant(image())) == []  # by its shape alone, without a scale
    # Bigger than the strip, yet the strip is taken.
    img = strip(plant(image()), 400, 200)
    (box,) = red(img, mm_per_px=MM)
    assert (box.x1, box.y1) == pytest.approx((390, 194), abs=1)


def test_small_dots_are_rejected():
    img = image()
    for x in range(100, 500, 40):
        cv2.circle(img, (x, 120), 3, RED, -1)  # about 29 px each
    assert red(img, mm_per_px=MM) == []
    # Below min_area_px; with a lower min_area_px the size check still refuses
    # them: 29 px is about 0.12 x the 240 px expected.
    lax = FakeMarker(dataclasses.replace(RED_S, min_area_px=10))
    assert lax.detect(frame(img), face=FACE, mm_per_px=MM) == []
    assert lax.detect(frame(img), face=FACE)  # no scale: only min_area_px


def test_size_is_checked_against_the_scale():
    img = strip(image(), 300, 220, size_px=(60, 36))  # 9 x the area
    assert red(img, mm_per_px=MM) == []
    assert red(img, mm_per_px=MM / 3)  # 3x closer: then that is the strip's size
    assert red(img)  # no scale
    assert red(img, mm_per_px=float("nan"))  # unknown scale


def test_aspect_and_fill():
    square = rect(image(), 300, 200, 15, 15, RED)  # aspect 1: no square rule
    assert red(square, mm_per_px=MM)
    line = rect(image(), 250, 200, 80, 4, RED)  # aspect 20
    assert red(line) == []
    ring = cv2.circle(image(), (300, 220), 20, RED, 4)  # fill about 0.3
    assert red(ring) == []
    assert FakeMarker(dataclasses.replace(RED_S, fill_min=0.2)).detect(
        frame(ring), face=FACE
    )


@pytest.mark.parametrize(
    "bad",
    [
        {"marker_size_mm": [5]},
        {"marker_size_mm": [5, 0]},
        {"area_ratio_min": 0},
        {"area_ratio_min": 3, "area_ratio_max": 2},
        {"aspect_min": 0.5},
        {"aspect_min": 3, "aspect_max": 2},
        {"fill_min": 1.5},
    ],
)
def test_bad_size_and_shape_settings(bad):
    with pytest.raises(ValueError):
        MarkerSettings.from_mapping(bad)


def test_marker_size_from_json(tmp_path):
    path = tmp_path / "m.json"
    path.write_text(json.dumps({"marker_size_mm": [8, 4], "aspect_max": 4}))
    s = MarkerSettings.from_file(path)
    assert s.marker_size_mm == (8.0, 4.0) and s.aspect_max == 4


def test_session_passes_the_calibrated_scale():
    """Session gives the detector the calibrated scale, none before
    calibration: then only min_area_px limits a sticker far too big."""
    from test_session import DT, LEFT_EYE, PoseTracker, session

    img = rect(image(800, 600), int(LEFT_EYE[0]) - 30, 250, 60, 60, GREEN)
    seen = []

    class Spy(FakeMarker):
        def detect(self, frame, face=None, mm_per_px=None):
            seen.append(mm_per_px)
            return super().detect(frame, face=face, mm_per_px=mm_per_px)

    s = session(tracker=PoseTracker())
    s.tip_detector = Spy()
    outs = [s.process(Frame(i, i * DT, img)) for i in range(20)]
    cal = [o.step.state.value == "CALIBRATION" for o in outs]
    first_after = cal.index(False) + 1  # the detector runs before the step
    assert all(v is None for v in seen[:first_after])
    assert outs[0].tip is not None  # no scale yet: only min_area_px
    assert all(
        v == pytest.approx(s.machine.calibrated_mm_per_px(outs[-1].measures))
        for v in seen[first_after:]
    )
    assert outs[-1].tip is None  # 3600 px vs about 175 expected: rejected


# ---- T1 at 60 deg: the iris shrinks, the calibrated scale does not ----

IRIS_MM = 11.7  # any value: only the ratios matter
MM_CAL = IRIS_MM / 40  # calibration: 40 px iris
FACE_W_CAL = 400.0
# T1, head back 60 deg: iris -38 %, face width -26 %; the distance is the same,
# so the strip keeps its calibration size in pixels.
MM_IRIS_60 = IRIS_MM / (40 * 0.62)
MM_SCALED_60 = scaled_mm_per_px(MM_CAL, FACE_W_CAL, FACE_W_CAL * 0.74)


def strip_px(nearer=1.0):
    """The 5 x 3 mm strip at the face's depth (nearer: x linear size)."""
    return (5 / MM_CAL * nearer, 3 / MM_CAL * nearer)


def test_head_back_60_deg_true_size_strip_is_accepted():
    assert IRIS_MM / 40 == pytest.approx(MM_CAL)
    img = strip(image(), 300, 220, 10, size_px=strip_px())
    assert red(img, mm_per_px=MM_SCALED_60)  # area about 1.8 x expected
    # The old iris scale makes the expected area about 2.6 x too small: with the
    # old area_ratio_max 2.5 the real strip was refused (Enes's finding).
    old = FakeMarker(dataclasses.replace(RED_S, area_ratio_max=2.5))
    assert old.detect(frame(img), face=FACE, mm_per_px=MM_IRIS_60) == []
    assert old.detect(frame(img), face=FACE, mm_per_px=MM_SCALED_60)


def test_head_back_60_deg_strip_a_little_nearer():
    # The bottle 15 % nearer than the face: accepted with the calibrated scale
    # (about 2.4 x), refused with the iris one even at area_ratio_max 3 (3.4 x).
    img = strip(image(), 300, 220, 10, size_px=strip_px(1.15))
    assert RED_S.area_ratio_max == 3
    assert red(img, mm_per_px=MM_SCALED_60)
    assert red(img, mm_per_px=MM_IRIS_60) == []


# The green strip (10 x 4 mm, preset measured on Enes's green_cal run).
GREEN_S = MarkerSettings.from_file(Path("green"))
STRIP_GREEN = tuple(
    int(v) for v in cv2.cvtColor(np.uint8([[[40, 200, 200]]]), cv2.COLOR_HSV2BGR)[0, 0]
)


def green(img, **kw):
    return FakeMarker(GREEN_S).detect(frame(img), face=FACE, **kw)


def test_green_preset_values():
    assert "green" in presets() and "red" in presets()
    assert GREEN_S.marker_size_mm == (10.0, 4.0)
    assert (GREEN_S.hue_min, GREEN_S.hue_max) == (28, 52)
    assert (GREEN_S.area_ratio_min, GREEN_S.area_ratio_max) == (0.4, 3.0)
    assert (GREEN_S.aspect_max, GREEN_S.fill_min) == (4.5, 0.6)


@pytest.mark.parametrize("angle", [0, 35, 90])
def test_green_preset_finds_the_10x4_mm_strip(angle):
    img = strip(image(), 320, 240, angle, (10 / MM, 4 / MM), STRIP_GREEN)
    (box,) = green(img, mm_per_px=MM)
    assert box.cls == "tip" and box.score >= GREEN_S.fill_min


def test_green_preset_ignores_red_and_pure_green():
    # pure green (hue 60) is outside 28..52, like the red strip
    for color in (RED, GREEN):
        img = strip(image(), 320, 240, 0, (10 / MM, 4 / MM), color)
        assert green(img, mm_per_px=MM) == []


def test_green_preset_refuses_a_too_big_blob_and_a_thin_line():
    # expected 10 x 4 mm / 0.25**2 = 640 px
    big = rect(image(), 280, 200, 70, 70, STRIP_GREEN)  # 4900 px: 7.7x > 3
    assert green(big, mm_per_px=MM) == []
    # 3.9x: passed with Enes's area_ratio_max 5, refused at 3 (a green object
    # by the face); the strip itself was seen at most 1.45x on green_cal.
    near = strip(image(), 320, 240, 0, (100, 25), STRIP_GREEN)  # 2500 px, aspect 4
    assert green(near, mm_per_px=MM) == []
    ok = strip(image(), 320, 240, 0, (80, 20), STRIP_GREEN)  # 1600 px: 2.5x
    assert len(green(ok, mm_per_px=MM)) == 1
    line = strip(image(), 320, 240, 0, (60, 6), STRIP_GREEN)  # aspect 10 > 4.5
    assert green(line, mm_per_px=MM) == []
