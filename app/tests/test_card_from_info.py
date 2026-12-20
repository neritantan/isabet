"""model_card.json from model_info.json (infer/card_from_info.py,
tools/card_from_info.py) with a fake model_info.json and a tiny model file
made here: no trained model in the repo."""

import hashlib
import importlib.util
import json
from pathlib import Path

import numpy as np
import pytest
from isabet.infer.card_from_info import CardInfoError, card_from_info, write_card
from isabet.infer.onnx_runner import card_errors

TOOL = Path(__file__).resolve().parents[2] / "tools" / "card_from_info.py"
SIZE = 64


def _tool():
    spec = importlib.util.spec_from_file_location("card_from_info_tool", TOOL)
    mod = importlib.util.module_from_spec(spec)
    spec.loader.exec_module(mod)
    return mod


def info(**output):
    return {
        "input": {
            "shape": [1, 3, SIZE, SIZE],
            "dtype": "float32",
            "layout": "NCHW",
            "color": "RGB",
            "range": [0, 1],
            "resize": "letterbox",
            "imgsz": SIZE,  # an isabet-train field the card has no place for
        },
        "output": {"classes": ["uc"], "runner_compatible": True, **output},
    }


def model_dir(tmp_path, name="uc", data=b"dummy onnx", model_info=None):
    folder = tmp_path / name
    folder.mkdir()
    (folder / f"{name}.onnx").write_bytes(data)
    (folder / "model_info.json").write_text(json.dumps(model_info or info()))
    return folder


def test_card_is_schema_valid_and_sha256_matches(tmp_path, schema_errors):
    folder = model_dir(tmp_path)
    warnings = []
    card = card_from_info(info(), folder, warn=warnings.append)
    assert schema_errors("model_card", card) == [] and card_errors(card) == []
    assert card["sha256"]["onnx"] == hashlib.sha256(b"dummy onnx").hexdigest()
    assert card["files"] == {"onnx": "uc.onnx"}
    assert (card["model"], card["model_no"], card["version"]) == ("uc", 2, "0.1.0")
    assert card["input"]["pad"] == 114 and "imgsz" not in card["input"]
    assert card["output"] == {
        "format": "xyxy_score_class",
        "classes": ["uc"],
        "coords": "input_pixels",
    }
    assert card["postprocess"] == {"score_min": 0.25, "nms_iou": 0.5}
    assert any("imgsz" in w for w in warnings)
    loaded = write_card(card, folder)
    assert loaded.model_file == folder / "uc.onnx"
    with pytest.raises(CardInfoError, match="exists"):
        write_card(card, folder)


def test_flags_and_ultralytics_names(tmp_path):
    data = info()
    del data["output"]["classes"]
    data["names"] = {"1": "bottle", "0": "uc"}
    data["mindspore_lite_version"] = "2.7.0"
    card = card_from_info(
        data, model_dir(tmp_path), version="1.2.3", score_min=0.4, nms_iou=0.6
    )
    assert card["output"]["classes"] == ["uc", "bottle"]
    assert card["version"] == "1.2.3"
    assert card["postprocess"] == {"score_min": 0.4, "nms_iou": 0.6}
    assert card["mindspore_lite_version"] == "2.7.0"


def test_runner_incompatible_export_is_refused(tmp_path):
    with pytest.raises(CardInfoError, match="runner_compatible is false"):
        card_from_info(info(runner_compatible=False), model_dir(tmp_path))


def test_bad_input_or_missing_model_is_refused(tmp_path):
    bad = info()
    bad["input"]["layout"] = "CHWN"
    with pytest.raises(CardInfoError, match="model_card.schema.json"):
        card_from_info(bad, model_dir(tmp_path))
    folder = tmp_path / "empty"
    folder.mkdir()
    with pytest.raises(CardInfoError, match="empty.onnx not found"):
        card_from_info(info(), folder)
    with pytest.raises(CardInfoError, match="output format"):
        card_from_info(info(format="xywh"), model_dir(tmp_path, "other"))


def _tiny_onnx(path):
    onnx = pytest.importorskip("onnx")
    from onnx import TensorProto, helper

    dets = np.asarray([[[10, 10, 20, 20, 0.9, 0]]], np.float32)
    graph = helper.make_graph(
        [
            helper.make_node(
                "Constant",
                [],
                ["dets"],
                value=helper.make_tensor(
                    "v", TensorProto.FLOAT, dets.shape, dets.flatten()
                ),
            ),
            helper.make_node("Identity", ["images"], ["unused"]),
        ],
        "tiny",
        [
            helper.make_tensor_value_info(
                "images", TensorProto.FLOAT, [1, 3, SIZE, SIZE]
            )
        ],
        [
            helper.make_tensor_value_info("dets", TensorProto.FLOAT, [1, 1, 6]),
            helper.make_tensor_value_info(
                "unused", TensorProto.FLOAT, [1, 3, SIZE, SIZE]
            ),
        ],
    )
    model = helper.make_model(graph, opset_imports=[helper.make_opsetid("", 13)])
    model.ir_version = 8
    onnx.save(model, str(path))
    return path.read_bytes()


def test_tool_writes_a_card_the_runner_loads(tmp_path, capsys):
    folder = tmp_path / "uc"
    folder.mkdir()
    data = _tiny_onnx(folder / "uc.onnx")
    (folder / "model_info.json").write_text(json.dumps(info()))
    assert _tool().main([str(folder), "--version", "0.2.0"]) == 0
    card = json.loads((folder / "model_card.json").read_text())
    assert card["sha256"]["onnx"] == hashlib.sha256(data).hexdigest()
    assert card["version"] == "0.2.0"
    assert "loads" in capsys.readouterr().out
    assert _tool().main([str(folder)]) == 1  # exists, no --force
    assert _tool().main([str(folder), "--force"]) == 0


def test_tool_reports_a_model_that_does_not_load(tmp_path, capsys):
    folder = model_dir(tmp_path)  # "dummy onnx" bytes
    assert _tool().main([str(folder)]) == 1
    assert "does not load" in capsys.readouterr().err


def test_tool_refuses_runner_incompatible(tmp_path, capsys):
    folder = model_dir(tmp_path, model_info=info(runner_compatible=False))
    assert _tool().main([str(folder)]) == 1
    assert "runner_compatible is false" in capsys.readouterr().err
    assert not (folder / "model_card.json").exists()
