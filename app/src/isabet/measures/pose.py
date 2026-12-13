"""Head pitch, yaw and roll from MediaPipe's 4x4 facial transformation matrix.

Coordinate frame (MediaPipe face geometry, OpenGL-like camera frame):
x to the right of the image, y up, z out of the screen towards the viewer.
The canonical face looks along +z (towards the camera) with y up.

Decomposition: R = Ry(a) @ Rx(b) @ Rz(c) (yaw about y, then pitch about x,
then roll about z, intrinsic). Reported angles, in degrees:
  pitch_deg = -b : > 0 when the head is tilted back (face turns upwards);
  yaw_deg   =  a : > 0 when the face turns towards image +x (image right);
  roll_deg  =  c : > 0 counter-clockwise as seen by the camera.
The sign of pitch is the one the guidance rules rely on; it is checked on real
video in the perception work. Gimbal lock is at pitch = +-90 deg.
"""

from __future__ import annotations

import math
from typing import NamedTuple

import numpy as np


class HeadPose(NamedTuple):
    pitch_deg: float
    yaw_deg: float
    roll_deg: float


def _rotation(matrix) -> np.ndarray | None:
    try:
        m = np.asarray(matrix, dtype=np.float64)
    except (TypeError, ValueError):
        return None
    if m.shape not in ((4, 4), (3, 3)) or not np.all(np.isfinite(m)):
        return None
    r = m[:3, :3]
    # Orthonormalise: the matrix may carry scale and numerical noise.
    try:
        u, s, vt = np.linalg.svd(r)
    except np.linalg.LinAlgError:
        return None
    if s[-1] <= s[0] * 1e-9:  # rank-deficient: no rotation to recover
        return None
    rot = u @ vt
    if np.linalg.det(rot) < 0:  # a reflection, not a rotation
        return None
    return rot


def head_pose(matrix) -> HeadPose | None:
    """Pitch/yaw/roll in degrees, or None for malformed or degenerate input."""
    r = _rotation(matrix)
    if r is None:
        return None
    b = math.asin(max(-1.0, min(1.0, -r[1, 2])))
    if math.cos(b) > 1e-9:
        a = math.atan2(r[0, 2], r[2, 2])
        c = math.atan2(r[1, 0], r[1, 1])
    else:  # gimbal lock: yaw and roll share one axis; put it all in yaw
        a = math.atan2(-r[2, 0], r[0, 0])
        c = 0.0
    return HeadPose(-math.degrees(b), math.degrees(a), math.degrees(c))


def rotation_from_pose(pitch_deg: float, yaw_deg: float, roll_deg: float) -> np.ndarray:
    """The inverse of head_pose: a 3x3 rotation for the given angles."""
    a, b, c = math.radians(yaw_deg), -math.radians(pitch_deg), math.radians(roll_deg)
    ry = np.array(
        [[math.cos(a), 0, math.sin(a)], [0, 1, 0], [-math.sin(a), 0, math.cos(a)]]
    )
    rx = np.array(
        [[1, 0, 0], [0, math.cos(b), -math.sin(b)], [0, math.sin(b), math.cos(b)]]
    )
    rz = np.array(
        [[math.cos(c), -math.sin(c), 0], [math.sin(c), math.cos(c), 0], [0, 0, 1]]
    )
    return ry @ rx @ rz
