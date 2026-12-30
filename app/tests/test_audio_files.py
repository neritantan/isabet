"""Every alert has a playable sound in each language that ships one."""

import json
import wave

import pytest
from isabet.audio_files import audio_problems
from isabet.guidance.rules import load_rules_override
from isabet.paths import SHARED


@pytest.mark.parametrize("lang", ["tr", "en"])
def test_every_alert_has_its_sound(lang):
    assert audio_problems(lang) == []


def test_the_demo_speaks_a_language_with_sounds():
    rules, _ = load_rules_override(str(SHARED / "rules" / "demo.json"))
    assert audio_problems(rules["language"]) == []


@pytest.mark.parametrize("lang", ["tr", "en"])
def test_every_further_clip_has_its_sound(lang):
    folder = SHARED / "audio" / lang
    clips = folder / "clips.json"
    for name in json.loads(clips.read_text("utf-8")) if clips.is_file() else []:
        with wave.open(str(folder / f"{name}.wav"), "rb") as w:
            assert (w.getnchannels(), w.getsampwidth()) == (1, 2), name
            assert w.getnframes() > 0, name
