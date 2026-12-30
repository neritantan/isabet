"""Generate draft alert audio with Piper: shared/audio/<lang>/<id lowercase>.wav.

Also the clips that are not alerts of their own, where a language has them
(shared/audio/<lang>/clips.json, <name>: <text>, to <name>.wav), and the two notes
of shared/audio/ding.wav, which "aligned" begins with.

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


# Clips that begin with the ding: the seconds from its start to the first word.
DING_FIRST = {"aligned": 0.5}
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


def speech(voice: PiperVoice, text: str, config: SynthesisConfig) -> list[float]:
    """The words alone, without the silence before and after them."""
    pause = bytes(2 * int(config.sentence_silence * RATE))
    raw = pause.join(c.audio_int16_bytes for c in voice.synthesize(text, config))
    pcm = [s / 32768 for s in array("h", raw)]
    loud = [i for i, s in enumerate(pcm) if abs(s) > 0.01]
    edge = RATE // 100
    return pcm[max(0, loud[0] - edge) : loud[-1] + edge]


def write_wav(path: Path, samples: list[float]) -> None:
    pcm = array("h", (round(max(-1.0, min(1.0, s)) * 32767) for s in samples))
    with wave.open(str(path), "wb") as wav:
        wav.setnchannels(1)
        wav.setsampwidth(2)
        wav.setframerate(RATE)
        wav.writeframes(pcm.tobytes())


def ding_then(words: list[float], after_s: float) -> list[float]:
    at = int(after_s * RATE)
    out = ding()
    out += [0.0] * max(0, at + len(words) - len(out))
    for i, s in enumerate(words):
        out[at + i] += s
    return out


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
        clips = out / "clips.json"
        if clips.is_file():
            config = SPEECH.get(lang) or SynthesisConfig()
            for name, text in json.loads(clips.read_text(encoding="utf-8")).items():
                if name in DING_FIRST:
                    words = speech(voice, text, config)
                    write_wav(out / f"{name}.wav", ding_then(words, DING_FIRST[name]))
                else:
                    with wave.open(str(out / f"{name}.wav"), "wb") as wav:
                        voice.synthesize_wav(text, wav, syn_config=config)
                print(f"{(out / name).relative_to(REPO)}.wav: {text}")
    write_wav(SHARED / "audio" / "ding.wav", ding())
    return 0


if __name__ == "__main__":
    sys.exit(main())
