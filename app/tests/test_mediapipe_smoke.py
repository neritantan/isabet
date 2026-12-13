"""MediaPipe smoke test: the face model loads and a blank frame has no face.

Needs $ISABET_DATA/models/face_landmarker.task (`make model`). Skipped when the
file is missing, unless ISABET_REQUIRE_MODEL=1 (set in CI), where it fails.
Uses no images of people.
"""

import os

import numpy as np
import pytest
from isabet.paths import data_dir


def test_blank_frame_has_no_face():
    model = data_dir() / "models" / "face_landmarker.task"
    if not model.is_file():
        if os.environ.get("ISABET_REQUIRE_MODEL") == "1":
            pytest.fail(f"{model} missing; run `make model`")
        pytest.skip(f"{model} missing; run `make model`")

    import mediapipe as mp
    from mediapipe.tasks.python import BaseOptions, vision

    options = vision.FaceLandmarkerOptions(
        base_options=BaseOptions(model_asset_path=str(model)),
        running_mode=vision.RunningMode.VIDEO,
        num_faces=1,
        output_face_blendshapes=True,
        output_facial_transformation_matrixes=True,
    )
    blank = np.zeros((480, 640, 3), np.uint8)
    with vision.FaceLandmarker.create_from_options(options) as landmarker:
        for t_ms in (0, 33):
            image = mp.Image(image_format=mp.ImageFormat.SRGB, data=blank)
            result = landmarker.detect_for_video(image, t_ms)
            assert result.face_landmarks == []
            assert result.face_blendshapes == []
            assert result.facial_transformation_matrixes == []
