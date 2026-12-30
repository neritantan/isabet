"""Every alert has a playable sound in each language that ships one."""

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
