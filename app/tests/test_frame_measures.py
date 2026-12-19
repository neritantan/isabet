"""frame_measures on synthetic landmarks (plan §11 worked examples)."""

import math

import numpy as np
import pytest
from isabet.measures.frame import frame_measures
from isabet.measures.pose import rotation_from_pose
from synthetic import face_points

F = 1371.0
IRIS_MM = 11.7


def test_no_face_gives_all_none():
    m = frame_measures(5, 2, None, iris_mm=IRIS_MM, f_px=F)
    assert (m.t_ms, m.i, m.face) == (5, 2, False)
    assert all(v is None for k, v in vars(m).items() if k not in ("t_ms", "i", "face"))


def test_face_measures_from_synthetic_points():
    pose = np.eye(4)
    pose[:3, :3] = rotation_from_pose(30, -10, 5)
    m = frame_measures(
        100,
        3,
        face_points(gap_l=2.0, gap_r=9.0, iris_d=40.0),
        {"eyeBlinkLeft": 0.9, "eyeBlinkRight": 0.1},
        pose,
        iris_mm=IRIS_MM,
        f_px=F,
    )
    assert m.face
    assert m.ear_r == pytest.approx(0.30)
    assert m.ear_l == pytest.approx(2.0 / 30)
    assert m.iris_px == pytest.approx(40.0)
    assert m.mm_per_px == pytest.approx(11.7 / 40)
    assert m.dist_mm == pytest.approx(1371 * 11.7 / 40)  # ~401 mm
    assert (m.eye_l.x, m.eye_l.y) == (500, 400)
    assert (m.eye_r.x, m.eye_r.y) == (300, 400)
    assert (m.blink_score_l, m.blink_score_r) == (0.9, 0.1)
    assert m.pitch_deg == pytest.approx(30)
    assert m.yaw_deg == pytest.approx(-10)
    assert m.roll_deg == pytest.approx(5)
    assert m.blink is None  # needs calibration


def test_unknown_focal_length_leaves_distance_none():
    m = frame_measures(0, 0, face_points(), iris_mm=IRIS_MM, f_px=None)
    assert m.dist_mm is None
    assert m.mm_per_px == pytest.approx(11.7 / 40)


def test_missing_blendshapes_and_matrix():
    m = frame_measures(0, 0, face_points(), None, None, iris_mm=IRIS_MM, f_px=F)
    assert m.blink_score_l is None and m.blink_score_r is None
    assert m.pitch_deg is None


def test_bad_values_do_not_crash():
    pts = face_points()
    pts[473] = (math.nan, 1, 0)
    m = frame_measures(
        0,
        0,
        pts,
        {"eyeBlinkLeft": math.nan, "eyeBlinkRight": 1.0000001},
        np.zeros((4, 4)),
        iris_mm=IRIS_MM,
        f_px=F,
    )
    assert m.eye_l is None
    assert m.blink_score_l is None
    assert m.blink_score_r == 1.0
    assert m.pitch_deg is None


def test_squint_scores_by_anatomical_side():
    m = frame_measures(
        0,
        0,
        face_points(),
        {"eyeSquintLeft": 0.7, "eyeSquintRight": 1.4},
        iris_mm=IRIS_MM,
        f_px=None,
    )
    assert m.squint_score_l == pytest.approx(0.7)
    assert m.squint_score_r == 1.0  # clipped to the schema range
    assert m.face_luma is None  # no image given
    assert m.face_width_px == pytest.approx(400.0)


def test_face_luma_from_image():
    from isabet.measures.light import face_luma

    img = np.zeros((600, 800, 3), np.uint8)
    pts = face_points()
    x1, y1 = pts[:, :2].min(axis=0).astype(int)
    x2, y2 = pts[:, :2].max(axis=0).astype(int)
    img[y1 : y2 + 1, x1 : x2 + 1] = (0, 0, 200)  # pure red face box in BGR
    assert face_luma(img, pts) == pytest.approx(0.299 * 200)
    m = frame_measures(0, 0, pts, iris_mm=IRIS_MM, f_px=None, bgr=img)
    assert m.face_luma == pytest.approx(0.299 * 200)


def test_face_luma_outside_image_is_none():
    from isabet.measures.light import face_luma

    img = np.zeros((10, 10, 3), np.uint8)
    assert face_luma(img, np.array([[50.0, 50.0], [60.0, 70.0]])) is None
