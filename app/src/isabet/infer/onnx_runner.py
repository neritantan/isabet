"""ONNX models with ONNX Runtime, driven by their model card (WP6).

`--tip-model onnx:<model_card.json>`. The card (shared/contracts/
model_card.schema.json) sits next to the model file; it is checked against
the schema, and the model file's sha256 against the card, before anything
runs. Any mismatch stops with a clear ModelCardError.

Input, from `input`: the BGR frame is brought to the tensor size by
`resize` (letterbox: aspect kept, centred, filled with `pad`; stretch; crop:
the largest centred region of the input's aspect ratio), put in `color`
order, mapped from 0..255 onto `range`, cast to `dtype` and laid out as
`layout`.

Output, from `output` and `postprocess` (model 2, format xyxy_score_class):
rows x1, y1, x2, y2, score, class index; boxes under score_min are dropped,
NMS per class with nms_iou, and the boxes are mapped from the input tensor
(input pixels or normalized) back to pixels of the original frame. A class
named "tip" or "uc" becomes Box.cls "tip"; the pipeline takes the
highest-scoring tip.
"""

from __future__ import annotations

import hashlib
import json
from collections.abc import Mapping
from dataclasses import dataclass
from pathlib import Path

import cv2
import numpy as np

from isabet.contracts import Box, Frame
from isabet.paths import SHARED

TIP_CLASSES = ("tip", "uc")
FORMATS = ("xyxy_score_class",)
DTYPES = {"float32": np.float32, "float16": np.float16, "uint8": np.uint8}
DEFAULT_PAD = 114


class ModelCardError(ValueError):
    """The card does not fit the schema, the model file or this runner."""


def sha256_of(path: Path) -> str:
    h = hashlib.sha256()
    with Path(path).open("rb") as f:
        for chunk in iter(lambda: f.read(1 << 20), b""):
            h.update(chunk)
    return h.hexdigest()


def card_errors(card: Mapping) -> list[str]:
    from jsonschema import Draft202012Validator

    schema = json.loads(
        (SHARED / "contracts" / "model_card.schema.json").read_text(encoding="utf-8")
    )
    v = Draft202012Validator(schema)
    return [
        f"{'/'.join(map(str, e.absolute_path)) or '(card)'}: {e.message}"
        for e in sorted(v.iter_errors(card), key=lambda e: list(e.absolute_path))
    ]


@dataclass(frozen=True)
class Card:
    """A checked model card and the path of its ONNX file."""

    path: Path
    model_file: Path
    data: Mapping

    @classmethod
    def load(cls, path: Path, *, model_no: int | None = None) -> Card:
        path = Path(path)
        try:
            data = json.loads(path.read_text(encoding="utf-8"))
        except (OSError, ValueError) as exc:
            raise ModelCardError(f"{path}: {exc}") from exc
        errors = card_errors(data)
        if errors:
            raise ModelCardError(
                f"{path} does not match model_card.schema.json:\n  "
                + "\n  ".join(errors)
            )
        if model_no is not None and data["model_no"] != model_no:
            raise ModelCardError(
                f"{path}: model_no {data['model_no']}, expected {model_no}"
            )
        name = data["files"].get("onnx")
        digest = data["sha256"].get("onnx")
        if name is None or digest is None:
            raise ModelCardError(f"{path}: no onnx file and sha256 in the card")
        model_file = path.parent / name
        if not model_file.is_file():
            raise ModelCardError(f"{path}: model file {model_file} not found")
        actual = sha256_of(model_file)
        if actual != digest:
            raise ModelCardError(
                f"{model_file}: sha256 {actual} does not match the card's {digest}; "
                "wrong model file or a stale card"
            )
        card = cls(path, model_file, data)
        card._check_runnable()
        return card

    def _check_runnable(self) -> None:
        inp = self.data["input"]
        if inp["dtype"] not in DTYPES:
            raise ModelCardError(
                f"{self.path}: input dtype {inp['dtype']} not supported"
            )
        shape = inp["shape"]
        channels = shape[1] if inp["layout"] == "NCHW" else shape[-1]
        if len(shape) != 4 or shape[0] != 1 or channels != 3:
            raise ModelCardError(
                f"{self.path}: input shape {shape} is not batch 1, 3 channels, "
                f"{inp['layout']}"
            )
        lo, hi = inp["range"]
        if not lo < hi:
            raise ModelCardError(f"{self.path}: input range {inp['range']} is empty")

    @property
    def input_hw(self) -> tuple[int, int]:
        s = self.data["input"]["shape"]
        return (s[2], s[3]) if self.data["input"]["layout"] == "NCHW" else (s[1], s[2])


# ---- geometry: frame <-> input tensor ----


@dataclass(frozen=True)
class Fit:
    """How a frame was placed in the input: input = frame * scale + offset,
    per axis, for the part of the frame that was kept."""

    sx: float
    sy: float
    ox: float
    oy: float

    def to_frame(self, x: np.ndarray, y: np.ndarray) -> tuple[np.ndarray, np.ndarray]:
        return (x - self.ox) / self.sx, (y - self.oy) / self.sy


def fit_frame(
    bgr: np.ndarray, out_hw: tuple[int, int], resize: str, pad: int
) -> tuple[np.ndarray, Fit]:
    """The frame brought to out_hw (still BGR uint8) and the mapping used."""
    h, w = bgr.shape[:2]
    oh, ow = out_hw
    if resize == "stretch":
        img = cv2.resize(bgr, (ow, oh), interpolation=cv2.INTER_LINEAR)
        return img, Fit(ow / w, oh / h, 0.0, 0.0)
    if resize == "letterbox":
        s = min(ow / w, oh / h)
        nw, nh = round(w * s), round(h * s)
        left, top = (ow - nw) // 2, (oh - nh) // 2
        img = np.full((oh, ow, 3), pad, np.uint8)
        img[top : top + nh, left : left + nw] = cv2.resize(
            bgr, (nw, nh), interpolation=cv2.INTER_LINEAR
        )
        return img, Fit(nw / w, nh / h, float(left), float(top))
    if resize == "crop":
        s = max(ow / w, oh / h)
        cw, ch = min(w, round(ow / s)), min(h, round(oh / s))
        x0, y0 = (w - cw) // 2, (h - ch) // 2
        img = cv2.resize(
            bgr[y0 : y0 + ch, x0 : x0 + cw], (ow, oh), interpolation=cv2.INTER_LINEAR
        )
        sx, sy = ow / cw, oh / ch
        return img, Fit(sx, sy, -x0 * sx, -y0 * sy)
    raise ModelCardError(f"resize {resize} not supported")


def prepare(bgr: np.ndarray, card: Card) -> tuple[np.ndarray, Fit]:
    """The input tensor for a frame, by the card, and the frame placement."""
    inp = card.data["input"]
    img, fit = fit_frame(bgr, card.input_hw, inp["resize"], inp.get("pad", DEFAULT_PAD))
    if inp["color"] == "RGB":
        img = cv2.cvtColor(img, cv2.COLOR_BGR2RGB)
    lo, hi = inp["range"]
    x = img.astype(np.float32) * ((hi - lo) / 255.0) + lo
    dtype = DTYPES[inp["dtype"]]
    if dtype == np.uint8:
        x = np.clip(np.rint(x), 0, 255)
    x = x.astype(dtype)
    if inp["layout"] == "NCHW":
        x = x.transpose(2, 0, 1)
    return x[None], fit


# ---- output ----


def nms(boxes: np.ndarray, scores: np.ndarray, iou_max: float) -> list[int]:
    """Indices kept by greedy non-maximum suppression, best first."""
    order = list(np.argsort(-scores, kind="stable"))
    keep: list[int] = []
    area = (boxes[:, 2] - boxes[:, 0]).clip(0) * (boxes[:, 3] - boxes[:, 1]).clip(0)
    while order:
        i = order.pop(0)
        keep.append(int(i))
        rest = []
        for j in order:
            ix = min(boxes[i, 2], boxes[j, 2]) - max(boxes[i, 0], boxes[j, 0])
            iy = min(boxes[i, 3], boxes[j, 3]) - max(boxes[i, 1], boxes[j, 1])
            inter = max(0.0, ix) * max(0.0, iy)
            union = area[i] + area[j] - inter
            if union <= 0 or inter / union <= iou_max:
                rest.append(j)
        order = rest
    return keep


def decode(
    out: np.ndarray, card: Card, fit: Fit, frame_wh: tuple[int, int]
) -> list[Box]:
    """Boxes in frame pixels from an xyxy_score_class output."""
    o, pp = card.data["output"], card.data.get("postprocess", {})
    rows = np.asarray(out, dtype=np.float64)
    if rows.ndim == 3 and rows.shape[0] == 1:
        rows = rows[0]
    if rows.ndim != 2 or rows.shape[1] != 6:
        raise ModelCardError(
            f"output shape {np.shape(out)} is not [1, N, 6] or [N, 6] "
            "(xyxy_score_class)"
        )
    rows = rows[rows[:, 4] >= pp.get("score_min", 0.0)]
    xy = rows[:, :4].copy()
    if o["coords"] == "normalized":
        ih, iw = card.input_hw
        xy[:, [0, 2]] *= iw
        xy[:, [1, 3]] *= ih
    xy[:, 0], xy[:, 1] = fit.to_frame(xy[:, 0], xy[:, 1])
    xy[:, 2], xy[:, 3] = fit.to_frame(xy[:, 2], xy[:, 3])
    w, h = frame_wh
    xy[:, [0, 2]] = xy[:, [0, 2]].clip(0, w)
    xy[:, [1, 3]] = xy[:, [1, 3]].clip(0, h)
    classes = o["classes"]
    out_boxes: list[Box] = []
    for c in sorted({int(v) for v in rows[:, 5]}):
        if not 0 <= c < len(classes):
            raise ModelCardError(f"class index {c} outside classes {classes}")
        idx = np.flatnonzero(rows[:, 5].astype(int) == c)
        keep = (
            nms(xy[idx], rows[idx, 4], pp["nms_iou"])
            if "nms_iou" in pp
            else range(len(idx))
        )
        name = "tip" if classes[c] in TIP_CLASSES else classes[c]
        for k in keep:
            x1, y1, x2, y2 = (float(v) for v in xy[idx[k]])
            out_boxes.append(Box(x1, y1, x2, y2, float(rows[idx[k], 4]), name))
    return sorted(out_boxes, key=lambda b: -b.score)


# ---- runners ----


def _session(card: Card):
    import onnxruntime as ort

    session = ort.InferenceSession(
        str(card.model_file), providers=["CPUExecutionProvider"]
    )
    inputs = session.get_inputs()
    if len(inputs) != 1:
        raise ModelCardError(f"{card.model_file}: {len(inputs)} inputs, expected 1")
    shape = [d if isinstance(d, int) else None for d in inputs[0].shape]
    want = card.data["input"]["shape"]
    if len(shape) != len(want) or any(
        s is not None and s != c for s, c in zip(shape, want, strict=True)
    ):
        raise ModelCardError(
            f"{card.model_file}: input shape {inputs[0].shape}, card says {want}"
        )
    return session, inputs[0].name


class OnnxBoxDetector:
    """A Model 2 card's boxes, whatever its classes, with ONNX Runtime."""

    def __init__(self, card: Card):
        if card.data["output"]["format"] not in FORMATS:
            raise ModelCardError(
                f"{card.path}: output format {card.data['output']['format']} not "
                f"supported for a tip detector ({', '.join(FORMATS)})"
            )
        self.card = card
        self.name = f"onnx:{card.data['model']}-{card.data['version']}"
        self._session, self._input = _session(card)

    def detect(self, frame: Frame) -> list[Box]:
        x, fit = prepare(frame.bgr, self.card)
        (out, *_) = self._session.run(None, {self._input: x})
        h, w = frame.bgr.shape[:2]
        return decode(out, self.card, fit, (w, h))


class OnnxTipDetector(OnnxBoxDetector):
    """contracts.TipDetector: Model 2 (tip and bottle boxes) with ONNX Runtime."""

    def __init__(self, card: Card):
        if not set(card.data["output"]["classes"]) & set(TIP_CLASSES):
            raise ModelCardError(
                f"{card.path}: no tip class ({' or '.join(TIP_CLASSES)}) in "
                f"{card.data['output']['classes']}"
            )
        super().__init__(card)

    @classmethod
    def from_card(cls, path: Path) -> OnnxTipDetector:
        """For a model that sees the whole frame. A crop_spec.json next to the
        card says that the model was trained on bottle crops: whole frames
        would give wrong results without any error, so it is refused."""
        card = Card.load(path, model_no=2)
        if (card.path.parent / "crop_spec.json").exists():
            raise ModelCardError(
                f"{card.path}: this model works on bottle crops (crop_spec.json); "
                "use two-stage:<FROZEN.json>"
            )
        return cls(card)


class OnnxDropClassifier:
    """contracts.DropClassifier: Model 3 with ONNX Runtime. A skeleton only.

    TODO(model 3): the card's input and output for Model 3 are not agreed
    yet: what it is given (the whole frame, or a crop around the tip box, and
    of what size), and what it returns (one probability, or logits per class,
    and which class is "drop"). Once the card says so, prepare the input from
    the tip box and decode p_drop here, as OnnxTipDetector does.
    """

    def __init__(self, card: Card):
        self.card = card
        self.name = f"onnx:{card.data['model']}-{card.data['version']}"
        raise NotImplementedError(
            "Model 3 (drop classifier): the model card format for its input and "
            "output is not agreed yet"
        )

    @classmethod
    def from_card(cls, path: Path) -> OnnxDropClassifier:
        return cls(Card.load(path, model_no=3))

    def p_drop(self, frame: Frame, tip: Box) -> float | None:
        raise NotImplementedError
