"""File-mode pipeline with a fake face tracker on a synthetic video."""

import itertools
import json
import shutil

import pytest
from isabet.cli import main
from isabet.contracts import FrameMeasures
from isabet.perception.face import FaceResult
from isabet.pipeline import (
    Focal,
    Mirror,
    frame_line,
    resolve_focal,
    resolve_mirror,
    run_file,
)
from synthetic import face_points, write_video


class FakeTracker:
    """A face on odd frames, none on even frames."""

    def __init__(self):
        self.calls = []

    def detect(self, bgr, t_ms):
        self.calls.append(t_ms)
        if len(self.calls) % 2 == 0:
            return None
        return FaceResult(
            points=face_points(),
            blendshapes={"eyeBlinkLeft": 0.2, "eyeBlinkRight": 0.3},
            matrix=None,
        )


def test_resolve_focal_cli_wins(tmp_path):
    video = tmp_path / "T1_P01_A30.mp4"
    (tmp_path / "T1_P01_A30.meta.json").write_text(
        json.dumps({"focal_px": 1371, "focal_px_long_edge": 1920})
    )
    assert resolve_focal(1000.0, video, 1080, 1920) == Focal(1000.0, "cli")


def test_resolve_focal_from_meta_scaled(tmp_path):
    video = tmp_path / "T1_P01_A30.mp4"
    (tmp_path / "T1_P01_A30.meta.json").write_text(
        json.dumps({"focal_px": 1371, "focal_px_long_edge": 1920})
    )
    f = resolve_focal(None, video, 960, 540)  # landscape, half size
    assert f.source == "meta"
    assert f.f_px == pytest.approx(1371 * 960 / 1920)


@pytest.mark.parametrize(
    "size", [(1080, 1920), (1920, 1080)], ids=["portrait", "landscape"]
)
def test_resolve_focal_uses_the_long_edge(tmp_path, size):
    # f measured on a 1920 x 1080 frame. A phone video of the same camera mode
    # is 1080 x 1920 after rotation: same long edge, so the same f. Scaling
    # by the width would give 1371 x 1080 / 1920 for the portrait video.
    video = tmp_path / "v.mp4"
    (tmp_path / "v.meta.json").write_text(
        json.dumps({"focal_px": 1371, "focal_px_long_edge": 1920})
    )
    assert resolve_focal(None, video, *size) == Focal(1371.0, "meta")


@pytest.mark.parametrize(
    "size", [(720, 1280), (1280, 720)], ids=["portrait", "landscape"]
)
def test_resolve_focal_scales_by_the_long_edge(tmp_path, size):
    video = tmp_path / "v.mp4"
    (tmp_path / "v.meta.json").write_text(
        json.dumps({"focal_px": 1360.7, "focal_px_long_edge": 1920})
    )
    f = resolve_focal(None, video, *size)
    assert f.f_px == pytest.approx(1360.7 * 1280 / 1920)


def test_resolve_focal_unknown(tmp_path):
    (tmp_path / "v.meta.json").write_text(json.dumps({"id": "x"}))
    assert resolve_focal(None, tmp_path / "v.mp4", 1080, 1920) == Focal(None, "none")
    with pytest.raises(ValueError):
        resolve_focal(0.0, tmp_path / "v.mp4", 1080, 1920)


def test_resolve_focal_assumed(tmp_path):
    video = tmp_path / "v.mp4"
    (tmp_path / "v.meta.json").write_text(
        json.dumps({"focal_px": 1371, "focal_px_long_edge": 1920})
    )
    assert resolve_focal(None, video, 1080, 1920, assumed_f_px=900) == Focal(
        900.0, "assumed"
    )
    with pytest.raises(ValueError):
        resolve_focal(1000, video, 1080, 1920, assumed_f_px=900)
    with pytest.raises(ValueError):
        resolve_focal(None, video, 1080, 1920, assumed_f_px=-1)


def test_resolve_mirror(tmp_path):
    video = tmp_path / "v.mp4"
    assert resolve_mirror(None, video) == Mirror(None, "unknown")
    (tmp_path / "v.meta.json").write_text(json.dumps({"mirrored": True}))
    assert resolve_mirror(None, video) == Mirror(True, "meta")
    assert resolve_mirror(False, video) == Mirror(False, "cli")
    (tmp_path / "v.meta.json").write_text(json.dumps({"mirrored": "yes"}))
    assert resolve_mirror(None, video) == Mirror(None, "unknown")


def test_frame_line_valid(schema_errors):
    assert schema_errors("frame_log", frame_line(FrameMeasures(0, 0, False))) == []


needs_ffmpeg = pytest.mark.skipif(shutil.which("ffmpeg") is None, reason="no ffmpeg")


@needs_ffmpeg
def test_run_file_outputs(tmp_path, schema_errors):
    video = write_video(tmp_path / "in.avi", n=10, size=(800, 600))
    model = tmp_path / "face_landmarker.task"
    model.write_bytes(b"not a model")
    out = tmp_path / "out"
    tracker = FakeTracker()
    run = run_file(
        video, out, tracker=tracker, model=model, focal_px=1371, log=lambda _: None
    )

    lines = [json.loads(s) for s in (out / "frames.jsonl").read_text().splitlines()]
    assert len(lines) == 10
    for line in lines:
        assert schema_errors("frame_log", line) == []
    assert [x["face"] for x in lines] == [True, False] * 5
    assert lines[0]["dist_mm"] == pytest.approx(1371 * 11.7 / 40)
    # The state machine runs; no face on every other frame: FACE_NOT_VISIBLE
    # never persists long enough for a sound in 10 frames.
    assert {x["state"] for x in lines} == {"CALIBRATION"}
    assert all(x["alerts"] == [] and x["tip"] is None for x in lines)
    result = json.loads((out / "result.json").read_text())
    assert schema_errors("session_result", result) == []
    assert result["eye"] == "unknown" and result["models"] == {}
    assert result["tip_contact"] is None  # no event detector
    assert result["rules_version"] == run["rules_version"]
    t = [x["t_ms"] for x in lines]
    assert all(b > a for a, b in itertools.pairwise(t))
    assert tracker.calls == t

    assert schema_errors("run", run) == []
    assert json.loads((out / "run.json").read_text()) == run
    assert run["frames_processed"] == 10 and run["faces_found"] == 5
    assert run["video"]["frames_total"] == 10
    assert (run["f_px"], run["f_source"]) == (1371, "cli")
    assert run["video"]["mirrored"] is None
    assert run["video"]["mirror_source"] == "unknown"
    assert (out / "annotated.avi").stat().st_size > 0
    assert (out / "annotated.mp4").stat().st_size > 0
    import numpy as np

    pts = np.load(out / "landmarks.npy")
    assert pts.shape == (10, 478, 3)
    assert np.isnan(pts[1]).all() and not np.isnan(pts[0]).any()


@needs_ffmpeg
def test_run_file_max_frames(tmp_path, schema_errors):
    video = write_video(tmp_path / "in.avi", n=10)
    model = tmp_path / "m.task"
    model.write_bytes(b"x")
    run = run_file(
        video,
        tmp_path / "o",
        tracker=FakeTracker(),
        model=model,
        max_frames=4,
        mirrored=True,
        log=lambda _: None,
    )
    assert run["frames_processed"] == 4
    assert run["video"]["frames_total"] == 4
    assert run["f_px"] is None and run["f_source"] == "none"
    assert (run["video"]["mirrored"], run["video"]["mirror_source"]) == (True, "cli")
    assert schema_errors("run", run) == []


@pytest.mark.parametrize(
    "argv",
    [
        ["run", "--source", "camera", "--video", "x.mp4"],  # refused before the camera
        ["run", "--source", "file", "--video", "x.mp4", "--out-dir", "o", "--show"],
        [
            "run",
            "--source",
            "file",
            "--video",
            "x",
            "--out-dir",
            "o",
            "--audio",
            "speaker",
        ],
        [
            "run",
            "--source",
            "file",
            "--video",
            "x",
            "--out-dir",
            "o",
            "--tip-model",
            "onnx:model.onnx",
        ],
        ["run", "--source", "file", "--out-dir", "o"],
    ],
    ids=["camera", "show", "speaker", "onnx", "no-video"],
)
def test_cli_run_not_implemented_or_incomplete(argv, capsys):
    assert main(argv) == 2
    assert "isabet run" in capsys.readouterr().err


@pytest.mark.parametrize(
    "extra",
    [
        ["--focal-px", "1000", "--assume-focal-px", "1371"],
        ["--mirrored", "yes"],
    ],
    ids=["both-focal", "bad-mirrored"],
)
def test_cli_run_rejects_bad_flags(extra):
    argv = ["run", "--source", "file", "--video", "x", "--out-dir", "o", *extra]
    with pytest.raises(SystemExit):
        main(argv)


def test_cli_run_scripted_needs_the_file(tmp_path, capsys):
    argv = ["run", "--source", "file", "--video", "x", "--out-dir", "o"]
    missing = tmp_path / "none.json"
    assert main([*argv, "--tip-model", f"scripted:{missing}"]) == 2
    assert "no such scenario file" in capsys.readouterr().err


def test_frame_line_with_guidance_fields(schema_errors):
    from isabet.contracts import Box, Event

    line = frame_line(
        FrameMeasures(0, 0, False),
        tip=Box(10, 20, 30, 40, 0.8, "tip"),
        p_drop=0.4,
        events=[Event("DROP", 0, 0.9)],
        state="AIMING",
        alerts=["TIP_TOO_CLOSE"],
    )
    assert line["tip"] == {"x": 20, "y": 30, "score": 0.8}
    assert line["events"] == [{"kind": "DROP", "t_ms": 0, "p": 0.9}]
    assert schema_errors("frame_log", line) == []
