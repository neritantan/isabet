"""The two-stage detector against the frozen models' own reference
(pytest -m data; not in CI): uc/crop.py, the file used in training, and the
frames and results of android_ref, under $ISABET_DATA/models/real_v2."""

import importlib.util
import json
import sys

import cv2
import numpy as np
import pytest
from isabet.contracts import Box, Frame
from isabet.infer.two_stage import (
    BoxHolder,
    TwoStageTip,
    crop_image,
    crop_matrix,
    to_frame,
)
from isabet.paths import data_dir

pytestmark = pytest.mark.data
CASES = [
    "empty",
    "tip_up",
    "tip_side",
    "tip_diagonal",
    "large_downscale",
    "crop_past_edge",
    "far_masked",
]


@pytest.fixture(scope="module")
def root():
    root = data_dir() / "models" / "real_v2"
    if not (root / "android_ref" / "cases.json").is_file():
        pytest.skip("no frozen models under $ISABET_DATA/models/real_v2")
    return root


@pytest.fixture(scope="module")
def ref(root):
    return json.loads((root / "android_ref" / "cases.json").read_text())


@pytest.fixture(scope="module")
def crop_py(root):
    sys.dont_write_bytecode = True  # leave the models folder as it is
    spec = importlib.util.spec_from_file_location("crop_ref", root / "uc" / "crop.py")
    mod = importlib.util.module_from_spec(spec)
    spec.loader.exec_module(mod)
    return mod


def test_geometry(ref):
    for g in ref["geometry"]:
        m = crop_matrix(g["bottle"], 320, 0.25)
        assert m.ravel() == pytest.approx(np.ravel(g["M_2x3"]), abs=1e-3)
        crop = m @ [*g["frame_point"], 1]
        assert crop == pytest.approx(g["crop_point"], abs=0.01)
        assert to_frame(m, *crop) == pytest.approx(g["frame_point"], abs=1e-3)


def test_box_age_rule(ref):
    for r in ref["box_age_rule"]:
        h = BoxHolder(ref["thresholds"]["max_box_age_ms"])
        if r["last_sise"]:
            box = Box(0, 0, 1, 1, 1, "bottle") if r["last_sise"]["bottle"] else None
            h.put(r["last_sise"]["frame_ms"], box)
        assert (h.get(r["now_ms"]) is not None) is r["use_box"], r["why"]


@pytest.mark.parametrize("name", CASES)
def test_reference_frame(root, ref, crop_py, name):
    case = next(c for c in ref["cases"] if c["case"] == name)
    bgr = cv2.imread(str(root / "android_ref" / name / "frame.png"))
    found = TwoStageTip.from_frozen(root / "FROZEN.json").detect(Frame(0, 0, bgr))
    if case["bottle_frame_px"] is None:
        assert found == []
        return
    tip, bottle = found
    xyxy = (bottle.x1, bottle.y1, bottle.x2, bottle.y2)
    assert xyxy == pytest.approx(case["bottle_frame_px"][:4], abs=0.05)
    x, y, score = case["onnx_tip_frame_px"]
    assert ((tip.x1 + tip.x2) / 2, (tip.y1 + tip.y2) / 2) == pytest.approx(
        (x, y), abs=0.05
    )
    assert tip.score == pytest.approx(score, abs=0.001)
    # The crop: the same pixels as the training code, on the same box.
    m = crop_matrix(xyxy, 320, 0.25)
    assert np.array_equal(m, crop_py.crop_matrix(xyxy))
    crop = crop_image(bgr, m, 320, 114)
    assert np.array_equal(crop, crop_py.crop_image(bgr, m))
