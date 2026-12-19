"""Unit tests for isabet.measures on synthetic points (docs/plan.md §6, §11)."""

import itertools
import json
import math
from pathlib import Path

import numpy as np
import pytest
from isabet.measures import landmarks as lm
from isabet.measures.eye import (
    ear,
    face_eyes,
    face_width_px,
    iris_diameter_px,
    mean_valid,
)
from isabet.measures.pose import head_pose, rotation_from_pose
from isabet.measures.scale import (
    distance_mm,
    focal_px,
    mm_per_px,
    scale_focal,
    scaled_mm_per_px,
)

RULES = json.loads(
    (Path(__file__).resolve().parents[2] / "shared/rules/rules.json").read_text()
)
IRIS_MM = RULES["measures"]["iris_diameter_mm"]


def eye_points(width: float, vertical: float, x0: float = 100, y0: float = 200):
    """p1..p6 of an eye `width` wide whose two lid gaps are `vertical` pixels."""
    h = vertical / 2
    return [
        (x0, y0),  # p1 corner
        (x0 + width / 3, y0 - h),  # p2 upper
        (x0 + 2 * width / 3, y0 - h),  # p3 upper
        (x0 + width, y0),  # p4 corner
        (x0 + 2 * width / 3, y0 + h),  # p5 lower (faces p3)
        (x0 + width / 3, y0 + h),  # p6 lower (faces p2)
    ]


# --- landmarks -------------------------------------------------------------


def test_indices_unique_and_in_range():
    idx = [
        *lm.RIGHT_EYE_EAR,
        *lm.LEFT_EYE_EAR,
        lm.RIGHT_IRIS_CENTER,
        lm.LEFT_IRIS_CENTER,
        *lm.RIGHT_IRIS_BOUNDARY,
        *lm.LEFT_IRIS_BOUNDARY,
    ]
    assert len(idx) == len(set(idx)) == 22
    assert all(0 <= i < lm.NUM_LANDMARKS for i in idx)


def test_to_pixels_scales_axes_separately():
    px = lm.to_pixels(np.array([[0.5, 0.25, -0.1], [1.0, 1.0, 0.0]]), 640, 480)
    assert px.shape == (2, 2)
    np.testing.assert_allclose(px, [[320, 120], [640, 480]])


# --- EAR -------------------------------------------------------------------


def test_ear_open_eye_worked_example():
    assert ear(eye_points(30, 9)) == pytest.approx(0.30)


def test_ear_closed_eye_worked_example():
    assert ear(eye_points(30, 2)) == pytest.approx(4 / 60)
    assert ear(eye_points(30, 2)) == pytest.approx(0.067, abs=5e-4)


def test_ear_closed_threshold_example():
    assert 0.30 * RULES["ear"]["closed_ratio"] == pytest.approx(0.18)


def test_ear_invariant_to_rotation_and_scale():
    pts = np.array(eye_points(30, 9))
    t = math.radians(25)
    rot = np.array([[math.cos(t), -math.sin(t)], [math.sin(t), math.cos(t)]])
    assert ear(3 * pts @ rot.T + 7) == pytest.approx(0.30)


def test_ear_ignores_z():
    pts = np.c_[np.array(eye_points(30, 9)), np.arange(6)]
    assert ear(pts) == pytest.approx(0.30)


@pytest.mark.parametrize(
    "bad",
    [
        [(5, 5)] * 6,  # zero width
        eye_points(30, 9)[:5],  # too few points
        [(0, 0, 0)] * 2,
        [[float("nan"), 0]] * 6,
        "abc",
        None,
        [],
    ],
)
def test_ear_degenerate_is_none(bad):
    assert ear(bad) is None


# --- iris diameter ----------------------------------------------------------


def iris(center, radius, angle_deg=0.0, vertical_scale=1.0):
    """Four boundary points, items 0/2 and 1/3 opposite, rotated by angle."""
    t = math.radians(angle_deg)
    u = np.array([math.cos(t), math.sin(t)])
    v = np.array([-math.sin(t), math.cos(t)])
    c = np.asarray(center, dtype=float)
    r, rv = radius, radius * vertical_scale
    return [c + r * u, c - rv * v, c - r * u, c + rv * v]


def test_iris_uses_pair_parallel_to_corner_line():
    # Lids clip the vertical diameter to 60 % of the horizontal one.
    b = iris((50, 50), 20, vertical_scale=0.6)
    assert iris_diameter_px(b, [(0, 50), (100, 50)]) == pytest.approx(40)


def test_iris_pair_choice_follows_the_eye_not_the_point_order():
    # Same eye, boundary listed starting from the vertical pair.
    b = iris((50, 50), 20, vertical_scale=0.6)
    b = b[1:] + b[:1]
    assert iris_diameter_px(b, [(0, 50), (100, 50)]) == pytest.approx(40)


@pytest.mark.parametrize("angle", [-60, -30, 0, 30, 60, 90])
def test_iris_with_tilted_eye(angle):
    t = math.radians(angle)
    corners = [(0, 0), (100 * math.cos(t), 100 * math.sin(t))]
    b = iris((50, 50), 20, angle_deg=angle, vertical_scale=0.5)
    assert iris_diameter_px(b, corners) == pytest.approx(40)


@pytest.mark.parametrize(
    "boundary,corners",
    [
        (iris((0, 0), 20), [(5, 5), (5, 5)]),  # zero-width eye
        ([(1, 1)] * 4, [(0, 0), (10, 0)]),  # collapsed iris
        (iris((0, 0), 20)[:3], [(0, 0), (10, 0)]),
        ([[float("inf"), 0]] * 4, [(0, 0), (10, 0)]),
        (None, None),
    ],
)
def test_iris_degenerate_is_none(boundary, corners):
    assert iris_diameter_px(boundary, corners) is None


def test_mean_valid():
    assert mean_valid([40.0, 42.0]) == 41.0
    assert mean_valid([None, 42.0]) == 42.0
    assert mean_valid([None, None]) is None


def synthetic_face(ear_r=0.30, ear_l=0.30, iris_r=40.0, iris_l=42.0):
    """478 points with only the indices the measures use filled in."""
    pts = np.zeros((lm.NUM_LANDMARKS, 3))
    for idx, x0, e, d, centre in (
        (lm.RIGHT_EYE_EAR, 200, ear_r, iris_r, lm.RIGHT_IRIS_CENTER),
        (lm.LEFT_EYE_EAR, 400, ear_l, iris_l, lm.LEFT_IRIS_CENTER),
    ):
        pts[list(idx), :2] = eye_points(60, e * 60, x0=x0, y0=300)
        bnd = (
            lm.RIGHT_IRIS_BOUNDARY if idx is lm.RIGHT_EYE_EAR else lm.LEFT_IRIS_BOUNDARY
        )
        pts[list(bnd), :2] = iris((x0 + 30, 300), d / 2, vertical_scale=0.7)
        pts[centre, :2] = (x0 + 30, 300)
    return pts


def test_face_eyes():
    out = face_eyes(synthetic_face(ear_r=0.30, ear_l=4 / 60))
    assert out["ear_r"] == pytest.approx(0.30)
    assert out["ear_l"] == pytest.approx(4 / 60)
    assert out["iris_px"] == pytest.approx(41.0)


def test_face_eyes_one_eye_degenerate():
    pts = synthetic_face()
    pts[list(lm.LEFT_IRIS_BOUNDARY), :2] = 0
    pts[list(lm.LEFT_EYE_EAR), :2] = 0
    out = face_eyes(pts)
    assert out["ear_l"] is None
    assert out["iris_px"] == pytest.approx(40.0)


def test_face_eyes_wrong_shape():
    assert face_eyes(np.zeros((10, 2))) == {
        "ear_l": None,
        "ear_r": None,
        "iris_px": None,
    }


# --- scale and distance (§6, §11) ------------------------------------------


def test_focal_worked_example():
    assert focal_px(576, 500, 210) == pytest.approx(1371.43, abs=0.01)


def test_distance_worked_example():
    assert distance_mm(40, IRIS_MM, 1371) == pytest.approx(401, abs=0.1)


def test_scale_worked_example():
    assert mm_per_px(41, IRIS_MM) == pytest.approx(0.285, abs=5e-4)
    assert distance_mm(41, IRIS_MM, 1371) == pytest.approx(391, abs=0.5)
    # 30 px at 40 px iris scale ~ 8.8 mm
    assert 30 * mm_per_px(40, IRIS_MM) == pytest.approx(8.8, abs=0.05)


def test_halving_image_and_focal_keeps_distance():
    f_half = scale_focal(1371, 1920, 960)
    assert f_half == pytest.approx(685.5)
    assert distance_mm(20, IRIS_MM, f_half) == pytest.approx(
        distance_mm(40, IRIS_MM, 1371)
    )


@pytest.mark.parametrize("iris_px", [None, 0, -3, float("nan")])
def test_scale_unknown_iris_is_none(iris_px):
    assert mm_per_px(iris_px, IRIS_MM) is None
    assert distance_mm(iris_px, IRIS_MM, 1371) is None


@pytest.mark.parametrize("f", [None, 0, -1, float("inf")])
def test_distance_unknown_focal_is_none(f):
    assert distance_mm(40, IRIS_MM, f) is None
    assert scale_focal(f, 1920, 960) is None


def test_focal_degenerate_is_none():
    assert focal_px(576, 500, 0) is None


# --- head pose --------------------------------------------------------------

ANGLES = [0, 15, -15, 30, -30, 60, -60]


def as_4x4(rot, scale=1.0, t=(1.0, -2.0, -40.0)):
    m = np.eye(4)
    m[:3, :3] = scale * rot
    m[:3, 3] = t
    return m


@pytest.mark.parametrize("axis", ["pitch", "yaw", "roll"])
@pytest.mark.parametrize("deg", ANGLES)
def test_head_pose_single_axis_round_trip(axis, deg):
    want = {"pitch": 0.0, "yaw": 0.0, "roll": 0.0, axis: float(deg)}
    pose = head_pose(
        as_4x4(rotation_from_pose(want["pitch"], want["yaw"], want["roll"]))
    )
    assert pose is not None
    assert pose.pitch_deg == pytest.approx(want["pitch"], abs=1e-9)
    assert pose.yaw_deg == pytest.approx(want["yaw"], abs=1e-9)
    assert pose.roll_deg == pytest.approx(want["roll"], abs=1e-9)


@pytest.mark.parametrize(
    "pitch,yaw,roll", list(itertools.product([-30, 15, 60], [-15, 30], [-30, 15]))
)
def test_head_pose_combined_round_trip_with_scale_and_noise(pitch, yaw, roll):
    rng = np.random.default_rng(abs(pitch * 10_000 + yaw * 100 + roll))
    m = as_4x4(rotation_from_pose(pitch, yaw, roll), scale=1.7)
    m[:3, :3] += rng.normal(scale=1e-4, size=(3, 3))
    pose = head_pose(m)
    assert pose.pitch_deg == pytest.approx(pitch, abs=0.05)
    assert pose.yaw_deg == pytest.approx(yaw, abs=0.05)
    assert pose.roll_deg == pytest.approx(roll, abs=0.05)


def test_pitch_positive_when_face_turns_up():
    """Head tilted back: the face normal (+z of the face) points up (+y)."""
    pose = head_pose(as_4x4(rotation_from_pose(30, 0, 0)))
    normal = rotation_from_pose(30, 0, 0)[:, 2]
    assert normal[1] > 0
    assert pose.pitch_deg == pytest.approx(30)


def test_yaw_positive_when_face_turns_to_image_right():
    normal = rotation_from_pose(0, 30, 0)[:, 2]
    assert normal[0] > 0


def test_head_pose_accepts_3x3():
    assert head_pose(np.eye(3)) == (0.0, 0.0, 0.0)


def test_head_pose_gimbal_lock_does_not_crash():
    pose = head_pose(as_4x4(rotation_from_pose(90, 20, 0)))
    assert pose.pitch_deg == pytest.approx(90)


@pytest.mark.parametrize(
    "bad",
    [
        np.zeros((4, 4)),
        np.diag([1.0, 1.0, 0.0, 1.0]),  # rank-deficient
        np.diag([1.0, 1.0, -1.0, 1.0]),  # reflection
        np.full((4, 4), np.nan),
        np.eye(2),
        "x",
        None,
    ],
)
def test_head_pose_degenerate_is_none(bad):
    assert head_pose(bad) is None


# ---- face width and the guidance scale ([Estimate], validated on T3) ----


def test_face_width_px_from_cheek_points():
    pts = np.zeros((lm.NUM_LANDMARKS, 2))
    pts[lm.RIGHT_FACE_EDGE] = (100.0, 500.0)
    pts[lm.LEFT_FACE_EDGE] = (400.0, 900.0)
    assert face_width_px(pts) == pytest.approx(500.0)
    pts[lm.LEFT_FACE_EDGE] = pts[lm.RIGHT_FACE_EDGE]
    assert face_width_px(pts) is None  # degenerate
    assert face_width_px(np.zeros((10, 2))) is None  # not a face mesh


def test_scaled_mm_per_px_formula():
    # mm_per_px = mm_per_px_calib x face_width_calib / face_width
    assert scaled_mm_per_px(0.3, 400.0, 400.0) == pytest.approx(0.3)
    assert scaled_mm_per_px(0.3, 400.0, 300.0) == pytest.approx(0.4)  # further
    assert scaled_mm_per_px(0.3, 400.0, 500.0) == pytest.approx(0.24)  # closer


def test_scaled_mm_per_px_follows_distance_not_the_iris():
    # The calibration scale converts a known size at calibration; when the
    # face moves, a real length L at the face stays L mm in the new frame.
    iris_mm, iris_calib, fw_calib = 11.7, 40.0, 400.0
    calib = mm_per_px(iris_calib, iris_mm)
    for k in (0.5, 0.8, 1.0, 1.25):  # image scale change of the whole face
        length_px = 200.0 * k  # e.g. a 200 px gap at calibration size
        s = scaled_mm_per_px(calib, fw_calib, fw_calib * k)
        assert length_px * s == pytest.approx(200.0 * calib)


@pytest.mark.parametrize(
    "args",
    [
        (None, 400.0, 400.0),
        (0.3, None, 400.0),
        (0.3, 400.0, None),
        (0.3, 400.0, 0.0),
        (0.3, 0.0, 400.0),
        (-0.3, 400.0, 400.0),
        (math.nan, 400.0, 400.0),
        (0.3, 400.0, math.inf),
    ],
)
def test_scaled_mm_per_px_unknown_is_none(args):
    assert scaled_mm_per_px(*args) is None
