"""Frame picking rules for the visual check, on synthetic rows."""

from isabet.perception.check import measures_from_row, pick_frames


def row(i, ear_l, ear_r, pitch=0.0, yaw=0.0, dist=400.0, iris=40.0, face=True):
    return {
        "i": i,
        "t_ms": i * 10,
        "face": face,
        "ear_l": ear_l,
        "ear_r": ear_r,
        "pitch_deg": pitch,
        "yaw_deg": yaw,
        "dist_mm": dist,
        "iris_px": iris,
        "eye_l": {"x": 1.0, "y": 2.0},
        "eye_r": None,
    }


def test_pick_frames():
    rows = [
        row(0, 0.30, 0.30, pitch=10, yaw=5),
        row(1, 0.31, 0.29, pitch=1, yaw=-1),  # straight
        row(2, 0.05, 0.20),  # left closed: ear_r - ear_l largest
        row(3, 0.20, 0.06),  # right closed: ear_l - ear_r largest
        row(4, 0.25, 0.25, pitch=40),  # head back
        row(5, 0.28, 0.28, yaw=8, dist=150),  # close
        row(6, None, None, face=False),
    ]
    rows[6].update(pitch_deg=None, yaw_deg=None, dist_mm=None, iris_px=None)
    picks = {label: r["i"] for label, r in pick_frames(rows)}
    assert picks == {
        "straight": 1,
        "left_closed": 2,
        "right_closed": 3,
        "head_back": 4,
        "close": 5,
    }


def test_close_falls_back_to_iris():
    rows = [row(0, 0.3, 0.3, dist=None, iris=40), row(1, 0.3, 0.3, dist=None, iris=90)]
    assert dict(pick_frames(rows))["close"]["i"] == 1


def test_no_faces_no_picks():
    assert pick_frames([row(0, None, None, face=False) | {"pitch_deg": None}]) == []


def test_measures_from_row():
    m = measures_from_row(row(3, 0.2, 0.1))
    assert m.eye_l.x == 1.0 and m.eye_r is None and m.i == 3


def test_closed_rule_ignores_both_eyes_half_closed():
    rows = [
        row(0, 0.30, 0.30),
        row(1, 0.02, 0.10),  # left shut, right half closed: left_closed
        row(2, 0.15, 0.15, pitch=40),  # both lower, no difference
    ]
    picks = dict(pick_frames(rows))
    assert picks["left_closed"]["i"] == 1
