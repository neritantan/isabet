"""Recorder tests that need no camera: IDs, drop detection, meta schema, writer, import."""

import csv
import json
import shutil
import subprocess
from fractions import Fraction

import numpy as np
import pytest
from isabet.audio_files import audio_problems
from isabet.cli import main
from isabet.paths import REPO, load_rules
from isabet.record import ids
from isabet.record.importer import device_model_from, parse_packet_pts, started_at_from
from isabet.record.meta import build_meta, meta_errors, now_iso, write_meta
from isabet.record.recorder import Recorder, RecordingPaths, finalize
from isabet.record.timing import analyze, format_report

GAP = load_rules()["camera"]["drop_gap_factor"]
NS_60 = 16_666_667


# --- IDs ---------------------------------------------------------------------


@pytest.mark.parametrize(
    ("rec_id", "kind"),
    [
        ("P07_S2_T05", "data"),
        ("T1_P01_A30", "T1"),
        ("T1_P12_A00", "T1"),
        ("T3_P01_L2_R03", "T3"),
        ("dev01", "dev"),
        ("dev99", "dev"),
    ],
)
def test_valid_ids(rec_id, kind):
    assert ids.id_kind(rec_id) == kind


@pytest.mark.parametrize(
    "rec_id",
    [
        "",
        "P7_S2_T05",
        "P07_S2_T5",
        "P07_S12_T05",
        "p07_s2_t05",
        "P07_S2_T05 ",
        "P07_S2_T05.avi",
        "../P07_S2_T05",
        "T1_P01_A3",
        "T2_P01_A30",
        "T3_P01_K2_D03",
        "T3_P01_L2_R3",
        "T1_P01_A30_x",
        "dev1",
        "dev001",
        "DEV01",
        "dev01.mp4",
        "dev_01",
    ],
)
def test_invalid_ids(rec_id):
    with pytest.raises(ids.InvalidIdError):
        ids.id_kind(rec_id)


def test_output_dirs(tmp_path):
    assert ids.output_dir("P07_S2_T05", tmp_path) == tmp_path.resolve() / "raw"
    assert (
        ids.output_dir("T1_P01_A30", tmp_path)
        == tmp_path.resolve() / "feasibility" / "T1"
    )
    assert (
        ids.output_dir("T3_P01_L2_R03", tmp_path)
        == tmp_path.resolve() / "feasibility" / "T3"
    )
    assert ids.output_dir("dev01", tmp_path) == tmp_path.resolve() / "raw" / "dev"


def test_output_dir_refuses_repo():
    with pytest.raises(ValueError, match="inside the repo"):
        ids.output_dir("P07_S2_T05", REPO / "data")


def test_schema_id_pattern_matches_python():
    schema = json.loads(
        (REPO / "shared/contracts/recording_meta.schema.json").read_text()
    )
    alternatives = schema["properties"]["id"]["pattern"].strip("^$()").split("|")
    assert alternatives == [p.pattern for p in ids.PATTERNS.values()]


def test_dev_id_matches_schema():
    m = meta(rec_id="dev01", video="dev01.mp4")
    assert meta_errors(m) == []


def test_cli_rejects_bad_id(capsys):
    assert main(["record", "--id", "X1"]) == 2
    assert "invalid recording ID" in capsys.readouterr().out


# --- drop detection ----------------------------------------------------------


def stamps(n, interval=NS_60, skip=(), jitter=None):
    """n delivered frames at a steady interval; indices in skip are never delivered."""
    rng = np.random.default_rng(0)
    out, k = [], 0
    while len(out) < n:
        if k not in skip:
            j = 0 if jitter is None else int(rng.uniform(-jitter, jitter) * interval)
            out.append(k * interval + j)
        k += 1
    return out


def test_steady_60fps_no_drops():
    r = analyze(stamps(600), GAP)
    assert r.frames_total == 600
    assert r.frames_dropped == 0
    assert r.fps_measured == pytest.approx(60, rel=1e-3)


def test_jitter_is_not_a_drop():
    assert analyze(stamps(600, jitter=0.2), GAP).frames_dropped == 0


def test_single_and_burst_drops():
    r = analyze(stamps(600, skip={100, 300, 301, 302}), GAP)
    assert r.frames_dropped == 4
    assert [(g.frame_idx, g.missing) for g in r.gaps] == [(100, 1), (299, 3)]


def test_gap_just_over_threshold_counts_once():
    t = [i * NS_60 for i in range(10)]
    t[5:] = [x + int(0.6 * NS_60) for x in t[5:]]  # 1.6x interval
    r = analyze(t, GAP)
    assert r.frames_dropped == 1


def test_gap_under_threshold_is_not_a_drop():
    t = [i * NS_60 for i in range(10)]
    t[5:] = [x + int(0.4 * NS_60) for x in t[5:]]  # 1.4x interval
    assert analyze(t, GAP).frames_dropped == 0


def test_slow_camera_is_low_fps_not_drops():
    r = analyze(stamps(300, interval=2 * NS_60), GAP)  # asked 60, got 30
    assert r.frames_dropped == 0
    assert r.fps_measured == pytest.approx(30, rel=1e-3)


def test_too_few_frames():
    assert analyze([], GAP).fps_measured is None
    assert analyze([5], GAP).frames_dropped == 0


def test_backwards_time_rejected():
    with pytest.raises(ValueError):
        analyze([0, 10, 5], GAP)


# --- meta.json ---------------------------------------------------------------


def meta(**over):
    kw = {
        "rec_id": "P07_S2_T05",
        "source": "camera",
        "video": "P07_S2_T05.avi",
        "device": "/dev/video10",
        "codec": "MJPG",
        "width": 1920,
        "height": 1080,
        "mirrored": False,
        "fps_requested": 60.0,
        "timing": analyze(stamps(120, skip={50}), GAP),
        "started_at": now_iso(),
        "operator": "tester",
    }
    kw.update(over)
    return build_meta(**kw)


def test_camera_meta_matches_schema():
    m = meta()
    assert meta_errors(m) == []
    assert m["frames_total"] == 120 and m["frames_dropped"] == 1


def test_import_meta_matches_schema():
    m = meta(
        source="phone_import",
        video="P07_S2_T05.mp4",
        device=None,
        device_model="samsung SM-G991B",
        codec="hevc",
        mirrored=None,
        fps_requested=None,
    )
    assert meta_errors(m) == []
    assert m["mirrored"] is None
    assert m["device_model"] == "samsung SM-G991B"
    # The test timing has a gap, but a phone video cannot show drops: unknown.
    assert m["frames_dropped"] is None


def test_frames_dropped_null_only_for_imports():
    camera = meta()
    camera["frames_dropped"] = None
    assert meta_errors(camera)  # a camera recording always counts its drops
    old_import = meta(source="phone_import", video="P07_S2_T05.mp4", device=None)
    old_import["frames_dropped"] = 0  # meta.json written before drops were null
    assert meta_errors(old_import) == []
    old_import["frames_dropped"] = -1
    assert meta_errors(old_import)


def test_report_without_drop_count():
    timing = analyze(stamps(120, skip={50}), GAP)
    assert "dropped frames: 1 " in format_report(timing, None)
    text = format_report(timing, None, drops_known=False)
    assert "dropped frames: unknown" in text
    assert "lost" not in text  # no gap lines


@pytest.mark.parametrize("mirrored", [True, False, None])
def test_mirrored_values_match_schema(mirrored):
    m = meta(mirrored=mirrored)
    assert meta_errors(m) == []
    assert m["mirrored"] is mirrored


def test_mirrored_is_required():
    m = meta()
    del m["mirrored"]
    assert meta_errors(m)


def test_device_model_left_out_when_unknown():
    assert "device_model" not in meta(device_model=None)
    assert "device_model" not in meta(device_model="")


@pytest.mark.parametrize(
    ("tags", "expected"),
    [
        (
            {"com.android.manufacturer": "samsung", "com.android.model": "SM-G991B"},
            "samsung SM-G991B",
        ),
        (
            {
                "com.apple.quicktime.make": "Apple",
                "com.apple.quicktime.model": "iPhone 15",
            },
            "Apple iPhone 15",
        ),
        (
            {
                "com.android.manufacturer": "Google",
                "com.android.model": "Google Pixel 8",
            },
            "Google Pixel 8",
        ),
        ({"com.android.model": "SM-G991B"}, "SM-G991B"),
        ({"com.android.manufacturer": "samsung"}, None),
        ({"encoder": "Lavf"}, None),
    ],
)
def test_device_model_from_tags(tags, expected):
    assert device_model_from(tags) == expected


def test_focal_px_needs_its_long_edge():
    assert meta_errors(meta(focal_px=1450.5, focal_px_long_edge=1920)) == []
    assert meta_errors(meta(focal_px=1450.5))
    assert meta_errors(meta(focal_px_long_edge=1920))


@pytest.mark.parametrize(
    "bad",
    [
        {"started_at": "2026-12-13T14:05:00"},  # no time zone
        {"started_at": "yesterday"},
        {"id": "X1"},
        {"source": "webcam"},
        {"frames_dropped": -1},
        {"git_commit": "not-a-sha"},
        {"extra": 1},
        {"video": "../x.avi"},
        {"device_model": ""},
        {"mirrored": "true"},
        {"mirrored": 1},
    ],
    ids=lambda d: next(iter(d)),
)
def test_meta_schema_rejects(bad):
    m = meta()
    m.update(bad)
    assert meta_errors(m)


def test_write_meta_refuses_invalid(tmp_path):
    m = meta()
    m["width"] = 0
    with pytest.raises(ValueError):
        write_meta(tmp_path / "x.meta.json", m)
    assert not (tmp_path / "x.meta.json").exists()


# --- writer thread with a synthetic source -----------------------------------


def test_recorder_writes_avi_csv_meta(tmp_path):
    import cv2

    paths = RecordingPaths.for_id("P07_S2_T05", tmp_path)
    size = (64, 48)
    rec = Recorder(paths, size, 60.0, queue_frames=4)
    rec.start()
    t = stamps(30, skip={10})
    for i, t_ns in enumerate(t):
        rec.push(np.full((48, 64, 3), i * 8, np.uint8), 1_000_000_000 + t_ns)
    got = rec.finish()
    rec.push(np.zeros((48, 64, 3), np.uint8), 0)  # after finish: ignored
    assert len(got) == 30

    rows = list(csv.reader(paths.frames_csv.open()))
    assert rows[0] == ["frame_idx", "t_ns"]
    assert [int(r[0]) for r in rows[1:]] == list(range(30))
    assert [int(r[1]) for r in rows[1:]] == t

    cap = cv2.VideoCapture(str(paths.video))
    n = 0
    while cap.read()[0]:
        n += 1
    assert n == 30

    timing = finalize(
        "P07_S2_T05",
        paths,
        got,
        source="camera",
        device="/dev/video0",
        codec="MJPG",
        size=size,
        mirrored=False,
        fps_requested=60.0,
        started_at=now_iso(),
        operator="tester",
        focal_px=None,
        focal_px_long_edge=None,
    )
    assert timing.frames_dropped == 1
    m = json.loads(paths.meta.read_text())
    assert meta_errors(m) == []
    assert m["frames_total"] == 30
    assert m["video"] == "P07_S2_T05.avi"
    assert "device_model" not in m
    assert m["mirrored"] is False


def test_recorder_reports_writer_failure(tmp_path):
    paths = RecordingPaths.for_id("P07_S2_T05", tmp_path)
    rec = Recorder(paths, (64, 48), 60.0, queue_frames=2)
    rec.start()
    rec.push(np.zeros((10, 10, 3), np.uint8), 0)  # wrong size
    with pytest.raises(RuntimeError):
        rec.finish()


# --- import ------------------------------------------------------------------


def test_parse_packet_pts_sorts_and_skips_na():
    text = "0\n3000\n1500\nN/A\n4500,\n"
    assert parse_packet_pts(text, Fraction(1, 90000)) == [
        0,
        16_666_666,
        33_333_333,
        50_000_000,
    ]


def test_started_at_has_zone(tmp_path):
    f = tmp_path / "v.mp4"
    f.write_bytes(b"")
    assert (
        meta_errors(meta(started_at=started_at_from("2026-12-13T11:05:00.000000Z", f)))
        == []
    )
    assert meta_errors(meta(started_at=started_at_from(None, f))) == []


@pytest.mark.skipif(shutil.which("ffmpeg") is None, reason="needs ffmpeg")
def test_import_synthetic_video(tmp_path, monkeypatch, capsys):
    src = tmp_path / "phone.mp4"
    subprocess.run(
        ["ffmpeg", "-v", "error", "-f", "lavfi", "-i", "testsrc=size=160x120:rate=30",
         "-t", "1", "-c:v", "mpeg4", "-movflags", "use_metadata_tags",
         "-metadata", "com.android.manufacturer=TestMaker",
         "-metadata", "com.android.model=TestPhone", str(src)],
        check=True,
    )  # fmt: skip
    data = tmp_path / "data"
    monkeypatch.setenv("ISABET_DATA", str(data))
    assert (
        main(["record", "--id", "T1_P01_A30", "--import", str(src), "--operator", "t"])
        == 0
    )
    out = data / "feasibility" / "T1"
    assert (out / "T1_P01_A30.mp4").read_bytes() == src.read_bytes()
    m = json.loads((out / "T1_P01_A30.meta.json").read_text())
    assert (m["video"], m["device"]) == ("T1_P01_A30.mp4", None)
    assert m["device_model"] == "TestMaker TestPhone"
    assert m["mirrored"] is None  # no --mirrored: unknown
    assert meta_errors(m) == []
    assert (m["source"], m["width"], m["height"], m["frames_total"]) == (
        "phone_import",
        160,
        120,
        30,
    )
    assert m["frames_dropped"] is None  # unknown for a phone video
    assert "dropped frames: unknown" in capsys.readouterr().out
    assert m["fps_measured"] == pytest.approx(30, rel=1e-3)
    rows = list(csv.reader((out / "T1_P01_A30.frames.csv").open()))
    assert len(rows) == 31 and rows[1] == ["0", "0"]
    # A second import under the same ID is refused.
    assert main(["record", "--id", "T1_P01_A30", "--import", str(src)]) == 1

    for rec_id, flag in (("T1_P01_A45", "true"), ("T1_P01_A60", "false")):
        args = ["record", "--id", rec_id, "--import", str(src), "--mirrored", flag]
        assert main(args) == 0
        m = json.loads((out / f"{rec_id}.meta.json").read_text())
        assert m["mirrored"] is (flag == "true")


def test_cli_mirrored_needs_import(capsys):
    assert main(["record", "--id", "P07_S2_T05", "--mirrored", "true"]) == 2
    assert "--mirrored goes with --import" in capsys.readouterr().out


# --- audio ----------------------------------------------------------------------


def test_every_alert_has_audio():
    assert audio_problems() == []


def test_missing_audio_reported(tmp_path):
    assert len(audio_problems(audio_root=tmp_path)) == len(
        json.loads((REPO / "shared/alerts/alerts.json").read_text())["alerts"]
    )


# --- live (camera) -------------------------------------------------------------


@pytest.mark.live
def test_live_camera_delivers_frames():
    import os

    from isabet.io.camera import CameraSettings, CameraSource

    device = os.environ.get("ISABET_CAMERA", "/dev/video10")
    with CameraSource(CameraSettings(device=device)) as cam:
        t = [cam.read()[1] for _ in range(120)]
    r = analyze(t, GAP)
    print(cam.info, r)
    assert r.fps_measured and r.fps_measured > 10
