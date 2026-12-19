"""Real frame rate and dropped frames from frame timestamps."""

from __future__ import annotations

import itertools
import statistics
from collections.abc import Sequence
from dataclasses import dataclass, field


@dataclass(frozen=True)
class Gap:
    frame_idx: int  # the frame that arrived late
    gap_ns: int
    missing: int  # estimated frames lost in this gap


@dataclass(frozen=True)
class TimingReport:
    frames_total: int
    duration_s: float
    fps_measured: float | None  # None with fewer than two frames
    expected_interval_ns: int | None
    frames_dropped: int
    gaps: list[Gap] = field(default_factory=list)


def analyze(t_ns: Sequence[int], gap_factor: float) -> TimingReport:
    """Measure fps and count drops.

    The expected interval is the median frame interval, so a camera that steadily
    delivers 30 fps when 60 was asked for shows as a low fps_measured, not as
    every other frame dropped. A gap longer than gap_factor x the expected
    interval is a drop; it is counted as round(gap / expected) - 1 frames, at
    least one.
    """
    n = len(t_ns)
    if n < 2:
        return TimingReport(n, 0.0, None, None, 0)
    duration_ns = t_ns[-1] - t_ns[0]
    intervals = [b - a for a, b in itertools.pairwise(t_ns)]
    if min(intervals) < 0:
        raise ValueError("frame timestamps go backwards")
    expected = int(statistics.median(intervals))
    fps = (n - 1) * 1e9 / duration_ns if duration_ns > 0 else None
    gaps: list[Gap] = []
    if expected > 0:
        for i, gap in enumerate(intervals, start=1):
            if gap > gap_factor * expected:
                gaps.append(Gap(i, gap, max(1, round(gap / expected) - 1)))
    return TimingReport(
        frames_total=n,
        duration_s=duration_ns / 1e9,
        fps_measured=fps,
        expected_interval_ns=expected,
        frames_dropped=sum(g.missing for g in gaps),
        gaps=gaps,
    )


def format_report(
    report: TimingReport, fps_requested: float | None, *, drops_known: bool = True
) -> str:
    """`drops_known=False` (phone videos): the dropped-frame line says unknown."""
    lines = [
        f"frames: {report.frames_total} in {report.duration_s:.2f} s",
        "real fps: "
        + ("n/a" if report.fps_measured is None else f"{report.fps_measured:.2f}")
        + ("" if fps_requested is None else f" (requested {fps_requested:g})"),
    ]
    if not drops_known:
        lines.append(
            "dropped frames: unknown (a phone video only holds the frames the "
            "phone encoded)"
        )
        return "\n".join(lines)
    pct = (
        100
        * report.frames_dropped
        / max(1, report.frames_total + report.frames_dropped)
    )
    lines.append(
        f"dropped frames: {report.frames_dropped} ({pct:.2f}%) in {len(report.gaps)} gap(s)"
    )
    for g in report.gaps[:10]:
        lines.append(
            f"  before frame {g.frame_idx}: {g.gap_ns / 1e6:.1f} ms, ~{g.missing} lost"
        )
    if len(report.gaps) > 10:
        lines.append(f"  ... {len(report.gaps) - 10} more")
    if (
        fps_requested
        and report.fps_measured is not None
        and report.fps_measured < 0.9 * fps_requested
    ):
        lines.append(
            "WARNING: the camera delivers fewer fps than requested "
            "(dim light lengthens exposure on many webcams)"
        )
    return "\n".join(lines)
