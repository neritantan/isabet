"""model_card.json from isabet-train's model_info.json (tools/card_from_info.py).

A trained model arrives as $ISABET_DATA/models/<name>/ with <name>.onnx,
best.pt and model_info.json. The card written next to them
(shared/contracts/model_card.schema.json) is what onnx_runner reads:

- model: <name> (the folder name), model_no 2, version from the caller;
- files.onnx: <name>.onnx, sha256.onnx recomputed from the file;
- input: model_info.input, keeping the schema's fields (pad 114 added for a
  letterbox input that does not give one);
- output: format xyxy_score_class, the classes of model_info, coords
  input_pixels (Ultralytics exports boxes in pixels of the letterboxed input);
- postprocess: score_min / nms_iou from the caller. The export already ran
  NMS; running it again at the same IoU changes nothing.

A model_info.json whose output.runner_compatible is false is refused: the
export does not have the [1, N, 6] output the runner decodes.
"""

from __future__ import annotations

import json
from collections.abc import Mapping
from pathlib import Path

from isabet.infer.onnx_runner import (
    DEFAULT_PAD,
    FORMATS,
    TIP_CLASSES,
    Card,
    card_errors,
    sha256_of,
)
from isabet.paths import CONTRACTS

DEFAULT_VERSION = "0.1.0"
DEFAULT_SCORE_MIN = 0.25
DEFAULT_NMS_IOU = 0.5
UNKNOWN_MS_LITE = "unknown"
FORMAT = FORMATS[0]  # xyxy_score_class


class CardInfoError(ValueError):
    """model_info.json cannot be turned into a usable model card."""


def _input_fields() -> set[str]:
    schema = json.loads(
        (CONTRACTS / "model_card.schema.json").read_text(encoding="utf-8")
    )
    return set(schema["properties"]["input"]["properties"])


def _classes(info: Mapping) -> list[str]:
    out = info.get("output") or {}
    names = out.get("classes", info.get("classes", info.get("names")))
    if isinstance(names, Mapping):  # Ultralytics {index: name}
        names = [names[k] for k in sorted(names, key=int)]
    if not isinstance(names, list) or not names:
        raise CardInfoError(
            "model_info.json: no classes (output.classes, classes or names)"
        )
    return [str(n) for n in names]


def card_from_info(
    info: Mapping,
    model_dir: Path,
    *,
    version: str = DEFAULT_VERSION,
    score_min: float = DEFAULT_SCORE_MIN,
    nms_iou: float = DEFAULT_NMS_IOU,
    mindspore_lite_version: str | None = None,
    warn=lambda s: None,
) -> dict:
    """The card for model_dir (folder named after the model), from its
    model_info.json content. Raises CardInfoError when it cannot be made or
    does not match the schema."""
    model_dir = Path(model_dir)
    name = model_dir.name
    out = info.get("output") or {}
    if out.get("runner_compatible") is False:
        raise CardInfoError(
            f"{model_dir}/model_info.json: output.runner_compatible is false; "
            "this export cannot be run by infer/onnx_runner.py"
        )
    if "runner_compatible" not in out:
        warn("WARNING: model_info.json does not say output.runner_compatible")
    fmt = out.get("format")
    if fmt is not None and fmt != FORMAT:
        raise CardInfoError(
            f"{model_dir}/model_info.json: output format {fmt}, the runner "
            f"decodes only {FORMAT}"
        )
    onnx = model_dir / f"{name}.onnx"
    if not onnx.is_file():
        raise CardInfoError(f"{onnx} not found")
    if not isinstance(info.get("input"), Mapping):
        raise CardInfoError(f"{model_dir}/model_info.json: no input section")
    fields = _input_fields()
    inp = {k: v for k, v in info["input"].items() if k in fields}
    dropped = sorted(set(info["input"]) - fields)
    if dropped:
        warn(f"model_info.json input fields not in the card: {', '.join(dropped)}")
    if inp.get("resize") == "letterbox":
        inp.setdefault("pad", DEFAULT_PAD)
    ms_lite = mindspore_lite_version or info.get("mindspore_lite_version")
    if not ms_lite:
        ms_lite = UNKNOWN_MS_LITE
        warn(
            "WARNING: no MindSpore Lite version (model_info.json or the flag); the "
            f'card says "{UNKNOWN_MS_LITE}" (fine for ONNX on the PC, not for Android)'
        )
    card = {
        "schema_version": 1,
        "model": name,
        "model_no": 2,
        "version": version,
        "files": {"onnx": onnx.name},
        "sha256": {"onnx": sha256_of(onnx)},
        "mindspore_lite_version": str(ms_lite),
        "input": inp,
        "output": {
            "format": FORMAT,
            "classes": _classes(info),
            "coords": "input_pixels",
        },
        "postprocess": {"score_min": score_min, "nms_iou": nms_iou},
    }
    errors = card_errors(card)
    if errors:
        raise CardInfoError(
            "the card does not match model_card.schema.json:\n  " + "\n  ".join(errors)
        )
    return card


def has_tip_class(card: Mapping) -> bool:
    return bool(set(card["output"]["classes"]) & set(TIP_CLASSES))


def write_card(card: Mapping, model_dir: Path, *, force: bool = False) -> Card:
    """Writes model_dir/model_card.json and loads it back as the runner does
    (schema, sha256, input checks). Refuses to overwrite unless force."""
    path = Path(model_dir) / "model_card.json"
    if path.exists() and not force:
        raise CardInfoError(f"{path} exists (use --force to replace it)")
    path.write_text(json.dumps(card, indent=2) + "\n", encoding="utf-8")
    return Card.load(path, model_no=2)
