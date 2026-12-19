"""ONNX runner (infer/onnx_runner.py) with an untrained model built here, in
tmp_path, with the model card's input and output structure: no model file in
the repo.

The test model reads its input so the preparation can be checked: the tip
box scores the mean of input channel 0 (R when the card says RGB), the bottle
box the mean of channel 2, and a third box scores 0.1, under score_min. The
boxes themselves are constants in input pixels, so the letterbox mapping back
to the frame can be checked exactly.
"""

import hashlib
import json

import cv2
import numpy as np
import pytest
from isabet.contracts import Box, Frame
from isabet.infer.onnx_runner import (
    Card,
    ModelCardError,
    OnnxDropClassifier,
    OnnxTipDetector,
    decode,
    fit_frame,
    nms,
    prepare,
)

onnx = pytest.importorskip("onnx")
from onnx import TensorProto, helper

SIZE = 320
BOXES = [[100, 50, 120, 80], [10, 20, 200, 300], [0, 0, 5, 5]]  # input pixels
CLASSES = ["bottle", "tip"]
BOX_CLASS = [1, 0, 1]  # tip, bottle, tip


def build_model(path, size=SIZE, boxes=BOXES, box_class=BOX_CLASS):
    def const(name, values, dtype=TensorProto.FLOAT):
        arr = np.asarray(values)
        return helper.make_node(
            "Constant",
            [],
            [name],
            value=helper.make_tensor(name + "_v", dtype, arr.shape, arr.flatten()),
        )

    nodes = [
        const("boxes", np.asarray(boxes, np.float32)[None]),
        const("cls", np.asarray(box_class, np.float32).reshape(1, 3, 1)),
        const("low", np.full((1, 1, 1), 0.1, np.float32)),
        const("shape3", [1, 1, 1], TensorProto.INT64),
    ]
    for ch, name in ((0, "c0"), (2, "c2")):
        nodes += [
            const(f"{name}_s", [ch], TensorProto.INT64),
            const(f"{name}_e", [ch + 1], TensorProto.INT64),
            const(f"{name}_a", [1], TensorProto.INT64),
            helper.make_node(
                "Slice",
                ["images", f"{name}_s", f"{name}_e", f"{name}_a"],
                [f"{name}_x"],
            ),
            helper.make_node(
                "ReduceMean", [f"{name}_x"], [f"{name}_m"], axes=[1, 2, 3], keepdims=1
            ),
            helper.make_node("Reshape", [f"{name}_m", "shape3"], [name]),
        ]
    nodes += [
        helper.make_node("Concat", ["c0", "c2", "low"], ["scores"], axis=1),
        helper.make_node("Concat", ["boxes", "scores", "cls"], ["dets"], axis=2),
    ]
    graph = helper.make_graph(
        nodes,
        "tip_detector_test",
        [
            helper.make_tensor_value_info(
                "images", TensorProto.FLOAT, [1, 3, size, size]
            )
        ],
        [helper.make_tensor_value_info("dets", TensorProto.FLOAT, [1, 3, 6])],
    )
    model = helper.make_model(graph, opset_imports=[helper.make_opsetid("", 13)])
    model.ir_version = 8
    onnx.checker.check_model(model)
    onnx.save(model, str(path))
    return path


def write_card(folder, *, sha=None, classes=CLASSES, size=SIZE, **changes):
    model = folder / "tip_detector-0.0.1.onnx"
    if not model.exists():
        build_model(model, size=size)
    card = {
        "schema_version": 1,
        "model": "tip_detector",
        "model_no": 2,
        "version": "0.0.1",
        "files": {"onnx": model.name},
        "sha256": {"onnx": sha or hashlib.sha256(model.read_bytes()).hexdigest()},
        "mindspore_lite_version": "2.7.0",
        "input": {
            "shape": [1, 3, size, size],
            "dtype": "float32",
            "layout": "NCHW",
            "color": "RGB",
            "range": [0, 1],
            "resize": "letterbox",
        },
        "output": {
            "format": "xyxy_score_class",
            "classes": classes,
            "coords": "input_pixels",
        },
        "postprocess": {"score_min": 0.25, "nms_iou": 0.5},
    }
    for key, value in changes.items():
        section, _, field = key.partition("__")
        if field:
            card[section][field] = value
        else:
            card[section] = value
    path = folder / "model_card.json"
    path.write_text(json.dumps(card))
    return path


def portrait(color=(0, 0, 255)):  # BGR red, 1080 x 1920 like the phone
    return np.full((1920, 1080, 3), color, np.uint8)


def test_end_to_end_tip_box_in_frame_pixels(tmp_path):
    det = OnnxTipDetector.from_card(write_card(tmp_path))
    boxes = det.detect(Frame(0, 0, portrait()))
    # Letterbox: scale 320/1920 = 1/6, 180 px wide, centred: 70 px each side.
    pad = 114 / 255
    r_mean = (180 * 1.0 + 140 * pad) / 320  # red frame in channel 0 (R)
    assert [b.cls for b in boxes] == ["tip"]  # bottle (B mean) and 0.1 under 0.25
    (tip,) = boxes
    assert tip.score == pytest.approx(r_mean, abs=0.01)
    x1, y1, x2, y2 = BOXES[0]
    assert (tip.x1, tip.y1, tip.x2, tip.y2) == pytest.approx(
        ((x1 - 70) * 6, y1 * 6, (x2 - 70) * 6, y2 * 6), abs=0.5
    )
    assert det.name == "onnx:tip_detector-0.0.1"


def test_colour_order_follows_the_card(tmp_path):
    # A blue frame: channel 0 is B when the card says BGR, so the tip box
    # scores high; with RGB it would hold only the grey padding.
    card = write_card(tmp_path, input__color="BGR")
    (tip,) = OnnxTipDetector.from_card(card).detect(Frame(0, 0, portrait((255, 0, 0))))
    assert tip.cls == "tip" and tip.score > 0.7
    rgb = OnnxTipDetector.from_card(write_card(tmp_path))
    assert rgb.detect(Frame(0, 0, portrait((255, 0, 0))))[0].cls == "bottle"


def test_uc_is_the_tip_class(tmp_path):
    det = OnnxTipDetector.from_card(write_card(tmp_path, classes=["sise", "uc"]))
    assert det.detect(Frame(0, 0, portrait()))[0].cls == "tip"


@pytest.mark.parametrize("resize", ["letterbox", "stretch", "crop"])
@pytest.mark.parametrize("wh", [(1080, 1920), (1920, 1080), (640, 480)])
def test_fit_maps_frame_points_into_the_input_and_back(resize, wh):
    w, h = wh
    img = np.zeros((h, w, 3), np.uint8)
    px, py = int(w * 0.55), int(h * 0.45)  # inside the kept part for crop too
    cv2.circle(img, (px, py), max(w, h) // 40, (255, 255, 255), -1)
    out, fit = fit_frame(img, (SIZE, SIZE), resize, 114)
    assert out.shape == (SIZE, SIZE, 3)
    ys, xs = np.nonzero(out[:, :, 0] > 200)
    bx, by = fit.to_frame(np.array([xs.mean() + 0.5]), np.array([ys.mean() + 0.5]))
    tol = max(w, h) / SIZE  # one input pixel
    assert (bx[0], by[0]) == pytest.approx((px + 0.5, py + 0.5), abs=tol)


def test_letterbox_padding_is_centred_with_the_pad_value():
    out, fit = fit_frame(portrait(), (SIZE, SIZE), "letterbox", 114)
    assert (fit.ox, fit.oy) == (70, 0)
    assert (out[:, :70] == 114).all() and (out[:, 250:] == 114).all()
    assert (out[:, 70:250] == (0, 0, 255)).all()


def test_prepare_layout_range_and_dtype(tmp_path):
    path = write_card(
        tmp_path, input__range=[-1, 1], input__resize="stretch", input__color="RGB"
    )
    x, _ = prepare(portrait(), Card.load(path))
    assert x.shape == (1, 3, SIZE, SIZE) and x.dtype == np.float32
    assert x[0, 0].min() == pytest.approx(1) and x[0, 2].max() == pytest.approx(-1)


def test_sha256_mismatch_is_refused(tmp_path):
    path = write_card(tmp_path, sha="0" * 64)
    with pytest.raises(
        ModelCardError, match="sha256 .* does not match the card's 0000"
    ):
        OnnxTipDetector.from_card(path)


def test_a_card_off_the_schema_is_refused(tmp_path):
    path = write_card(tmp_path)
    card = json.loads(path.read_text())
    del card["output"]["coords"]
    card["input"]["layout"] = "CHW"
    path.write_text(json.dumps(card))
    with pytest.raises(ModelCardError) as e:
        Card.load(path)
    assert "'coords' is a required property" in str(e.value)
    assert "input/layout" in str(e.value)


@pytest.mark.parametrize(
    ("changes", "message"),
    [
        ({"model_no": 3}, "model_no 3, expected 2"),
        ({"files": {"onnx": "missing.onnx"}}, "not found"),
        ({"input__shape": [1, 3, 640, 640]}, "card says \\[1, 3, 640, 640\\]"),
        ({"input__dtype": "int8"}, "dtype int8 not supported"),
        ({"output__format": "boxes_v2"}, "format boxes_v2 not supported"),
    ],
)
def test_cards_the_runner_cannot_use(tmp_path, changes, message):
    with pytest.raises(ModelCardError, match=message):
        OnnxTipDetector.from_card(write_card(tmp_path, **changes))


def test_no_tip_class_is_refused(tmp_path):
    with pytest.raises(ModelCardError, match="no tip class"):
        OnnxTipDetector.from_card(write_card(tmp_path, classes=["bottle", "cap"]))


def test_decode_normalized_coords_nms_and_score_min(tmp_path):
    card = Card.load(write_card(tmp_path, output__coords="normalized"))
    _, fit = fit_frame(portrait(), (SIZE, SIZE), "letterbox", 114)
    rows = np.array(
        [
            [0.5, 0.5, 0.6, 0.6, 0.9, 1],
            [0.51, 0.51, 0.61, 0.61, 0.8, 1],  # overlaps the first: suppressed
            [0.3, 0.3, 0.35, 0.35, 0.7, 1],  # apart: kept
            [0.5, 0.5, 0.6, 0.6, 0.6, 0],  # other class: kept
            [0.1, 0.1, 0.2, 0.2, 0.2, 1],  # under score_min
        ]
    )
    boxes = decode(rows[None], card, fit, (1080, 1920))
    assert [(b.cls, b.score) for b in boxes] == [
        ("tip", 0.9),
        ("tip", 0.7),
        ("bottle", 0.6),
    ]
    assert boxes[0].x1 == pytest.approx((0.5 * SIZE - 70) * 6)
    with pytest.raises(ModelCardError, match="not \\[1, N, 6\\]"):
        decode(np.zeros((1, 3, 5)), card, fit, (1080, 1920))


def test_nms_keeps_the_best_of_overlapping_boxes():
    b = np.array([[0, 0, 10, 10], [1, 1, 11, 11], [20, 20, 30, 30]], float)
    assert nms(b, np.array([0.5, 0.9, 0.3]), 0.5) == [1, 2]
    assert nms(b, np.array([0.5, 0.9, 0.3]), 0.9) == [1, 0, 2]


def test_drop_classifier_is_a_skeleton(tmp_path):
    path = write_card(tmp_path, model_no=3)
    with pytest.raises(NotImplementedError, match="not agreed yet"):
        OnnxDropClassifier.from_card(path)


def test_the_tip_model_flag_selects_it(tmp_path):
    from isabet.live import _tip_model

    card = write_card(tmp_path)
    detector, name = _tip_model(f"onnx:{card}")
    assert isinstance(detector, OnnxTipDetector) and name == detector.name


def test_cli_refuses_a_bad_card(tmp_path, capsys):
    from isabet.cli import main
    from synthetic import write_video

    card = write_card(tmp_path, sha="f" * 64)
    video = write_video(tmp_path / "v.avi", n=1, size=(64, 48))
    code = main(
        ["run", "--source", "file", "--video", str(video), "--out-dir",
         str(tmp_path / "o"), "--tip-model", f"onnx:{card}"]
    )  # fmt: skip
    assert code == 2
    assert "sha256" in capsys.readouterr().err


def test_run_file_logs_the_onnx_tip(tmp_path):
    from isabet import pipeline
    from test_session import PoseTracker

    det = OnnxTipDetector.from_card(write_card(tmp_path))
    video = tmp_path / "v.avi"  # red frames: the test model's tip scores R
    w = cv2.VideoWriter(str(video), cv2.VideoWriter_fourcc(*"MJPG"), 30, (800, 600))
    for _ in range(3):
        w.write(np.full((600, 800, 3), (0, 0, 255), np.uint8))
    w.release()
    model = tmp_path / "m.task"
    model.write_bytes(b"x")
    pipeline.run_file(
        video,
        tmp_path / "o",
        tracker=PoseTracker(),
        model=model,
        mirrored=False,
        tip_detector=det,
        models={"tip_detector": det.name},
        log=lambda _: None,
    )
    lines = [
        json.loads(x) for x in (tmp_path / "o/frames.jsonl").read_text().splitlines()
    ]
    # 800 x 600 into 320: scale 0.4, 40 px bands above and below.
    x1, y1, x2, y2 = BOXES[0]
    cx, cy = (x1 + x2) / 2 / 0.4, ((y1 + y2) / 2 - 40) / 0.4
    tips = [x["tip"] for x in lines]
    assert all(t is not None for t in tips)
    assert (tips[0]["x"], tips[0]["y"]) == pytest.approx((cx, cy), abs=1)
    result = json.loads((tmp_path / "o/result.json").read_text())
    assert result["models"]["tip_detector"] == det.name


def test_box_class_contract():
    assert Box(0, 0, 1, 1, 0.5, "tip").cls == "tip"
