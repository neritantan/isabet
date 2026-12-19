"""T1 report logic on synthetic tables, and the CLI on synthetic run outputs."""

import importlib.util
import json
from pathlib import Path

import numpy as np
import pytest
from isabet.analysis import t1
from isabet.measures.frame import frame_measures
from isabet.pipeline import frame_line
from synthetic import face_points

P = t1.Params()


def row(i, iris=12.0, eye_w=30.0, face=True, pitch=30.0):
    return {
        "i": i,
        "t_ms": i * 33,
        "face": face,
        "iris_px": iris if face else None,
        "eye_w_px": eye_w if face else None,
        "ratio": iris / eye_w if face and iris and eye_w else None,
        "pitch_deg": pitch if face else None,
    }


@pytest.mark.parametrize(
    ("stem", "expected"),
    [
        ("T1_P01_A30", ("P01", 30)),
        ("T1_P12_A00", ("P12", 0)),
        ("T1_P03_A105", ("P03", 105)),
        ("T1_P1_A30", None),
        ("T3_P01_L2_R03", None),
        ("T1_P01_A30_extra", None),
        ("holiday", None),
    ],
)
def test_parse_id(stem, expected):
    assert t1.parse_id(stem) == expected


def _series(values, step_ms=33):
    """Rows with face and the given iris values, one every step_ms."""
    rows = []
    for k, v in enumerate(values):
        r = row(k, iris=v, eye_w=v / 0.4 if v else 30.0, face=v is not None)
        r["t_ms"] = k * step_ms
        rows.append(r)
    return rows


def test_ratio_range():
    m = t1.mark([row(0, iris=12.0), row(1, iris=20.0), row(2, iris=7.5)], P)
    assert [r["ratio_ok"] for r in m] == [True, False, False]  # 0.4, 0.67, 0.25
    assert [r["valid"] for r in m] == [True, False, False]


def test_jump_against_window_median():
    values = [12.0] * 20 + [14.0, 12.0, 12.5]  # +16.7% spike, back, +4.2%
    m = t1.mark(_series(values), P)
    assert [r["jump"] for r in m] == [False] * 20 + [True, False, False]
    assert m[20]["valid"] is False and m[21]["valid"] is True


def test_first_frame_and_gaps_are_not_tested():
    # 1 s without a face empties the 0.5 s window: the next iris is not tested.
    values = [12.0] * 5 + [None] * 30 + [20.0, 20.2]
    m = t1.mark(_series(values), P)
    assert not any(r["jump"] for r in m)
    assert m[0]["jump"] is False


def test_slow_real_movement_is_not_a_jump():
    # Head moving towards the camera: iris grows 0.8% per frame at 30 fps,
    # about 25% over a second, but never 10% off the last 0.5 s median.
    values = [12.0 * 1.008**k for k in range(60)]
    m = t1.mark(_series(values), P)
    assert not any(r["jump"] for r in m)
    assert values[-1] / values[0] > 1.5


def test_jump_rule_is_independent_of_the_frame_rate():
    # The same physical signal: iris steps up 20% at t = 1000 ms.
    def run(fps):
        step = 1000 / fps
        n = int(2000 / step)
        values = [12.0 if k * step < 1000 else 14.4 for k in range(n)]
        rows = _series(values, step_ms=step)
        return [r["t_ms"] for r in t1.mark(rows, P) if r["jump"]]

    j30, j60 = run(30), run(60)
    assert j30 and j60
    assert abs(j30[0] - j60[0]) < 34  # both start at the step
    span30, span60 = j30[-1] - j30[0], j60[-1] - j60[0]
    assert abs(span30 - span60) < 34  # until the median catches up, in time


def test_jump_window_is_a_parameter():
    values = [12.0] * 10 + [13.5] * 3  # +12.5%
    short = t1.mark(_series(values), t1.Params(jump_window_s=0.04))
    long = t1.mark(_series(values), P)
    # 40 ms ~ one frame: only the first 13.5 differs from its window.
    assert [r["jump"] for r in short[10:]] == [True, False, False]
    assert [r["jump"] for r in long[10:]] == [True, True, True]


def _with_eyes(rows, ears=None, scores=None):
    """Sets ear_l/_r (both eyes) and blink_score_l/_r per row; default open eyes."""
    for k, r in enumerate(rows):
        e = 0.3 if ears is None else ears[k]
        b = 0.1 if scores is None else scores[k]
        r.update(ear_l=e, ear_r=e, blink_score_l=b, blink_score_r=b)
    return rows


def test_blink_by_low_ear_is_not_a_jump():
    # Lid closes for 3 frames: EAR 0.1 < 0.6 x 0.3 and the iris shrinks 30%.
    values = [12.0] * 20 + [8.4] * 3 + [12.0] * 5
    ears = [0.3] * 20 + [0.1] * 3 + [0.3] * 5
    m = t1.mark(_with_eyes(_series(values), ears=ears), P)
    assert [r["blink"] for r in m] == [False] * 20 + [True] * 3 + [False] * 5
    assert not any(r["jump"] for r in m)
    # Without the EAR values the same dip is a jump.
    assert any(r["jump"] for r in t1.mark(_series(values), P))


def test_blink_by_score_is_not_a_jump():
    values = [12.0] * 20 + [9.0] * 2 + [12.0] * 5
    scores = [0.1] * 20 + [0.8] * 2 + [0.1] * 5
    m = t1.mark(_with_eyes(_series(values), scores=scores), P)
    assert [r["blink"] for r in m][19:23] == [False, True, True, False]
    assert not any(r["jump"] for r in m)
    high = t1.mark(
        _with_eyes(_series(values), scores=scores), t1.Params(blink_score_min=0.9)
    )
    assert not any(r["blink"] for r in high) and any(r["jump"] for r in high)


def test_blink_frames_do_not_enter_the_window_median():
    # A long blink (iris 8.4) would pull the median down so the reopened eye
    # looked like a jump; blink frames are kept out of the window.
    # A 0.2 s window holds only blink frames when the eye reopens.
    short = t1.Params(jump_window_s=0.2)
    values = [12.0] * 20 + [8.4] * 8 + [12.0] * 3
    ears = [0.3] * 20 + [0.1] * 8 + [0.3] * 3
    m = t1.mark(_with_eyes(_series(values), ears=ears), short)
    assert not any(r["jump"] for r in m)
    # If the blink frames entered the window, the reopened eye would be a jump.
    m = t1.mark(_series(values), short)
    assert m[28]["jump"] is True


def test_one_closed_eye_is_a_blink():
    rows = _with_eyes(_series([12.0] * 10))
    rows[5]["ear_r"] = 0.05
    assert [r["blink"] for r in t1.mark(rows, P)].count(True) == 1


def test_summarize_counts_blinks_and_eye_height():
    values = [12.0] * 20 + [8.4] * 3
    rows = _with_eyes(_series(values), ears=[0.3] * 20 + [0.1] * 3)
    for r in rows:
        r["eye_y"] = 480.0
    s = t1.summarize(t1.mark(rows, P), "P01", 30, P, image_h=960)
    assert s["blinks"] == 3 and s["jumps"] == 0
    assert s["eye_y_ratio"] == pytest.approx(0.5)
    assert t1.summarize(t1.mark(rows, P), "P01", 30, P)["eye_y_ratio"] is None


def test_pitch_offset_section():
    sums = [
        t1.summarize(
            t1.mark([row(i, pitch=a - 18 + d) for i in range(10)], P), "P01", a, P
        )
        for a, d in ((0, 1.0), (30, -1.0), (60, 0.0))
    ]
    off = t1.pitch_offset(sums)
    assert off["mean"] == pytest.approx(-18.0)
    assert (off["min"], off["max"], off["n"]) == (-19.0, -17.0, 3)
    text = t1.render_markdown(sums, P, {})
    assert "## Pitch offset" in text and "Constant ~18° offset" in text
    assert "camera was at eye level" in text
    assert "MediaPipe's zero point" in text and "whatever its cause" in text
    assert t1.pitch_offset([]) is None


def test_summarize():
    rows = t1.mark(
        [row(i, iris=12.0 + (i % 2) * 0.2, pitch=28.0) for i in range(99)]
        + [row(99, face=False)],
        P,
    )
    s = t1.summarize(rows, "P01", 30, P)
    assert s["frames"] == 100
    assert s["face_ratio"] == pytest.approx(0.99)
    assert s["valid_iris_ratio"] == pytest.approx(0.99)
    assert s["jumps"] == 0
    assert s["iris_median_px"] == pytest.approx(12.0)
    assert 0 < s["iris_cv"] < 0.01
    assert s["pitch_median_deg"] == pytest.approx(28.0)
    assert s["pitch_minus_label_deg"] == pytest.approx(-2.0)
    assert s["in_target"] and s["pass"]


def test_pass_line_is_strictly_above():
    rows = t1.mark(
        [row(i) for i in range(95)] + [row(95 + i, face=False) for i in range(5)], P
    )
    s = t1.summarize(rows, "P01", 30, P)
    assert s["valid_iris_ratio"] == pytest.approx(0.95)
    assert not s["pass"]  # PDF: more than 95%


def test_no_face_at_all():
    s = t1.summarize(t1.mark([row(i, face=False) for i in range(10)], P), "P02", 60, P)
    assert s["face_ratio"] == 0 and s["valid_iris_ratio"] == 0
    assert s["iris_median_px"] is None and s["iris_cv"] is None
    assert s["pitch_minus_label_deg"] is None and not s["pass"]


def _s(person, angle, valid, p=P):
    n = 100
    rows = [row(i) for i in range(valid)] + [
        row(i, face=False) for i in range(valid, n)
    ]
    return t1.summarize(t1.mark(rows, p), person, angle, p)


def test_verdict_uses_target_range_only():
    ok = [_s("P01", 30, 100), _s("P01", 60, 99)]
    assert t1.verdict(ok) == "PASS"
    assert t1.verdict([*ok, _s("P01", 75, 10)]) == "PASS"  # outside 20-60
    assert t1.verdict([*ok, _s("P02", 45, 90)]) == "FAIL"
    assert t1.verdict([_s("P01", 0, 100)]) == "NO DATA IN TARGET RANGE"


def test_by_angle():
    agg = t1.by_angle([_s("P01", 30, 100), _s("P02", 30, 90), _s("P01", 0, 100)])
    assert [a["angle_deg"] for a in agg] == [0, 30]
    a30 = agg[1]
    assert a30["people"] == 2 and a30["passed"] == 1 and a30["recordings"] == 2
    assert a30["valid_iris_ratio_mean"] == pytest.approx(0.95)
    assert a30["valid_iris_ratio_min"] == pytest.approx(0.90)


def test_markdown_has_params_and_aggregates_only():
    md = t1.render_markdown(
        [_s("P01", 30, 100), _s("P02", 45, 90)],
        P,
        {"report git_commit": "abc1234"},
        skipped=2,
    )
    assert "**Result: FAIL**" in md
    assert (
        "0.3–0.55 | [Tahmin]" in md and "10% | [Tahmin]" in md and "> 95% | PDF" in md
    )
    assert "| P02 | 45° | 100 |" in md
    assert "`abc1234`" in md
    assert "2 file(s) skipped" in md
    assert "t_ms" not in md  # no per-frame data
    assert "**Preliminary:** 2 people" in md and "at least 5 people" in md


def test_markdown_not_preliminary_with_enough_people():
    summaries = [_s(f"P{k:02d}", 30, 100) for k in range(1, 6)]
    md = t1.render_markdown(summaries, P, {})
    assert "Preliminary" not in md
    one = t1.render_markdown(summaries[:1], P, {})
    assert "**Preliminary:** 1 person." in one


def test_frame_rows_from_run_outputs():
    pts = face_points(iris_d=12.0)
    lines = [
        frame_line(frame_measures(0, 0, pts, None, np.eye(4), iris_mm=11.7, f_px=None)),
        frame_line(frame_measures(33, 1, None, iris_mm=11.7, f_px=None)),
    ]
    lm = np.stack([pts.astype(np.float32), np.full_like(pts, np.nan, dtype=np.float32)])
    rows = t1.frame_rows(lines, lm)
    assert rows[0]["eye_w_px"] == pytest.approx(30.0)
    assert rows[0]["ratio"] == pytest.approx(0.4)
    assert rows[0]["pitch_deg"] == pytest.approx(0.0)
    assert rows[0]["ear_l"] is not None and rows[0]["eye_y"] is not None
    assert rows[1]["ear_l"] is None and rows[1]["eye_y"] is None
    assert rows[1]["face"] is False and rows[1]["ratio"] is None
    with pytest.raises(ValueError):
        t1.frame_rows(lines, lm[:1])


def test_frame_csv(tmp_path):
    path = tmp_path / "x.csv"
    t1.write_frame_csv(t1.mark([row(0), row(1, face=False)], P), path)
    text = path.read_text().splitlines()
    assert text[0] == ",".join(t1.CSV_FIELDS)
    assert text[2].startswith("1,33,False,,")


# --- CLI on synthetic `isabet run` outputs (no model, no video decoding) ---


def _tool():
    path = Path(__file__).resolve().parents[2] / "tools" / "t1_report.py"
    spec = importlib.util.spec_from_file_location("t1_report", path)
    mod = importlib.util.module_from_spec(spec)
    spec.loader.exec_module(mod)
    return mod


def _fake_run(out: Path, n: int, faces: int, iris_d: float = 12.0):
    out.mkdir(parents=True)
    pts = face_points(iris_d=iris_d)
    lines, lms = [], []
    for i in range(n):
        has = i < faces
        m = frame_measures(
            i * 33, i, pts if has else None, None, np.eye(4), iris_mm=11.7, f_px=None
        )
        lines.append(frame_line(m))
        lms.append(pts if has else np.full_like(pts, np.nan))
    (out / "frames.jsonl").write_text("".join(json.dumps(x) + "\n" for x in lines))
    np.save(out / "landmarks.npy", np.stack(lms).astype(np.float32))
    run = {
        "app_version": "0.1.0",
        "git_commit": "abc1234",
        "rules_version": "0.2.0",
        "model": {"name": "face_landmarker.task", "sha256": "6" * 64},
        "video": {"mirrored": None},
    }
    (out / "run.json").write_text(json.dumps(run))


def test_cli_end_to_end(tmp_path, capsys):
    rec = tmp_path / "T1"
    rec.mkdir()
    for name in (
        "T1_P01_A30.mp4",
        "T1_P01_A45.avi",
        "T1_P01_A30.meta.json",
        "T1_P01_A30.frames.csv",
        "Jane_Doe_selfie.mp4",
        "T1_P1_A30.mp4",
    ):
        (rec / name).write_bytes(b"")
    derived = tmp_path / "derived"
    _fake_run(derived / "T1_P01_A30", n=100, faces=100)
    _fake_run(derived / "T1_P01_A45", n=100, faces=80)
    md = tmp_path / "T1.md"

    assert _tool().main([str(rec), "--derived", str(derived), "--out-md", str(md)]) == 0

    _out, err = capsys.readouterr()
    assert "Jane_Doe_selfie.mp4" in err and "T1_P1_A30.mp4" in err
    assert "T1_P01_A30.meta.json" not in err
    text = md.read_text()
    assert "**Result: FAIL**" in text
    assert "| P01 | 30° | 100 | 100.0% | 100.0% |" in text
    assert "| P01 | 45° | 100 | 80.0% | 80.0% |" in text
    assert "Jane" not in text and "2 file(s) skipped" in text
    assert (derived / "T1_P01_A30" / "t1_frames.csv").is_file()
    assert (derived / "t1_summary.csv").read_text().startswith("person,angle_deg,")


def test_cli_options_change_the_parameters(tmp_path):
    rec = tmp_path / "T1"
    rec.mkdir()
    (rec / "T1_P01_A45.mp4").write_bytes(b"")
    derived = tmp_path / "derived"
    _fake_run(derived / "T1_P01_A45", n=100, faces=100, iris_d=20.0)  # ratio 0.67
    md = tmp_path / "T1.md"
    tool = _tool()
    tool.main([str(rec), "--derived", str(derived), "--out-md", str(md)])
    assert "**Result: FAIL**" in md.read_text()
    tool.main(
        [
            str(rec),
            "--derived",
            str(derived),
            "--out-md",
            str(md),
            "--ratio-max",
            "0.7",
            "--pass-ratio",
            "0.9",
            "--jump-max",
            "0.2",
            "--jump-window-s",
            "1.5",
            "--blink-score-min",
            "0.7",
        ]
    )
    text = md.read_text()
    assert "**Result: PASS**" in text and "0.3–0.7 | [Tahmin]" in text
    assert "window median | 20% | [Tahmin]" in text
    assert "median window | 1.5 s | [Tahmin]" in text
    assert "blink score >= | 0.7 | [Tahmin]" in text
    assert "open-eye EAR x | 0.6 | rules.json ear.closed_ratio" in text


def test_cli_empty_folder(tmp_path):
    assert _tool().main([str(tmp_path), "--out-md", str(tmp_path / "T1.md")]) == 1
    assert not (tmp_path / "T1.md").exists()
