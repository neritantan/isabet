"""Generate draft alert audio with Piper: shared/audio/<lang>/<id lowercase>.wav.

Also the clips that are not alerts of their own, where a language has them
(shared/audio/<lang>/clips.json, <name>: <text>, to <name>.wav), and the two sounds
without words, shared/audio/ding.wav and klink.wav.

Run with `make audio`. The voice is downloaded once into $ISABET_DATA/models/piper/.
These are drafts; the final audio is a human voice (docs/plan.md WP5). The
tr_TR-dfki voice is CC BY-NC-SA 4.0 (non-commercial); the en_US-ljspeech voice was
trained on public domain recordings (shared/audio/en/SOURCE.md).
"""

from __future__ import annotations

import argparse
import json
import math
import os
import sys
import wave
from array import array
from pathlib import Path

from piper_tts import PiperVoice, SynthesisConfig
from piper_tts.download_voices import download_voice

REPO = Path(__file__).resolve().parents[1]
SHARED = REPO / "shared"
VOICES = {"tr": "tr_TR-dfki-medium", "en": "en_US-ljspeech-high"}
# English is spoken slower than the voice does by itself, with a pause between
# sentences: the listener looks up and cannot read along.
SPEECH = {"en": SynthesisConfig(length_scale=1.2, sentence_silence=0.25)}
RATE = 22050  # of both voices


def ding(rate: int = RATE) -> list[float]:
    """Two soft notes, 660 and 880 Hz: each swells for 25 ms and fades out."""
    out = [0.0] * int(0.42 * rate)
    for start, hz, length in ((0.0, 660, 0.24), (0.13, 880, 0.29)):
        n = int(length * rate)
        for i in range(n):
            t = i / rate
            swell = 0.5 - 0.5 * math.cos(math.pi * min(1.0, t / 0.025))
            fade = (0.5 + 0.5 * math.cos(math.pi * i / n)) ** 2
            out[int(start * rate) + i] += (
                0.35 * swell * fade * math.sin(2 * math.pi * hz * t)
            )
    return out


def klink(rate: int = RATE) -> list[float]:
    """Short and bright, 1300 and 2000 Hz: swells for 8 ms, rings out in 180 ms."""
    n = int(0.18 * rate)
    out = [0.0] * n
    for start, hz, loud in ((0.0, 1300, 0.22), (0.025, 2000, 0.16)):
        first = int(start * rate)
        for i in range(n - first):
            t = i / rate
            swell = 0.5 - 0.5 * math.cos(math.pi * min(1.0, t / 0.008))
            fade = math.exp(-t / 0.045) * (
                0.5 + 0.5 * math.cos(math.pi * i / (n - first))
            )
            out[first + i] += loud * swell * fade * math.sin(2 * math.pi * hz * t)
    return out


def write_wav(path: Path, samples: list[float]) -> None:
    pcm = array("h", (round(max(-1.0, min(1.0, s)) * 32767) for s in samples))
    with wave.open(str(path), "wb") as wav:
        wav.setnchannels(1)
        wav.setsampwidth(2)
        wav.setframerate(RATE)
        wav.writeframes(pcm.tobytes())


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
    parser.add_argument(
        "--new",
        action="store_true",
        help="only the sounds whose file is missing (the voice differs a little every time)",
    )
    args = parser.parse_args(argv)

    def wanted(path: Path) -> bool:
        return not (args.new and path.is_file())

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
            if not wanted(path):
                continue
            with wave.open(str(path), "wb") as wav:
                voice.synthesize_wav(text, wav, syn_config=SPEECH.get(lang))
            print(f"{path.relative_to(REPO)}: {text}")
        clips = out / "clips.json"
        if clips.is_file():
            for name, text in json.loads(clips.read_text(encoding="utf-8")).items():
                if not wanted(out / f"{name}.wav"):
                    continue
                with wave.open(str(out / f"{name}.wav"), "wb") as wav:
                    voice.synthesize_wav(text, wav, syn_config=SPEECH.get(lang))
                print(f"{(out / name).relative_to(REPO)}.wav: {text}")
    for name, sound in (("ding", ding), ("klink", klink)):
        if wanted(SHARED / "audio" / f"{name}.wav"):
            write_wav(SHARED / "audio" / f"{name}.wav", sound())
    return 0


if __name__ == "__main__":
    sys.exit(main())
