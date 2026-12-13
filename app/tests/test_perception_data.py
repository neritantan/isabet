"""Perception on a real video under $ISABET_DATA (pytest -m data; not in CI)."""

import itertools
import json
from pathlib import Path

import pytest
from isabet.paths import data_dir

pytestmark = pytest.mark.data


def _dev_video() -> Path:
    videos = sorted((data_dir() / "raw" / "dev").glob("dev01.*"))
    videos = [v for v in videos if v.suffix in (".mp4", ".mkv", ".avi", ".mov")]
    if not videos:
        pytest.skip("no dev video under $ISABET_DATA/raw/dev")
    return videos[0]


def _run(out: Path) -> dict:
    from isabet.perception.face import FaceLandmarkerVideo, default_model_path
    from isabet.pipeline import run_file

    model = default_model_path()
    if not model.is_file():
        pytest.skip("no face_landmarker.task")
    with FaceLandmarkerVideo(model) as tracker:
        return run_file(
            _dev_video(), out, tracker=tracker, model=model, log=lambda _: None
        )


@pytest.fixture(scope="module")
def first_run(tmp_path_factory):
    out = tmp_path_factory.mktemp("run1")
    return out, _run(out)


def _lines(out: Path) -> list[dict]:
    return [json.loads(s) for s in (out / "frames.jsonl").read_text().splitlines()]


def test_outputs_valid(first_run, schema_errors):
    out, run = first_run
    assert schema_errors("run", run) == []
    lines = _lines(out)
    assert len(lines) == run["frames_processed"] == run["video"]["frames_total"]
    bad = [x["i"] for x in lines if schema_errors("frame_log", x)]
    assert bad == []


def test_timestamps_increase(first_run):
    t = [x["t_ms"] for x in _lines(first_run[0])]
    assert all(b > a for a, b in itertools.pairwise(t))


def test_faces_found(first_run):
    _, run = first_run
    assert run["faces_found"] > 0


def test_same_video_same_frames_jsonl(first_run, tmp_path):
    out1, _ = first_run
    _run(tmp_path)
    assert (tmp_path / "frames.jsonl").read_bytes() == (
        out1 / "frames.jsonl"
    ).read_bytes()
