"""Video file source on synthetic videos (no person, no model)."""

import itertools

import pytest
from isabet.io.video_file import MonotonicMs, VideoFileSource, read_frames_csv
from synthetic import write_video


def test_monotonic_rounds_and_fixes():
    clock = MonotonicMs()
    assert [clock(t) for t in (0, 16.6, 16.9, 16.2, 50.4)] == [0, 17, 18, 19, 50]
    assert clock.fixes == 2


def test_monotonic_never_repeats():
    clock = MonotonicMs()
    out = [clock(5.0) for _ in range(4)]
    assert out == [5, 6, 7, 8]
    assert clock.fixes == 3


def _csv(path, rows, header="frame_idx,t_ns"):
    path.write_text(header + "\n" + "".join(f"{a},{b}\n" for a, b in rows))
    return path


def test_read_frames_csv(tmp_path):
    p = _csv(tmp_path / "x.frames.csv", [(0, 0), (1, 16_683_112), (2, 33_349_870)])
    assert read_frames_csv(p) == [0.0, 16.683112, 33.34987]


@pytest.mark.parametrize(
    ("rows", "header"),
    [([(0, 0), (2, 5)], "frame_idx,t_ns"), ([(0, 0)], "idx,t")],
    ids=["gap", "header"],
)
def test_read_frames_csv_rejects(tmp_path, rows, header):
    with pytest.raises(ValueError):
        read_frames_csv(_csv(tmp_path / "x.frames.csv", rows, header))


def test_source_reads_all_frames_in_order(tmp_path):
    video = write_video(tmp_path / "v.avi", n=12, fps=30.0)
    with VideoFileSource(video) as src:
        frames = list(src.frames())
        info = src.info
    assert [f.idx for f in frames] == list(range(12))
    t = [f.t_ms for f in frames]
    assert t[0] == 0 and all(b > a for a, b in itertools.pairwise(t))
    assert t[-1] == pytest.approx(11 * 1000 / 30, abs=1)
    assert (info.width, info.height) == (64, 48)
    assert frames[0].bgr.shape == (48, 64, 3)
    assert info.rotation_applied == 0
    assert info.ts_source in ("container", "fps")
    assert info.frames_total == 12
    # frame k was written with brightness 10 * k (MJPG is lossy)
    assert abs(float(frames[5].bgr.mean()) - 50) < 3


def test_source_prefers_frames_csv(tmp_path):
    video = write_video(tmp_path / "v.avi", n=4)
    _csv(
        tmp_path / "v.frames.csv",
        [(0, 0), (1, 40_000_000), (2, 40_200_000), (3, 99_000_000)],
    )
    with VideoFileSource(video) as src:
        t = [f.t_ms for f in src.frames()]
        info = src.info
    assert info.ts_source == "frames_csv"
    assert t == [0, 40, 41, 99]  # 40.2 rounds to 40 -> fixed to 41
    assert info.ts_fixes == 1


def test_source_frames_csv_row_count_must_match(tmp_path):
    video = write_video(tmp_path / "v.avi", n=4)
    _csv(tmp_path / "v.frames.csv", [(0, 0), (1, 10)])
    with VideoFileSource(video) as src, pytest.raises(ValueError, match="rows"):
        list(src.frames())


def test_source_missing_file(tmp_path):
    with pytest.raises(FileNotFoundError):
        VideoFileSource(tmp_path / "nope.mp4")


def test_source_mirrored_flips_horizontally(tmp_path):
    import cv2
    import numpy as np

    path = tmp_path / "half.avi"
    w = cv2.VideoWriter(str(path), cv2.VideoWriter_fourcc(*"MJPG"), 30, (64, 48))
    img = np.zeros((48, 64, 3), np.uint8)
    img[:, :32] = 255  # left half white
    for _ in range(3):
        w.write(img)
    w.release()
    for mirrored, bright_left in ((None, True), (False, True), (True, False)):
        with VideoFileSource(path, mirrored=mirrored) as src:
            f = next(iter(src.frames())).bgr
            assert src.info.mirrored is mirrored
        left, right = float(f[:, :16].mean()), float(f[:, 48:].mean())
        assert (left > right) is bright_left
