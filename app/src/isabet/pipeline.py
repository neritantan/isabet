"""The processing loop. File mode (headless) is implemented here; live mode
plugs into the same steps later (docs/notes/ownership-file-mode.md).

Today the loop is: video file -> FaceLandmarker -> measures -> frames.jsonl,
run.json, landmarks.npy and the annotated video. There is no tip model, event
detector or state machine yet, so tip/p_drop/state are null and events/alerts
are empty in every line.
"""

from __future__ import annotations

import dataclasses
import hashlib
import json
from dataclasses import dataclass
from pathlib import Path
from typing import Protocol

import cv2
import numpy as np

from isabet.contracts import FrameMeasures
from isabet.io.video_file import VideoFileSource, VideoInfo
from isabet.io.video_writer import MjpgWriter, to_h264
from isabet.measures import landmarks as lm
from isabet.measures.frame import frame_measures
from isabet.measures.scale import scale_focal
from isabet.paths import load_json, load_rules
from isabet.perception.draw import annotate
from isabet.perception.face import FaceResult

FRAME_LOG_VERSION = 1
RUN_VERSION = 1


class FaceTracker(Protocol):
    def detect(self, bgr: np.ndarray, t_ms: int) -> FaceResult | None: ...


@dataclass(frozen=True)
class Focal:
    f_px: float | None
    source: str  # "cli" | "meta" | "none"


def meta_path(video: Path) -> Path:
    return video.with_name(video.stem + ".meta.json")


def resolve_focal(cli_f_px: float | None, video: Path, width: int) -> Focal:
    """f in pixels at `width` (the upright full-resolution frame width).

    --focal-px wins (given at that width); else focal_px from <stem>.meta.json,
    scaled from focal_px_width to `width`; else unknown.
    """
    if cli_f_px is not None:
        if not cli_f_px > 0:
            raise ValueError(f"--focal-px must be > 0, got {cli_f_px}")
        return Focal(float(cli_f_px), "cli")
    path = meta_path(video)
    if path.is_file():
        meta = load_json(path)
        f = scale_focal(meta.get("focal_px"), meta.get("focal_px_width") or 0, width)
        if f is not None:
            return Focal(f, "meta")
    return Focal(None, "none")


def frame_line(m: FrameMeasures) -> dict:
    """One frames.jsonl line (shared/contracts/frame_log.schema.json)."""
    return {
        "schema_version": FRAME_LOG_VERSION,
        **dataclasses.asdict(m),
        "tip": None,
        "p_drop": None,
        "events": [],
        "state": None,
        "alerts": [],
    }


def sha256_file(path: Path) -> str:
    h = hashlib.sha256()
    with path.open("rb") as f:
        for chunk in iter(lambda: f.read(1 << 20), b""):
            h.update(chunk)
    return h.hexdigest()


def build_run_json(
    *,
    info: VideoInfo,
    processing: tuple[int, int],
    focal: Focal,
    model: Path,
    model_sha256: str,
    started_at: str,
    app_version: str,
    git_commit: str | None,
    rules_version: str,
    frames_processed: int,
    faces_found: int,
) -> dict:
    """run.json (shared/contracts/run.schema.json)."""
    return {
        "schema_version": RUN_VERSION,
        "app_version": app_version,
        "git_commit": git_commit,
        "rules_version": rules_version,
        "started_at": started_at,
        "model": {"name": model.name, "sha256": model_sha256},
        "video": {
            "path": info.path,
            "width": info.width,
            "height": info.height,
            "fps": info.fps,
            "frames_total": info.frames_total,
            "rotation_applied": info.rotation_applied,
        },
        "processing": {"width": processing[0], "height": processing[1]},
        "f_px": focal.f_px,
        "f_source": focal.source,
        "timestamps": {"source": info.ts_source, "fixes": info.ts_fixes},
        "frames_processed": frames_processed,
        "faces_found": faces_found,
    }


def _half(n: int) -> int:
    return max(2, n // 4 * 2)  # half size, kept even for H.264


def run_file(
    video: Path,
    out_dir: Path,
    *,
    tracker: FaceTracker,
    model: Path,
    focal_px: float | None = None,
    out_video: Path | None = None,
    max_frames: int | None = None,
    log=print,
) -> dict:
    """Processes `video` into `out_dir`; returns the run.json content.

    Writes frames.jsonl, run.json, landmarks.npy ((N, 478, 3) float32,
    NaN without a face) and the annotated video as MJPG .avi and H.264 .mp4
    (`out_video` names the .mp4; default <out_dir>/annotated.mp4).
    """
    from isabet.record.meta import app_version, git_commit, now_iso

    started_at = now_iso()
    out_dir.mkdir(parents=True, exist_ok=True)
    mp4 = out_video or out_dir / "annotated.mp4"
    avi = out_dir / (mp4.stem + ".avi")
    rules = load_rules()
    iris_mm = rules["measures"]["iris_diameter_mm"]

    with VideoFileSource(video) as src:
        info = src.info
        focal = resolve_focal(focal_px, video, info.width)
        log(
            f"video {info.width}x{info.height}, rotation applied "
            f"{info.rotation_applied} deg, fps {info.fps}, f_px {focal.f_px} "
            f"({focal.source})"
        )
        writer = MjpgWriter(
            avi, _half(info.width), _half(info.height), info.fps or 30.0
        )
        scale = writer.size[0] / info.width
        all_points: list[np.ndarray] = []
        processed = faces = 0
        try:
            with (out_dir / "frames.jsonl").open("w", encoding="utf-8") as fl:
                for frame in src.frames():
                    face = tracker.detect(frame.bgr, frame.t_ms)
                    pts = face.points if face else None
                    m = frame_measures(
                        frame.t_ms,
                        frame.idx,
                        pts,
                        face.blendshapes if face else None,
                        face.matrix if face else None,
                        iris_mm=iris_mm,
                        f_px=focal.f_px,
                    )
                    fl.write(json.dumps(frame_line(m)) + "\n")
                    all_points.append(
                        pts.astype(np.float32)
                        if pts is not None
                        else np.full((lm.NUM_LANDMARKS, 3), np.nan, np.float32)
                    )
                    small = cv2.resize(
                        frame.bgr, writer.size, interpolation=cv2.INTER_AREA
                    )
                    writer.write(
                        annotate(
                            small,
                            pts[:, :2] * scale if pts is not None else None,
                            m,
                            f_source=focal.source,
                        )
                    )
                    processed += 1
                    faces += int(m.face)
                    if processed % 300 == 0:
                        log(f"{processed} frames, {faces} with a face")
                    if max_frames is not None and processed >= max_frames:
                        break
        finally:
            writer.close()
    empty = np.zeros((0, lm.NUM_LANDMARKS, 3), np.float32)
    np.save(out_dir / "landmarks.npy", np.stack(all_points) if all_points else empty)
    to_h264(avi, mp4)
    run = build_run_json(
        info=info,
        processing=(info.width, info.height),
        focal=focal,
        model=model,
        model_sha256=sha256_file(model),
        started_at=started_at,
        app_version=app_version(),
        git_commit=git_commit(),
        rules_version=rules["rules_version"],
        frames_processed=processed,
        faces_found=faces,
    )
    (out_dir / "run.json").write_text(
        json.dumps(run, indent=2) + "\n", encoding="utf-8"
    )
    log(f"done: {processed} frames, {faces} with a face -> {out_dir}")
    return run
