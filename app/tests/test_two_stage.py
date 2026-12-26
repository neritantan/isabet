"""Two-stage tip detector (infer/two_stage.py) on untrained models built in
tmp_path: no model file, no recording. The crop itself is checked against the
models' own reference frames in test_two_stage_data.py (pytest -m data)."""

import json
from types import SimpleNamespace

import cv2
import numpy as np
import pytest
from isabet.contracts import Box, Frame
from isabet.infer import two_stage
from isabet.infer.onnx_runner import ModelCardError, OnnxTipDetector, sha256_of
from isabet.infer.two_stage import (
    BoxHolder,
    RateGate,
    TwoStageSpec,
    TwoStageTip,
    crop_image,
    crop_matrix,
    save_timing,
    to_frame,
)

pytest.importorskip("onnx")
from test_onnx_runner import build_model, write_card
from test_tip_eval import _tool, make_ref

THRESHOLDS = {
    "sise_score_min": 0.25,
    "uc_score_min": 0.25,
    "crop_margin": 0.25,
    "crop_size": 320,
    "pad": 114,
    "max_box_age_ms": 170,
    "sise_hz": 10,
    "box_between_runs": "hold last box",
}
SPEC = TwoStageSpec(**THRESHOLDS)
BOTTLE = (300.0, 200.0, 400.0, 400.0)


def test_crop_matrix_centres_the_bottle_with_the_margin():
    m = crop_matrix(BOTTLE, 320, 0.25)
    assert m[0, 0] == pytest.approx(320 / 300)  # side 200 * 1.5
    assert m @ [350, 300, 1] == pytest.approx([160, 160])
    assert to_frame(m, *(m @ [310.0, 390.0, 1.0])) == pytest.approx((310, 390))
    tiny = crop_matrix((10, 10, 12, 12), 320, 0.25)
    assert tiny[0, 0] == pytest.approx(320 / 24)  # taken as 16 px


def test_crop_past_the_frame_edge_is_pad_grey():
    img = np.full((600, 800, 3), 200, np.uint8)
    m = crop_matrix((0, 0, 100, 100), 320, 0.25)
    crop = crop_image(img, m, 320, 114)
    assert crop.shape == (320, 320, 3)
    assert (crop[0, 0] == 114).all() and (crop[200, 200] == 200).all()


@pytest.mark.parametrize("side", [100, 400, 900])  # n = 1, 1 and 4
def test_a_point_lands_where_the_matrix_says(side):
    """Also through the area reduction: a white square's centre in the crop."""
    img = np.zeros((1920, 1080, 3), np.uint8)
    cv2.rectangle(img, (500, 800), (539, 839), (255, 255, 255), -1)
    m = crop_matrix((540 - side / 2, 900 - side, 540 + side / 2, 900), 320, 0.25)
    grey = crop_image(img, m, 320, 0)[:, :, 0].astype(float)
    ys, xs = np.mgrid[:320, :320]
    centre = ((xs * grey).sum() / grey.sum(), (ys * grey).sum() / grey.sum())
    assert to_frame(m, *centre) == pytest.approx((519.5, 819.5), abs=0.6)


def test_rate_gate_is_every_third_frame_at_30_fps_and_sixth_at_60():
    for fps, step in ((30, 3), (60, 6)):
        gate = RateGate(10)
        due = [i for i in range(60) if gate.due(round(i * 1000 / fps))]
        assert due == list(range(0, 60, step))
    slow = RateGate(10)
    assert all(slow.due(t) for t in range(0, 2000, 200))  # 5 fps: every frame


def test_box_holder():
    h, box = BoxHolder(170), Box(0, 0, 1, 1, 0.9, "bottle")
    assert h.get(0) is None
    h.put(1000, box)
    assert h.get(1170) is box and h.get(1171) is None
    h.put(1180, None)  # "no bottle" drops the box at once
    assert h.get(1181) is None


class FakeModel:
    """A box detector that records its input and answers from a list."""

    def __init__(self, name, cls, answers):
        self.name, self.cls, self.answers = f"onnx:{name}-0.1.0", cls, answers
        self.card = SimpleNamespace(data={"model": name, "version": "0.1.0"})
        self.seen = []

    def detect(self, frame):
        self.seen.append(frame)
        b = self.answers(frame.idx)
        return [] if b is None else [Box(*b, 0.9, self.cls)]


def chain(sise=lambda i: BOTTLE, uc=lambda i: (150, 20, 170, 40), **kw):
    return TwoStageTip(
        FakeModel("sise", "bottle", sise), FakeModel("uc", "tip", uc), SPEC, **kw
    )


def frames(n, dt=33.4):
    img = np.zeros((600, 800, 3), np.uint8)
    return [Frame(i, round(i * dt), img) for i in range(n)]


def test_tip_goes_back_to_frame_pixels():
    det = chain()
    tip, bottle = det.detect(frames(1)[0])
    # Crop side 300 centred on (350, 300): crop (160, 30) is 0.9375 px each.
    assert ((tip.x1 + tip.x2) / 2, (tip.y1 + tip.y2) / 2) == pytest.approx(
        (350, 300 + (30 - 160) * 300 / 320)
    )
    assert (tip.cls, bottle.cls) == ("tip", "bottle")
    assert det.uc.seen[0].bgr.shape == (320, 320, 3)


def test_bottle_model_at_10_hz_and_tip_model_on_every_frame():
    det = chain()
    for f in frames(9):
        assert det.detect(f)[0].cls == "tip"
    assert [f.idx for f in det.sise.seen] == [0, 3, 6]
    assert len(det.uc.seen) == 9
    assert [t.box_age_ms for t in det.timings[:4]] == [0, 33, 67, 0]


def test_every_frame_schedule():
    det = chain(every_frame=True)
    for f in frames(9):
        det.detect(f)
    assert len(det.sise.seen) == 9
    assert {t.box_age_ms for t in det.timings} == {0}
    assert det.name == "two-stage-every-frame:uc-0.1.0"


def test_no_bottle_means_no_tip_and_no_tip_model_run():
    det = chain(sise=lambda i: BOTTLE if i < 3 else None)
    got = [bool(det.detect(f)) for f in frames(6)]
    assert got == [True, True, True, False, False, False]  # dropped at once
    assert len(det.uc.seen) == 3
    assert det.timings[4].uc_ms is None


def test_bottle_without_a_tip():
    assert [b.cls for b in chain(uc=lambda i: None).detect(frames(1)[0])] == ["bottle"]


def test_timing_is_reported_per_model(tmp_path):
    ticks = iter(range(1000))
    det = chain(clock=lambda: next(ticks) / 1000)  # 1 ms per call
    for f in frames(6):
        det.detect(f)
    said = []
    save_timing(det, tmp_path, said.append)
    data = json.loads((tmp_path / "tip_timing.json").read_text())
    assert (data["sise_ms"]["n"], data["uc_ms"]["n"]) == (2, 6)
    assert data["uc_ms"]["median"] == pytest.approx(1)
    assert data["models"]["bottle_detector"] == "onnx:sise-0.1.0"
    assert len(data["per_frame"]) == 6
    assert "onnx:sise-0.1.0: 1.0 ms median" in said[0]
    save_timing(object(), tmp_path / "none")  # any other detector: nothing


# ---- FROZEN.json and real ONNX sessions ----


@pytest.fixture
def frozen(tmp_path, monkeypatch):
    """A models folder: the bottle model answers a constant box (class 0 is
    the only one over the threshold on red frames), the tip model too."""
    root = tmp_path / "models"
    uc, sise = root / "uc", root / "sise" / "sise_x"
    for folder, name, size, classes in (
        (uc, "uc_x", 320, ["tip"]),
        (sise, "sise_x", 640, ["bottle"]),
    ):
        folder.mkdir(parents=True)
        build_model(folder / "tip_detector-0.0.1.onnx", size=size, box_class=[0, 0, 0])
        write_card(
            folder,
            classes=classes,
            size=size,
            model=name,
            input__pad=114,
            postprocess={"score_min": 0.25},
        )
    (uc / "crop.py").write_text("# the training crop\n")
    (uc / "crop_spec.json").write_text("{}")
    monkeypatch.setattr(two_stage, "CROP_PY_SHA256", sha256_of(uc / "crop.py"))
    path = root / "FROZEN.json"

    def write(**changes):
        files = [p for p in root.rglob("*") if p.is_file() and p != path]
        data = {
            "uc": "uc_x",
            "sise": "sise_x",
            "thresholds": THRESHOLDS,
            "sha256": {p.relative_to(root).as_posix(): sha256_of(p) for p in files},
        }
        path.write_text(json.dumps(data | changes))
        return path

    write()
    return SimpleNamespace(path=path, uc=uc, sise=sise, write=write)


def red_video(path, n=4):
    w = cv2.VideoWriter(str(path), cv2.VideoWriter_fourcc(*"MJPG"), 30, (800, 600))
    for _ in range(n):
        w.write(np.full((600, 800, 3), (0, 0, 255), np.uint8))
    w.release()
    return path


def test_file_and_live_mode_give_the_same_tips(tmp_path, frozen, schema_errors):
    from isabet import live, pipeline
    from test_live import FakeCamera, FakeRecorder
    from test_session import PoseTracker

    model = tmp_path / "m.task"
    model.write_bytes(b"x")
    spec = f"two-stage:{frozen.path}"
    red = [
        Frame(i, i * 33, np.full((600, 800, 3), (0, 0, 255), np.uint8))
        for i in range(4)
    ]
    direct = TwoStageTip.from_frozen(frozen.path)
    want = [direct.detect(f)[0] for f in red]

    det = two_stage.two_stage_from_flag(spec)
    pipeline.run_file(
        red_video(tmp_path / "v.avi"),
        tmp_path / "file",
        tracker=PoseTracker(),
        model=model,
        mirrored=False,
        tip_detector=det,
        models=det.names,
        log=lambda _: None,
    )
    det, name = live._tip_model(spec)
    assert name == "two-stage:uc_x-0.0.1"
    camera = FakeCamera(4, size=(800, 600))
    camera.frames = lambda: iter(red)
    live.run_live(
        camera,
        tmp_path / "live",
        tracker=PoseTracker(),
        model=model,
        focal=pipeline.Focal(1000.0, "cli"),
        device="fake",
        tip_detector=det,
        models=det.names,
        recorder=FakeRecorder,
        log=lambda _: None,
    )
    for out in (tmp_path / "file", tmp_path / "live"):
        lines = [json.loads(x) for x in (out / "frames.jsonl").read_text().splitlines()]
        assert len(lines) == 4
        for line, t in zip(lines, want, strict=True):
            assert schema_errors("frame_log", line) == []
            assert (line["tip"]["x"], line["tip"]["y"]) == pytest.approx(
                ((t.x1 + t.x2) / 2, (t.y1 + t.y2) / 2), abs=0.01
            )
        result = json.loads((out / "result.json").read_text())
        assert schema_errors("session_result", result) == []
        assert result["models"]["bottle_detector"] == "onnx:sise_x-0.0.1"
        assert (out / "tip_timing.json").is_file()


def test_frozen_files_are_checked(frozen):
    TwoStageTip.from_frozen(frozen.path)
    card = json.loads((frozen.uc / "model_card.json").read_text())
    card["postprocess"]["score_min"] = 0.1
    (frozen.uc / "model_card.json").write_text(json.dumps(card))
    with pytest.raises(ModelCardError, match="sha256 does not match FROZEN.json"):
        TwoStageTip.from_frozen(frozen.path)
    frozen.write()  # listed again, but against the thresholds
    with pytest.raises(ModelCardError, match="score_min 0.1, FROZEN.json 0.25"):
        TwoStageTip.from_frozen(frozen.path)


def test_another_crop_code_is_refused(frozen):
    (frozen.uc / "crop.py").write_text("# changed\n")
    frozen.write()
    with pytest.raises(ModelCardError, match="port the change"):
        TwoStageTip.from_frozen(frozen.path)


@pytest.mark.parametrize(
    "changes, message",
    [
        ({"sise": "other"}, "no sha256 for sise/other/model_card.json"),
        ({"uc": "other"}, "FROZEN.json says other"),
        ({"thresholds": {**THRESHOLDS, "new_rule": 1}}, "must have exactly"),
        (
            {"thresholds": {**THRESHOLDS, "box_between_runs": "predict"}},
            "'predict' is not known",
        ),
        ({"thresholds": {**THRESHOLDS, "crop_size": 256}}, "crop is 256"),
    ],
)
def test_what_the_detector_does_not_know_is_refused(frozen, changes, message):
    with pytest.raises(ModelCardError, match=message):
        TwoStageTip.from_frozen(frozen.write(**changes))


def test_a_crop_model_is_refused_as_a_single_stage_model(frozen):
    with pytest.raises(ModelCardError, match="works on bottle crops"):
        OnnxTipDetector.from_card(frozen.uc / "model_card.json")


def test_cli_refuses_a_bad_frozen_file(tmp_path, capsys):
    from isabet.cli import main

    argv = ["run", "--source", "file", "--video", "v.mp4", "--out-dir", "o"]
    assert main([*argv, "--tip-model", f"two-stage:{tmp_path / 'no.json'}"]) == 2
    assert main([*argv, "--tip-model", "two-stage"]) == 2
    assert "needs a file" in capsys.readouterr().err


@pytest.mark.parametrize("every_frame", [False, True])
def test_tip_eval_runs_the_two_stage_model(tmp_path, frozen, monkeypatch, every_frame):
    import isabet.cli

    seen = []
    monkeypatch.setattr(isabet.cli, "main", lambda argv: seen.append(argv) or 1)
    monkeypatch.setenv("ISABET_DATA", str(tmp_path / "data"))
    argv = ["--two-stage", str(frozen.path), str(make_ref(tmp_path / "r"))]
    assert _tool().main(argv + ["--bottle-every-frame"] * every_frame) == 2
    (run,) = seen
    kind = "two-stage-every-frame" if every_frame else "two-stage"
    assert run[run.index("--tip-model") + 1] == f"{kind}:{frozen.path.resolve()}"
    suffix = kind.replace("-", "_")
    assert f"/eval/uc_x_0.0.1_{suffix}/r" in run[run.index("--out-dir") + 1]
