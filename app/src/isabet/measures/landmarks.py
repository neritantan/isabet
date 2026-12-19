"""The only place for MediaPipe FaceLandmarker landmark indices.

Left and right always mean the person's anatomical side, never the image side.
In a non-mirrored image the person's right eye appears on the image's left.

The values below are the starting values; they are verified visually on a real
video in the perception work (docs/plan.md WP4, "Which points").
"""

from __future__ import annotations

import numpy as np

# Six EAR points per eye, in the order p1..p6 of Soukupová & Čech (2016):
# p1, p4 eye corners; p2, p3 upper lid; p5, p6 lower lid.
# p2 faces p6 and p3 faces p5.
RIGHT_EYE_EAR: tuple[int, int, int, int, int, int] = (33, 160, 158, 133, 153, 144)
LEFT_EYE_EAR: tuple[int, int, int, int, int, int] = (362, 385, 387, 263, 373, 380)

# Iris centres (the 478-point model; 468..477 are the iris points).
RIGHT_IRIS_CENTER = 468
LEFT_IRIS_CENTER = 473

# Four iris boundary points per eye, listed so that items 0/2 and 1/3 are the
# two opposite pairs. Which pair is horizontal is decided from the geometry at
# run time (measures.eye.iris_diameter_px), not here.
RIGHT_IRIS_BOUNDARY: tuple[int, int, int, int] = (469, 470, 471, 472)
LEFT_IRIS_BOUNDARY: tuple[int, int, int, int] = (474, 475, 476, 477)

NUM_LANDMARKS = 478


def to_pixels(normalized: np.ndarray, width: int, height: int) -> np.ndarray:
    """Normalised landmarks (N, >=2), x and y in 0..1, to pixel (N, 2) arrays.

    Measures are never computed in normalised coordinates: x and y are scaled
    by different factors unless the image is square.
    """
    pts = np.asarray(normalized, dtype=np.float64)
    return pts[:, :2] * np.array([width, height], dtype=np.float64)


# Blendshape names of the blink scores. MediaPipe names them after the
# subject's side (eyeBlinkLeft = the person's left eye) in an un-mirrored image.
LEFT_BLINK = "eyeBlinkLeft"
RIGHT_BLINK = "eyeBlinkRight"

# Face width: the face-oval points at the cheeks, on the person's right (234)
# and left (454). Used to scale the calibration mm_per_px (contracts README).
RIGHT_FACE_EDGE = 234
LEFT_FACE_EDGE = 454

# Squint scores (eye squeezed shut), same side convention as the blink scores.
LEFT_SQUINT = "eyeSquintLeft"
RIGHT_SQUINT = "eyeSquintRight"
