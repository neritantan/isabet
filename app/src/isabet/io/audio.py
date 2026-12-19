"""Alert sounds through the speaker (sounddevice).

Plays the same files the alert manager times: shared/audio/<language>/<file>,
the file named by each alert's `audio` in shared/alerts/alerts.json. One sound
at a time: play() cuts off whatever is still playing.
"""

from __future__ import annotations

import wave
from collections.abc import Mapping, Sequence
from pathlib import Path
from typing import Protocol

import numpy as np

from isabet.paths import SHARED, load_alerts, load_rules


class Backend(Protocol):
    """The part of the sounddevice module used here."""

    def play(self, data: np.ndarray, samplerate: int) -> None: ...

    def stop(self) -> None: ...


def read_wav(path: Path) -> tuple[np.ndarray, int]:
    """Mono 16-bit WAV -> (int16 samples, sample rate)."""
    with wave.open(str(path), "rb") as w:
        if w.getnchannels() != 1 or w.getsampwidth() != 2:
            raise ValueError(f"{path} is not mono 16-bit")
        data = np.frombuffer(w.readframes(w.getnframes()), dtype="<i2")
        return data, w.getframerate()


class SpeakerAudio:
    """AudioSink that plays alert WAVs; loads all of them up front."""

    def __init__(
        self,
        *,
        folder: Path | None = None,
        alerts: Sequence[Mapping] | None = None,
        backend: Backend | None = None,
    ) -> None:
        folder = folder or SHARED / "audio" / load_rules()["language"]
        alerts = alerts if alerts is not None else load_alerts()
        self.sounds = {a["id"]: read_wav(folder / a["audio"]) for a in alerts}
        if backend is None:
            import sounddevice

            backend = sounddevice
        self._backend = backend

    def play(self, alert_id: str) -> None:
        data, rate = self.sounds[alert_id]
        self._backend.play(data, rate)  # non-blocking; replaces a playing sound

    def stop(self) -> None:
        self._backend.stop()
