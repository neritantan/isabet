"""MediaPipe FaceLandmarker in VIDEO mode (Tasks API only, docs/plan.md WP4)."""

from __future__ import annotations

from dataclasses import dataclass
from pathlib import Path
from typing import Self

import cv2
import mediapipe as mp
import numpy as np
from mediapipe.tasks.python import BaseOptions, vision

from isabet.measures import landmarks as lm
from isabet.paths import data_dir


def default_model_path() -> Path:
    return data_dir() / "models" / "face_landmarker.task"


@dataclass(frozen=True)
class FaceResult:
    """One face in original-frame pixels.

    points: (478, 3); x, y in pixels of the frame given to `detect` (origin
    top-left, x right, y down); z is MediaPipe's relative depth scaled by the
    frame width, as MediaPipe defines it.
    blendshapes: MediaPipe category name -> score (0..1); names follow the
    subject's side (eyeBlinkLeft = the person's left eye) per MediaPipe.
    matrix: 4x4 facial transformation matrix, or None.
    """

    points: np.ndarray
    blendshapes: dict[str, float]
    matrix: np.ndarray | None


class FaceLandmarkerVideo:
    """Runs FaceLandmarker on frames in order with increasing timestamps."""

    def __init__(self, model_path: str | Path | None = None) -> None:
        path = Path(model_path) if model_path else default_model_path()
        if not path.is_file():
            raise FileNotFoundError(f"{path} (run `make setup`)")
        self.model_path = path
        options = vision.FaceLandmarkerOptions(
            base_options=BaseOptions(model_asset_path=str(path)),
            running_mode=vision.RunningMode.VIDEO,
            num_faces=1,
            output_face_blendshapes=True,
            output_facial_transformation_matrixes=True,
        )
        self._landmarker = vision.FaceLandmarker.create_from_options(options)

    def detect(self, bgr: np.ndarray, t_ms: int) -> FaceResult | None:
        """Landmarks of the one face in `bgr`, or None if there is none.

        The frame can be any size; coordinates come back in its pixels because
        MediaPipe returns normalised coordinates of the whole image.
        """
        h, w = bgr.shape[:2]
        rgb = np.ascontiguousarray(cv2.cvtColor(bgr, cv2.COLOR_BGR2RGB))
        image = mp.Image(image_format=mp.ImageFormat.SRGB, data=rgb)
        result = self._landmarker.detect_for_video(image, int(t_ms))
        if not result.face_landmarks:
            return None
        face = result.face_landmarks[0]
        if len(face) != lm.NUM_LANDMARKS:
            return None
        norm = np.array([[p.x, p.y, p.z] for p in face], dtype=np.float64)
        points = np.column_stack([lm.to_pixels(norm, w, h), norm[:, 2] * w])
        shapes = {}
        if result.face_blendshapes:
            shapes = {
                c.category_name: float(c.score) for c in result.face_blendshapes[0]
            }
        matrix = None
        if result.facial_transformation_matrixes:
            matrix = np.asarray(
                result.facial_transformation_matrixes[0], dtype=np.float64
            )
        return FaceResult(points=points, blendshapes=shapes, matrix=matrix)

    def close(self) -> None:
        self._landmarker.close()

    def __enter__(self) -> Self:
        return self

    def __exit__(self, *_exc) -> None:
        self.close()
