"""<ID>.meta.json and <ID>.frames.csv (shared/contracts/recording_meta.schema.json)."""

from __future__ import annotations

import csv
import getpass
import json
import subprocess
from collections.abc import Sequence
from datetime import datetime
from importlib.metadata import PackageNotFoundError, version
from pathlib import Path

from jsonschema import Draft202012Validator

from isabet.paths import CONTRACTS, REPO, load_json
from isabet.record.timing import TimingReport

SCHEMA_VERSION = 1
# Sources whose timestamps cannot show dropped frames: a phone video only has the
# frames the phone encoded, so frames_dropped is null (unknown), not 0.
DROPS_UNKNOWN_SOURCES = frozenset({"phone_import"})
CSV_HEADER = ("frame_idx", "t_ns")


def app_version() -> str:
    try:
        return version("isabet")
    except PackageNotFoundError:
        return "0.0.0"


def git_commit() -> str | None:
    try:
        sha = subprocess.run(
            ["git", "-C", str(REPO), "rev-parse", "HEAD"],
            capture_output=True,
            text=True,
            check=True,
        ).stdout.strip()
        dirty = subprocess.run(
            ["git", "-C", str(REPO), "status", "--porcelain", "--untracked-files=no"],
            capture_output=True,
            text=True,
            check=True,
        ).stdout.strip()
    except (OSError, subprocess.CalledProcessError):
        return None
    return sha + ("-dirty" if dirty else "")


def default_operator() -> str:
    try:
        return getpass.getuser()
    except Exception:  # noqa: BLE001 - no user name in some containers
        return "unknown"


def now_iso() -> str:
    """Local time with its UTC offset."""
    return datetime.now().astimezone().isoformat(timespec="milliseconds")


def build_meta(
    *,
    rec_id: str,
    source: str,
    video: str,
    device: str | None,
    codec: str,
    width: int,
    height: int,
    mirrored: bool | None,
    fps_requested: float | None,
    timing: TimingReport,
    started_at: str,
    operator: str,
    device_model: str | None = None,
    focal_px: float | None = None,
    focal_px_long_edge: int | None = None,
) -> dict:
    meta = {
        "schema_version": SCHEMA_VERSION,
        "id": rec_id,
        "source": source,
        "video": video,
        "device": device,
        "codec": codec,
        "width": width,
        "height": height,
        "mirrored": mirrored,
        "fps_requested": fps_requested,
        "fps_measured": (
            None if timing.fps_measured is None else round(timing.fps_measured, 3)
        ),
        "frames_total": timing.frames_total,
        "frames_dropped": (
            None if source in DROPS_UNKNOWN_SOURCES else timing.frames_dropped
        ),
        "started_at": started_at,
        "operator": operator,
        "app_version": app_version(),
        "git_commit": git_commit(),
    }
    if device_model:
        meta["device_model"] = device_model
    if focal_px is not None:
        meta["focal_px"] = focal_px
    if focal_px_long_edge is not None:
        meta["focal_px_long_edge"] = focal_px_long_edge
    return meta


def validator() -> Draft202012Validator:
    return Draft202012Validator(
        load_json(CONTRACTS / "recording_meta.schema.json"),
        format_checker=Draft202012Validator.FORMAT_CHECKER,
    )


def meta_errors(meta: dict) -> list[str]:
    return [e.message for e in validator().iter_errors(meta)]


def write_meta(path: Path, meta: dict) -> None:
    errors = meta_errors(meta)
    if errors:
        raise ValueError(f"meta.json does not match its schema: {errors}")
    path.write_text(
        json.dumps(meta, indent=2, ensure_ascii=False) + "\n", encoding="utf-8"
    )


def write_frames_csv(path: Path, t_ns: Sequence[int]) -> None:
    """t_ns are absolute or relative; they are written relative to the first frame."""
    t0 = t_ns[0] if t_ns else 0
    with path.open("w", newline="", encoding="utf-8") as f:
        w = csv.writer(f)
        w.writerow(CSV_HEADER)
        for i, t in enumerate(t_ns):
            w.writerow((i, t - t0))
