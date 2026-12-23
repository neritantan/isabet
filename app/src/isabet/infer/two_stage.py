"""Two-stage tip detector: bottle model -> crop around the bottle -> tip model.

`--tip-model two-stage:<FROZEN.json>` in file and live mode. FROZEN.json (in
the folder of the models) names the two models and holds the thresholds, the
crop and the sha256 of every file; nothing of that is hard-coded here, and a
file that does not match its sha256 stops the run. Layout next to it:
`uc/model_card.json`, `uc/crop.py`, `sise/<name>/model_card.json`.

Per frame, by the frame's own time (t_ms), the same in file and live mode:
1. when due (`sise_hz`, about 10 Hz, see RateGate) the bottle model sees the
   whole frame; its best box, or "no bottle", replaces the last result;
2. the last box is used while it is at most `max_box_age_ms` old. No box: no
   tip (never an old tip, never the tip model on the whole frame);
3. the tip model sees a square crop centred on the box, and its best box goes
   back to frame pixels.

`two-stage-every-frame:<FROZEN.json>` runs the bottle model on every frame
instead (box age always 0). It is for comparing with measurements made that
way, not how the app runs.

The crop is a port of the models' own uc/crop.py, the file used in training:
the same OpenCV calls in the same order. CROP_PY_SHA256 is the file it was
ported from; with any other crop.py the detector refuses to start.
"""

from __future__ import annotations

import json
import math
import time
from collections.abc import Callable, Mapping, Sequence
from dataclasses import asdict, dataclass
from pathlib import Path

import cv2
import numpy as np

from isabet.contracts import Box, Frame
from isabet.infer.onnx_runner import (
    Card,
    ModelCardError,
    OnnxBoxDetector,
    OnnxTipDetector,
    sha256_of,
)

CROP_PY_SHA256 = "f6c849857ce56000bbb9ceb7d30add11a693045c8304499bde5174030404d3cf"
MIN_SIDE_PX = 16.0  # as crop.py: smaller bottle boxes are taken as this large
KINDS = {"two-stage": False, "two-stage-every-frame": True}  # --tip-model kinds
TIMING_FILE = "tip_timing.json"


# ---- the crop (port of uc/crop.py) ----


def crop_matrix(bottle: Sequence[float], size: int, margin: float) -> np.ndarray:
    """2x3 matrix, frame pixel -> crop pixel: a square on the box's centre with
    side max(w, h) * (1 + 2 * margin), scaled to size x size."""
    x1, y1, x2, y2 = bottle
    side = max(x2 - x1, y2 - y1, MIN_SIDE_PX) * (1 + 2 * margin)
    k = size / side
    cx, cy = (x1 + x2) / 2, (y1 + y2) / 2
    return np.array(
        [[k, 0.0, size / 2 - k * cx], [0.0, k, size / 2 - k * cy]], np.float64
    )


def crop_image(bgr: np.ndarray, m: np.ndarray, size: int, pad: int) -> np.ndarray:
    """The size x size crop; outside the frame it is `pad` grey. A large
    reduction is first done by a power of two with area averaging."""
    k = math.hypot(m[0, 0], m[1, 0])
    n = 1
    while k * n * 2 <= 1.0:
        n *= 2
    if n > 1:
        h, w = bgr.shape[:2]
        bgr = cv2.resize(bgr, (w // n, h // n), interpolation=cv2.INTER_AREA)
        # pixel centres: x_large = n * x_small + (n - 1) / 2
        shift = m[:, :2] @ np.full((2, 1), (n - 1) / 2)
        m = np.hstack([m[:, :2] * n, m[:, 2:] + shift])
    return cv2.warpAffine(
        bgr, m, (size, size), flags=cv2.INTER_LINEAR, borderValue=(pad,) * 3
    )


def to_frame(m: np.ndarray, x: float, y: float) -> tuple[float, float]:
    """A crop pixel in frame pixels."""
    inv = cv2.invertAffineTransform(m)
    return (
        float(inv[0, 0] * x + inv[0, 1] * y + inv[0, 2]),
        float(inv[1, 0] * x + inv[1, 1] * y + inv[1, 2]),
    )


# ---- when the bottle model runs, and how long its box holds ----


class RateGate:
    """Whether a model running at about `hz` is due, by frame times: one period
    after the last frame it took, less half a frame interval of slack, so that
    100 ms is every third frame at 30 fps although times are whole
    milliseconds. The same rule as RateGate in the Android app."""

    def __init__(self, hz: float):
        self.period_ms = 1000.0 / hz
        self._taken: int | None = None
        self._last: int | None = None
        self._dt = 0.0

    def due(self, t_ms: int) -> bool:
        """Call once per frame, in time order; True: the model runs on it."""
        if self._last is not None:
            dt = t_ms - self._last
            self._dt = 0.9 * self._dt + 0.1 * dt if self._dt else float(dt)
        self._last = t_ms
        if (
            self._taken is not None
            and t_ms - self._taken < self.period_ms - self._dt / 2
        ):
            return False
        self._taken = t_ms
        return True


class BoxHolder:
    """The bottle model's last result. A box is used for at most `max_age_ms`
    (included) after its frame; a newer "no bottle" drops it at once."""

    def __init__(self, max_age_ms: float):
        self.max_age_ms = max_age_ms
        self._t_ms = 0
        self._box: Box | None = None

    def put(self, t_ms: int, box: Box | None) -> None:
        self._t_ms, self._box = t_ms, box

    def get(self, now_ms: int) -> Box | None:
        if self._box is None or not 0 <= now_ms - self._t_ms <= self.max_age_ms:
            return None
        return self._box


# ---- FROZEN.json ----


@dataclass(frozen=True)
class TwoStageSpec:
    """The `thresholds` of FROZEN.json."""

    sise_score_min: float
    uc_score_min: float
    crop_margin: float
    crop_size: int
    pad: int
    max_box_age_ms: float
    sise_hz: float
    box_between_runs: str

    @classmethod
    def from_frozen(cls, frozen: Mapping, path: Path) -> TwoStageSpec:
        fields = cls.__dataclass_fields__
        t = frozen.get("thresholds")
        if not isinstance(t, Mapping) or set(t) != set(fields):
            raise ModelCardError(
                f"{path}: `thresholds` must have exactly {sorted(fields)}"
            )
        spec = cls(**t)
        if spec.box_between_runs != "hold last box":
            raise ModelCardError(
                f"{path}: box_between_runs {spec.box_between_runs!r} is not known"
            )
        return spec


def _checked(path: Path, frozen_path: Path, frozen: Mapping) -> Path:
    """`path`, if it is the file FROZEN.json lists."""
    name = path.relative_to(frozen_path.parent).as_posix()
    want = (frozen.get("sha256") or {}).get(name)
    if want is None:
        raise ModelCardError(f"{frozen_path}: no sha256 for {name}")
    if not path.is_file():
        raise ModelCardError(f"{frozen_path}: {name} not found")
    if sha256_of(path) != want:
        raise ModelCardError(f"{path}: sha256 does not match {frozen_path.name}")
    return path


def _check_card(card: Card, score_min: float, pad: int, size: int | None) -> None:
    """The card agrees with FROZEN.json, so that neither is silently ignored."""
    have = card.data.get("postprocess", {}).get("score_min")
    if have != score_min:
        raise ModelCardError(f"{card.path}: score_min {have}, FROZEN.json {score_min}")
    inp = card.data["input"]
    if inp["resize"] != "letterbox" or inp.get("pad") != pad:
        raise ModelCardError(f"{card.path}: input is not a letterbox with pad {pad}")
    if size is not None and card.input_hw != (size, size):
        raise ModelCardError(f"{card.path}: input {card.input_hw}, crop is {size}")


def frozen_tip_card(path: Path) -> Path:
    """The tip model's card of a FROZEN.json."""
    return Path(path).parent / "uc" / "model_card.json"


# ---- the detector ----


@dataclass(frozen=True)
class FrameTiming:
    """One frame: model times in ms (with preparing the input), None when the
    model did not run; the bottle box used and its age."""

    i: int
    sise_ms: float | None
    uc_ms: float | None
    bottle: tuple[float, float, float, float] | None
    box_age_ms: int | None


class TwoStageTip:
    """contracts.TipDetector. detect() returns the tip and the bottle box used,
    each at most once. Frames must come in time order."""

    def __init__(
        self,
        sise: OnnxBoxDetector,
        uc: OnnxTipDetector,
        spec: TwoStageSpec,
        *,
        every_frame: bool = False,
        clock: Callable[[], float] = time.perf_counter,
    ):
        self.sise, self.uc, self.spec = sise, uc, spec
        self.every_frame = every_frame
        kind = next(k for k, v in KINDS.items() if v is every_frame)
        d = uc.card.data
        self.name = f"{kind}:{d['model']}-{d['version']}"
        self.names = {"tip_detector": self.name, "bottle_detector": sise.name}
        self.timings: list[FrameTiming] = []
        self._gate = RateGate(spec.sise_hz)
        self._holder = BoxHolder(spec.max_box_age_ms)
        self._box_t = 0
        self._clock = clock

    @classmethod
    def from_frozen(cls, path: Path, *, every_frame: bool = False) -> TwoStageTip:
        path = Path(path)
        try:
            frozen = json.loads(path.read_text(encoding="utf-8"))
        except (OSError, ValueError) as exc:
            raise ModelCardError(f"{path}: {exc}") from exc
        spec = TwoStageSpec.from_frozen(frozen, path)
        crop_py = _checked(path.parent / "uc" / "crop.py", path, frozen)
        if sha256_of(crop_py) != CROP_PY_SHA256:
            raise ModelCardError(
                f"{crop_py}: not the crop code this detector was ported from; "
                "port the change to isabet/infer/two_stage.py first"
            )
        cards = {}
        for role, card_path in (
            ("uc", frozen_tip_card(path)),
            (
                "sise",
                path.parent / "sise" / str(frozen.get("sise")) / "model_card.json",
            ),
        ):
            card = Card.load(_checked(card_path, path, frozen), model_no=2)
            _checked(card.model_file, path, frozen)
            if card.data["model"] != frozen.get(role):
                raise ModelCardError(
                    f"{card.path}: model {card.data['model']}, "
                    f"{path.name} says {frozen.get(role)}"
                )
            cards[role] = card
        _check_card(cards["uc"], spec.uc_score_min, spec.pad, spec.crop_size)
        _check_card(cards["sise"], spec.sise_score_min, spec.pad, None)
        if "bottle" not in cards["sise"].data["output"]["classes"]:
            raise ModelCardError(f"{cards['sise'].path}: no bottle class")
        return cls(
            OnnxBoxDetector(cards["sise"]),
            OnnxTipDetector(cards["uc"]),
            spec,
            every_frame=every_frame,
        )

    def detect(self, frame: Frame) -> list[Box]:
        sise_ms = uc_ms = age = None
        # The gate is asked on every frame: it follows the frame rate.
        if self._gate.due(frame.t_ms) or self.every_frame:
            t0 = self._clock()
            found = [b for b in self.sise.detect(frame) if b.cls == "bottle"]
            sise_ms = (self._clock() - t0) * 1000
            self._holder.put(frame.t_ms, found[0] if found else None)
            self._box_t = frame.t_ms
        bottle = self._holder.get(frame.t_ms)
        out: list[Box] = []
        if bottle is not None:
            age = frame.t_ms - self._box_t
            t0 = self._clock()
            tip = self._tip(frame, bottle)
            uc_ms = (self._clock() - t0) * 1000
            out = [bottle] if tip is None else [tip, bottle]
        used = bottle and (bottle.x1, bottle.y1, bottle.x2, bottle.y2)
        self.timings.append(FrameTiming(frame.idx, sise_ms, uc_ms, used, age))
        return out

    def _tip(self, frame: Frame, bottle: Box) -> Box | None:
        s = self.spec
        m = crop_matrix(
            (bottle.x1, bottle.y1, bottle.x2, bottle.y2), s.crop_size, s.crop_margin
        )
        crop = crop_image(frame.bgr, m, s.crop_size, s.pad)
        # The crop has the model's input size: its letterbox changes nothing.
        found = self.uc.detect(Frame(frame.idx, frame.t_ms, crop))
        tips = [b for b in found if b.cls == "tip"]
        if not tips:
            return None
        b = tips[0]  # best score first
        x1, y1 = to_frame(m, b.x1, b.y1)
        x2, y2 = to_frame(m, b.x2, b.y2)
        return Box(x1, y1, x2, y2, b.score, "tip")


def two_stage_from_flag(tip_model: str) -> TwoStageTip:
    """The detector of `--tip-model two-stage[-every-frame]:<FROZEN.json>`."""
    kind, _, path = tip_model.partition(":")
    if not path:
        raise ModelCardError(f"--tip-model {kind} needs a file: {kind}:<FROZEN.json>")
    return TwoStageTip.from_frozen(Path(path), every_frame=KINDS[kind])


# ---- timing report ----


def _ms(values: Sequence[float]) -> dict:
    if not values:
        return {"n": 0, "median": None, "p90": None, "max": None}
    a = np.asarray(values)
    return {
        "n": len(a),
        "median": float(np.median(a)),
        "p90": float(np.percentile(a, 90)),
        "max": float(a.max()),
    }


def save_timing(detector, out_dir: Path, log: Callable[[str], None] = print) -> None:
    """Writes tip_timing.json (per frame, and median/p90/max per model) for a
    two-stage detector and logs a line per model; nothing for any other."""
    if not isinstance(detector, TwoStageTip):
        return
    t = detector.timings
    summary = {
        "frames": len(t),
        "frames_without_bottle_box": sum(x.bottle is None for x in t),
        "sise_ms": _ms([x.sise_ms for x in t if x.sise_ms is not None]),
        "uc_ms": _ms([x.uc_ms for x in t if x.uc_ms is not None]),
    }
    data = {"models": detector.names, **summary, "per_frame": [asdict(x) for x in t]}
    (out_dir / TIMING_FILE).write_text(json.dumps(data) + "\n", encoding="utf-8")
    for key, name in (("sise_ms", detector.sise.name), ("uc_ms", detector.uc.name)):
        v = summary[key]
        if v["n"]:
            log(
                f"{name}: {v['median']:.1f} ms median, {v['p90']:.1f} p90, "
                f"{v['max']:.1f} max, on {v['n']} of {len(t)} frames"
            )
    log(f"no bottle box on {summary['frames_without_bottle_box']} of {len(t)} frames")
