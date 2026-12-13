"""Zincirin parçaları arasındaki sözleşmeler (§6).

Veri sınıflarının alan adları shared/contracts/frame_log.schema.json ile aynıdır;
değiştirirsen şemayı ve Kotlin tarafını aynı PR'da güncelle ([SÖZLEŞME]).
"""

from __future__ import annotations

from collections.abc import Iterator
from dataclasses import dataclass
from typing import Protocol

import numpy as np


@dataclass(frozen=True)
class Frame:
    idx: int
    t_ms: int  # monoton artan zaman
    bgr: np.ndarray  # OpenCV görüntüsü (BGR sırası)


@dataclass(frozen=True)
class Box:
    x1: float
    y1: float
    x2: float
    y2: float
    score: float
    cls: str  # "sise" ya da "uc"


@dataclass(frozen=True)
class FrameMeasures:
    """Bir karenin ölçümleri; frames.jsonl satırındaki aynı adlı alanlar.

    Yüz yoksa (face=False) yüze bağlı alanlar None olur.
    """

    t_ms: int
    i: int  # kare sırası (Frame.idx)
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


@dataclass(frozen=True)
class Event:
    """Olay dedektörünün ürettiği olay; frames.jsonl'da "events" dizisinin bir öğesi."""

    kind: str  # BÜYÜK_HARF_ALT_ÇİZGİ, ör. "DAMLA"
    t_ms: int
    p: float | None = None  # olayın olasılığı; yoksa None


class FrameSource(Protocol):
    def frames(self) -> Iterator[Frame]: ...


class AudioSink(Protocol):
    def play(self, alert_id: str) -> None: ...


class TipDetector(Protocol):  # Model 2 ya da sahtesi
    def detect(self, frame: Frame) -> list[Box]: ...


class DropClassifier(Protocol):  # Model 3 ya da sahtesi
    def p_drop(self, frame: Frame, tip: Box) -> float: ...


class EventDetector(Protocol):  # B'nin olay kuralları ya da taklidi
    def update(
        self, measures: FrameMeasures, tip: Box | None, p_drop: float | None
    ) -> list[Event]: ...
