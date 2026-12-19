"""`isabet record --import <video>`: bring a phone video in under a recording ID.

Frame times come from the container's presentation timestamps (ffprobe), so a
phone's variable frame rate and its dropped frames are kept as they are.
"""

from __future__ import annotations

import json
import shutil
import subprocess
from dataclasses import dataclass
from datetime import UTC, datetime
from fractions import Fraction
from pathlib import Path

from isabet.record import meta as meta_mod
from isabet.record.ids import output_dir
from isabet.record.recorder import RecordingPaths, finalize
from isabet.record.timing import format_report


@dataclass(frozen=True)
class ProbeInfo:
    codec: str
    width: int  # display orientation (rotation applied, as decoders deliver it)
    height: int
    t_ns: list[int]  # presentation times relative to the first frame, sorted
    creation_time: str | None
    device_model: str | None = None


def _ffprobe(*args: str) -> str:
    if shutil.which("ffprobe") is None:
        raise RuntimeError("ffprobe not found; install ffmpeg")
    return subprocess.run(
        ["ffprobe", "-v", "error", *args], capture_output=True, text=True, check=True
    ).stdout


def parse_packet_pts(csv_text: str, time_base: Fraction) -> list[int]:
    """Lines of `pts` (ffprobe -show_entries packet=pts -of csv=p=0) -> ns from the first frame.

    Packets come in decode order; with B-frames that is not display order, so
    the times are sorted. Packets without a pts (N/A) are skipped.
    """
    pts = sorted(
        int(field)
        for line in csv_text.splitlines()
        if (field := line.strip().split(",")[0]) and field.lstrip("-").isdigit()
    )
    if not pts:
        return []
    p0 = pts[0]
    return [int((p - p0) * time_base * 1_000_000_000) for p in pts]


def _rotation(stream: dict) -> int:
    for side in stream.get("side_data_list", []):
        if "rotation" in side:
            return int(side["rotation"])
    return int(stream.get("tags", {}).get("rotate", 0))


def probe(video: Path) -> ProbeInfo:
    info = json.loads(
        _ffprobe(
            "-select_streams",
            "v:0",
            "-show_entries",
            "stream=codec_name,width,height,time_base:stream_tags:stream_side_data:format_tags",
            "-of",
            "json",
            str(video),
        )
    )
    if not info.get("streams"):
        raise ValueError(f"no video stream in {video}")
    stream = info["streams"][0]
    width, height = int(stream["width"]), int(stream["height"])
    if abs(_rotation(stream)) % 180 == 90:
        width, height = height, width
    t_ns = parse_packet_pts(
        _ffprobe(
            "-select_streams",
            "v:0",
            "-show_entries",
            "packet=pts",
            "-of",
            "csv=p=0",
            str(video),
        ),
        Fraction(stream["time_base"]),
    )
    creation = stream.get("tags", {}).get("creation_time") or info.get(
        "format", {}
    ).get("tags", {}).get("creation_time")
    tags = {**info.get("format", {}).get("tags", {}), **stream.get("tags", {})}
    return ProbeInfo(
        stream["codec_name"], width, height, t_ns, creation, device_model_from(tags)
    )


# Make and model tags phones write into their videos (Android, Apple).
MAKE_TAGS = ("com.android.manufacturer", "com.apple.quicktime.make", "make")
MODEL_TAGS = ("com.android.model", "com.apple.quicktime.model", "model")


def device_model_from(tags: dict[str, str]) -> str | None:
    """'<make> <model>' from container tags; None if there is no model tag."""
    lower = {k.lower(): str(v).strip() for k, v in tags.items()}
    model = next((lower[k] for k in MODEL_TAGS if lower.get(k)), None)
    if not model:
        return None
    make = next((lower[k] for k in MAKE_TAGS if lower.get(k)), "")
    if make and not model.lower().startswith(make.lower()):
        return f"{make} {model}"
    return model


def started_at_from(creation_time: str | None, video: Path) -> str:
    """Container creation time if present, else the file's modification time; local zone."""
    if creation_time:
        try:
            dt = datetime.fromisoformat(creation_time)
            if dt.tzinfo is None:
                dt = dt.replace(tzinfo=UTC)
            return dt.astimezone().isoformat(timespec="milliseconds")
        except ValueError:
            pass
    mtime = datetime.fromtimestamp(video.stat().st_mtime).astimezone()
    return mtime.isoformat(timespec="milliseconds")


def import_video(
    video: Path,
    rec_id: str,
    *,
    operator: str,
    mirrored: bool | None = None,
    focal_px: float | None = None,
    focal_px_long_edge: int | None = None,
) -> int:
    if not video.is_file():
        print(f"no such file: {video}")
        return 1
    out = output_dir(rec_id)
    paths = RecordingPaths.for_id(rec_id, out, video_ext=video.suffix.lower() or ".mp4")
    if existing := paths.existing():
        print(f"refusing to overwrite: {', '.join(map(str, existing))}")
        return 1
    info = probe(video)
    if not info.t_ns:
        print(f"no video frames found in {video}")
        return 1
    out.mkdir(parents=True, exist_ok=True)
    shutil.copy2(video, paths.video)
    meta_mod.write_frames_csv(paths.frames_csv, info.t_ns)
    timing = finalize(
        rec_id,
        paths,
        info.t_ns,
        source="phone_import",
        device=None,
        codec=info.codec,
        size=(info.width, info.height),
        mirrored=mirrored,
        fps_requested=None,
        started_at=started_at_from(info.creation_time, video),
        operator=operator,
        focal_px=focal_px,
        focal_px_long_edge=focal_px_long_edge,
        device_model=info.device_model,
    )
    print(format_report(timing, None, drops_known=False))
    print(f"files: {paths.video}, {paths.frames_csv}, {paths.meta}")
    return 0
