"""tools/replay_args.py and make demo-replay: the replay arguments come from the
live run's run.json; a raw video with dropped frames is refused before
anything runs. No speaker or window is ever started: make's RUN is replaced
by a stub that only records the isabet command."""

import importlib.util
import json
import shutil
import subprocess
import sys
from pathlib import Path

import pytest

ROOT = Path(__file__).resolve().parents[2]
TOOL = ROOT / "tools" / "replay_args.py"


def _tool():
    spec = importlib.util.spec_from_file_location("replay_args", TOOL)
    mod = importlib.util.module_from_spec(spec)
    spec.loader.exec_module(mod)
    return mod


T = _tool()


def run_dir(
    tmp_path, *, mirrored=False, f_px=1360.7, dropped=0, file="raw.mp4", videos=True
):
    d = tmp_path / "live_1"
    d.mkdir()
    run = {"video": {"mirrored": mirrored}, "f_px": f_px}
    if videos:
        run["videos"] = [
            {
                "file": file,
                "codec": "h264",
                "frames": 100,
                "dropped": dropped,
                "size_bytes": 1,
                "error": None,
            },
            {
                "file": "annotated.mp4",
                "codec": "h264",
                "frames": 100,
                "dropped": 0,
                "size_bytes": 1,
                "error": None,
            },
        ]
    if mirrored == "absent":
        del run["video"]
    (d / "run.json").write_text(json.dumps(run))
    (d / "frames.jsonl").write_text("")
    return d


def test_args_from_run_json(tmp_path):
    d = run_dir(tmp_path)
    warned = []
    args = T.replay_args(d, warn=warned.append)
    assert args == [
        "--video",
        str(d / "raw.mp4"),
        "--mirrored",
        "false",
        "--focal-px",
        "1360.7",
    ]
    assert warned == []


def test_mirrored_true_and_mjpg_raw(tmp_path):
    d = run_dir(tmp_path, mirrored=True, file="raw.avi")
    args = T.replay_args(d, warn=lambda _s: None)
    assert args[:4] == ["--video", str(d / "raw.avi"), "--mirrored", "true"]


@pytest.mark.parametrize("mirrored", [None, "absent"])
def test_unknown_mirroring_is_warned(tmp_path, mirrored):
    warned = []
    args = T.replay_args(run_dir(tmp_path, mirrored=mirrored), warn=warned.append)
    assert "--mirrored" not in args
    assert any("video.mirrored" in w for w in warned)


def test_no_f_px_is_warned(tmp_path):
    warned = []
    args = T.replay_args(run_dir(tmp_path, f_px=None), warn=warned.append)
    assert "--focal-px" not in args and any("f_px" in w for w in warned)


def test_dropped_frames_are_refused(tmp_path):
    with pytest.raises(T.ReplayError, match="3 frame\\(s\\) dropped"):
        T.replay_args(run_dir(tmp_path, dropped=3))


def test_no_saved_video_is_refused(tmp_path):
    with pytest.raises(T.ReplayError, match="no raw video"):
        T.replay_args(run_dir(tmp_path, videos=False))
    with pytest.raises(T.ReplayError):
        T.replay_args(tmp_path / "missing")


def test_main_exit_codes(tmp_path, capsys):
    assert T.main([str(run_dir(tmp_path))]) == 0
    assert "--mirrored false" in capsys.readouterr().out
    other = tmp_path / "b"
    other.mkdir()
    assert T.main([str(run_dir(other, dropped=2))]) == 1
    assert "2 frame(s) dropped" in capsys.readouterr().err


# ---- the make target, with RUN stubbed: isabet is never started ----

STUB = """#!/bin/sh
# RUN stub: run the replay_args tool for real, only record isabet.
if [ "$1" = python ]; then shift; exec "{py}" "$@"; fi
echo "$@" > "{log}"
"""


def _make(tmp_path, d):
    log = tmp_path / "isabet_called"
    stub = tmp_path / "run_stub"
    stub.write_text(STUB.format(py=sys.executable, log=log))
    stub.chmod(0o755)
    p = subprocess.run(
        ["make", "-s", "demo-replay", f"RUN_DIR={d}", f"RUN={stub}"],
        cwd=ROOT,
        capture_output=True,
        text=True,
        check=False,
    )
    return p, log


needs_make = pytest.mark.skipif(shutil.which("make") is None, reason="no make")


@needs_make
def test_make_demo_replay_stops_on_dropped_frames(tmp_path):
    p, log = _make(tmp_path, run_dir(tmp_path, dropped=4))
    assert p.returncode != 0
    assert "4 frame(s) dropped" in p.stderr
    assert not log.exists()  # isabet run was never reached


@needs_make
def test_make_demo_replay_passes_the_run_json_values(tmp_path):
    d = run_dir(tmp_path, mirrored=False)
    p, log = _make(tmp_path, d)
    assert p.returncode == 0, p.stderr
    called = log.read_text()
    assert called.startswith("isabet run --source file --video ")
    assert f"{d}/raw.mp4 --mirrored false --focal-px 1360.7" in called
    assert f"--events-from {d}/frames.jsonl" in called
    assert "--audio speaker --show" in called
    # The live run's logged tips by default (the later --tip-model wins).
    assert _tip_model_of(called) == f"log:{d}/frames.jsonl"


@needs_make
def test_make_demo_replay_tip_search_uses_the_demo_marker(tmp_path):
    d = run_dir(tmp_path)
    log = tmp_path / "isabet_called"
    stub = tmp_path / "run_stub"
    stub.write_text(STUB.format(py=sys.executable, log=log))
    stub.chmod(0o755)
    p = subprocess.run(
        ["make", "-s", "demo-replay", f"RUN_DIR={d}", f"RUN={stub}", "TIP=search"],
        cwd=ROOT,
        capture_output=True,
        text=True,
        check=False,
    )
    assert p.returncode == 0, p.stderr
    assert _tip_model_of(log.read_text()).startswith("fake-marker:")


def _tip_model_of(called: str) -> str:
    import shlex

    from isabet.cli import build_parser

    words = shlex.split(called)
    return build_parser().parse_args(words[words.index("isabet") + 1 :]).tip_model
