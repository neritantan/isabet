"""Checks that every alert has a playable audio file (`isabet check-audio`)."""

from __future__ import annotations

import wave
from pathlib import Path

from isabet.paths import SHARED, load_alerts, load_rules


def audio_problems(
    lang: str | None = None, audio_root: Path | None = None
) -> list[str]:
    """Problems with shared/audio/<lang>/*.wav; empty when all is fine.

    Every alert in alerts.json needs its file in the default language
    (rules.json `language`); it must be a mono 16-bit WAV (docs/plan.md WP5).
    """
    lang = lang or load_rules()["language"]
    folder = (audio_root or SHARED / "audio") / lang
    problems = []
    for alert in load_alerts():
        path = folder / alert["audio"]
        if not path.is_file():
            problems.append(f"{alert['id']}: missing {path}")
            continue
        try:
            with wave.open(str(path), "rb") as w:
                if w.getnchannels() != 1 or w.getsampwidth() != 2:
                    problems.append(
                        f"{alert['id']}: {path.name} is not mono 16-bit "
                        f"({w.getnchannels()} ch, {8 * w.getsampwidth()} bit)"
                    )
                elif w.getnframes() == 0:
                    problems.append(f"{alert['id']}: {path.name} is empty")
        except (wave.Error, EOFError) as exc:
            problems.append(f"{alert['id']}: {path.name} is not a valid WAV ({exc})")
    return problems
