"""Generate draft alert audio with Piper: shared/audio/<lang>/<id lowercase>.wav.

Run with `make audio`. The voice is downloaded once into $ISABET_DATA/models/piper/.
These are drafts; the final audio is a human voice (docs/plan.md WP5). The
tr_TR-dfki voice is CC BY-NC-SA 4.0 (non-commercial); the en_US-ljspeech voice was
trained on public domain recordings (shared/audio/en/SOURCE.md).
"""

from __future__ import annotations

import argparse
import json
import os
import sys
import wave
from pathlib import Path

from piper_tts import PiperVoice, SynthesisConfig
from piper_tts.download_voices import download_voice

REPO = Path(__file__).resolve().parents[1]
SHARED = REPO / "shared"
VOICES = {"tr": "tr_TR-dfki-medium", "en": "en_US-ljspeech-high"}
# English is spoken slower than the voice does by itself, with a pause between
# sentences: the listener looks up and cannot read along.
SPEECH = {"en": SynthesisConfig(length_scale=1.2, sentence_silence=0.25)}


def voice_dir() -> Path:
    return Path(os.environ.get("ISABET_DATA", "/srv/isabet-data")) / "models" / "piper"


def load_voice(name: str) -> PiperVoice:
    folder = voice_dir()
    model = folder / f"{name}.onnx"
    if not (model.is_file() and model.with_suffix(".onnx.json").is_file()):
        folder.mkdir(parents=True, exist_ok=True)
        print(f"downloading voice {name} -> {folder}")
        name = download_voice(name, folder)
        model = folder / f"{name}.onnx"
    return PiperVoice.load(model)


def main(argv: list[str] | None = None) -> int:
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--lang", action="append", choices=sorted(VOICES))
    args = parser.parse_args(argv)
    alerts = json.loads((SHARED / "alerts" / "alerts.json").read_text(encoding="utf-8"))
    for lang in args.lang or sorted(VOICES):
        voice = load_voice(VOICES[lang])
        out = SHARED / "audio" / lang
        out.mkdir(parents=True, exist_ok=True)
        for alert in alerts["alerts"]:
            text = alert["text"].get(lang)
            if not text:
                continue
            path = out / alert["audio"]
            with wave.open(str(path), "wb") as wav:
                voice.synthesize_wav(text, wav, syn_config=SPEECH.get(lang))
            print(f"{path.relative_to(REPO)}: {text}")
    return 0


if __name__ == "__main__":
    sys.exit(main())
