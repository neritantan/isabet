"""Contracts between the parts of the pipeline (docs/plan.md §6).

The data class field names match shared/contracts/frame_log.schema.json;
if you change them, update the schema and the Kotlin side in the same PR ([CONTRACT]).
"""

from __future__ import annotations

from collections.abc import Iterator
from dataclasses import dataclass
from typing import Protocol

import numpy as np


@dataclass(frozen=True)
class Frame:
    idx: int
    t_ms: int  # monotonically increasing time
    bgr: np.ndarray  # OpenCV image (BGR order)


@dataclass(frozen=True)
class Box:
    x1: float
    y1: float
    x2: float
    y2: float
    score: float
    cls: str  # "bottle" or "tip"


@dataclass(frozen=True)
class Point:
    """A pixel position; frames.jsonl $defs/point."""

    x: float
    y: float


@dataclass(frozen=True)
class FrameMeasures:
    """Measures of one frame; the fields of the same name in a frames.jsonl line.

    Without a face (face=False) every other field is None (the schema enforces it).
    Pixel quantities (eye_l/eye_r, iris_px, mm_per_px) are in pixels of the
    corrected frame: original resolution, rotation and mirror correction applied,
    upright; origin top-left, x right, y down. If the frame was processed
    downscaled, they are converted back before they get here.
    _l/_r are the person's anatomical left/right, not the image side.
    """

    t_ms: int
    i: int  # frame index (Frame.idx)
    face: bool
    ear_l: float | None = None
    ear_r: float | None = None
    blink: bool | None = None
    pitch_deg: float | None = None
    yaw_deg: float | None = None
    roll_deg: float | None = None
    iris_px: float | None = None
    mm_per_px: float | None = None
    dist_mm: float | None = None
    eye_l: Point | None = None  # left iris centre, landmark 473
    eye_r: Point | None = None  # right iris centre, landmark 468
    blink_score_l: float | None = None  # blink blendshape score, 0 open .. 1 closed
    blink_score_r: float | None = None
    squint_score_l: float | None = None  # squint blendshape score, 0 .. 1 squeezed
    squint_score_r: float | None = None
    face_luma: float | None = None  # mean luma of the face region, 0..255
    face_width_px: float | None = None  # face-oval points 234 to 454 (cheeks)


@dataclass(frozen=True)
class Event:
    """An event produced by the event detector; one item of the "events" array in frames.jsonl."""

    kind: str  # UPPER_SNAKE_CASE: SQUEEZE, DROP or TIP_CONTACT (contracts README)
    t_ms: int
    p: float | None = None  # probability of the event; None if unknown


class FrameSource(Protocol):
    def frames(self) -> Iterator[Frame]: ...


class AudioSink(Protocol):
    def play(self, alert_id: str) -> None: ...


class TipDetector(Protocol):  # Model 2 or its fake
    def detect(self, frame: Frame) -> list[Box]: ...


class DropClassifier(Protocol):  # Model 3 or its fake
    def p_drop(self, frame: Frame, tip: Box) -> float: ...


class EventDetector(Protocol):  # B's event rules or a stand-in
    def update(
        self, measures: FrameMeasures, tip: Box | None, p_drop: float | None
    ) -> list[Event]: ...
