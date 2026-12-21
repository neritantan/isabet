"""make tip-eval and make model-card pass their optional variables to the
tools. `make -n`: the commands are only printed, nothing runs."""

import shutil
import subprocess
from pathlib import Path

import pytest

ROOT = Path(__file__).resolve().parents[2]
pytestmark = pytest.mark.skipif(shutil.which("make") is None, reason="no make")


def dry(*args):
    p = subprocess.run(
        ["make", "-s", "-n", *args, "RUN=echo", "ISABET_DATA=/d"],
        cwd=ROOT,
        capture_output=True,
        text=True,
        check=True,
    )
    return " ".join(p.stdout.split())


def test_tip_eval_offset_limit():
    cmd = dry("tip-eval", "CARD=c.json", "REFS=a b", "OFFSET_MM_MAX=7")
    assert "tools/tip_eval.py --card c.json a b" in cmd
    assert "--offset-mm-max 7" in cmd
    assert "--offset-mm-max" not in dry("tip-eval", "CARD=c.json", "REFS=a")


def test_model_card_mindspore_lite_version():
    cmd = dry("model-card", "NAME=uc", "MSLITE=2.11.0")
    assert "tools/card_from_info.py /d/models/uc --version 0.1.0" in cmd
    assert "--mindspore-lite-version 2.11.0" in cmd
    assert "--mindspore-lite-version" not in dry("model-card", "NAME=uc")
