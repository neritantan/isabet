"""Camera recording: a reader thread and a writer thread with a queue between them.

The reader only grabs frames and timestamps them; JPEG encoding and disk writes
happen in the writer thread, so a slow disk fills the queue instead of making
the reader miss frames from the camera.
"""

from __future__ import annotations

import csv
import os
import queue
import threading
import time
from collections.abc import Callable
from dataclasses import dataclass
from pathlib import Path
from typing import Protocol

import cv2
import numpy as np

from isabet.io.camera import CameraInfo
from isabet.paths import load_rules
from isabet.record import meta as meta_mod
from isabet.record.ids import output_dir
from isabet.record.timing import TimingReport, analyze, format_report

JPEG_QUALITY = 95
PREVIEW_WIDTH = 960
KEY_SPACE = 32


class TimedSource(Protocol):
    def read(self) -> tuple[np.ndarray, int] | None: ...


@dataclass(frozen=True)
class RecordingPaths:
    video: Path
    frames_csv: Path
    meta: Path

    @classmethod
    def for_id(
        cls, rec_id: str, out_dir: Path, video_ext: str = ".avi"
    ) -> RecordingPaths:
        return cls(
            video=out_dir / f"{rec_id}{video_ext}",
            frames_csv=out_dir / f"{rec_id}.frames.csv",
            meta=out_dir / f"{rec_id}.meta.json",
        )

    def existing(self) -> list[Path]:
        return [p for p in (self.video, self.frames_csv, self.meta) if p.exists()]


_STOP = object()


class Recorder:
    """Takes timestamped frames with push(); writes the AVI and frames.csv in a thread.

    push() and finish() may be called from different threads; a frame pushed
    after finish() is ignored.
    """

    def __init__(
        self,
        paths: RecordingPaths,
        size: tuple[int, int],
        fps_nominal: float,
        queue_frames: int,
    ) -> None:
        self.paths = paths
        self.size = size  # (width, height)
        self.fps_nominal = (
            fps_nominal  # AVI header only; frames.csv holds the real times
        )
        self._queue: queue.Queue = queue.Queue(maxsize=queue_frames)
        self._lock = threading.Lock()
        self._t_ns: list[int] = []
        self._finished = False
        self._error: BaseException | None = None
        self._thread = threading.Thread(
            target=self._write_loop, name="writer", daemon=True
        )
        self.max_queue = 0

    def start(self) -> None:
        self._thread.start()

    @property
    def frames(self) -> int:
        return len(self._t_ns)

    def push(self, bgr: np.ndarray, t_ns: int) -> None:
        with self._lock:
            if self._finished:
                return
            if self._error is not None:
                raise RuntimeError("writer failed") from self._error
            t0 = self._t_ns[0] if self._t_ns else t_ns
            idx = len(self._t_ns)
            self._t_ns.append(t_ns)
            # Blocks when the queue is full; the camera then drops frames, which
            # show up as gaps in the timestamps and are counted.
            self._queue.put((idx, t_ns - t0, bgr))
            self.max_queue = max(self.max_queue, self._queue.qsize())

    def finish(self) -> list[int]:
        """Flush the queue, close the files; returns the absolute capture times."""
        with self._lock:
            self._finished = True
            self._queue.put(_STOP)
        self._thread.join()
        if self._error is not None:
            raise RuntimeError("writer failed") from self._error
        return list(self._t_ns)

    def _write_loop(self) -> None:
        writer = None
        try:
            writer = cv2.VideoWriter(
                str(self.paths.video),
                cv2.VideoWriter_fourcc(*"MJPG"),
                self.fps_nominal,
                self.size,
            )
            if not writer.isOpened():
                raise RuntimeError(f"cannot open video writer for {self.paths.video}")
            writer.set(cv2.VIDEOWRITER_PROP_QUALITY, JPEG_QUALITY)
            with self.paths.frames_csv.open("w", newline="", encoding="utf-8") as f:
                rows = csv.writer(f)
                rows.writerow(meta_mod.CSV_HEADER)
                while (item := self._queue.get()) is not _STOP:
                    idx, t_rel, bgr = item
                    if (bgr.shape[1], bgr.shape[0]) != self.size:
                        raise RuntimeError(
                            f"frame {idx} is {bgr.shape[1]}x{bgr.shape[0]}, expected "
                            f"{self.size[0]}x{self.size[1]}"
                        )
                    writer.write(bgr)
                    rows.writerow((idx, t_rel))
        except BaseException as exc:  # noqa: BLE001 - reported by push()/finish()
            self._error = exc
            # Keep draining so push() never blocks on a dead writer.
            while self._queue.get() is not _STOP:
                pass
        finally:
            if writer is not None:
                writer.release()


@dataclass
class RecordOptions:
    rec_id: str
    device: str
    width: int
    height: int
    fps: float
    duration_s: float | None
    preview: bool
    operator: str
    focal_px: float | None
    focal_px_long_edge: int | None
    queue_frames: int
    rotate: int = 0  # clockwise degrees, applied by the camera source


def has_display() -> bool:
    return bool(os.environ.get("DISPLAY") or os.environ.get("WAYLAND_DISPLAY"))


def finalize(
    rec_id: str,
    paths: RecordingPaths,
    t_ns: list[int],
    *,
    source: str,
    device: str | None,
    codec: str,
    size: tuple[int, int],
    mirrored: bool | None,
    fps_requested: float | None,
    started_at: str,
    operator: str,
    focal_px: float | None,
    focal_px_long_edge: int | None,
    device_model: str | None = None,
) -> TimingReport:
    gap_factor = load_rules()["camera"]["drop_gap_factor"]
    timing = analyze(t_ns, gap_factor)
    meta = meta_mod.build_meta(
        rec_id=rec_id,
        source=source,
        video=paths.video.name,
        device=device,
        device_model=device_model,
        codec=codec,
        width=size[0],
        height=size[1],
        mirrored=mirrored,
        fps_requested=fps_requested,
        timing=timing,
        started_at=started_at,
        operator=operator,
        focal_px=focal_px,
        focal_px_long_edge=focal_px_long_edge,
    )
    meta_mod.write_meta(paths.meta, meta)
    return timing


def camera_report(info: CameraInfo, opts: RecordOptions) -> str:
    """What the camera agreed to, the pixel format in use and the rotation."""
    lines = [
        (
            f"camera {opts.device}: driver reports {info.device_width}x"
            f"{info.device_height} {info.fps_reported:g} fps (requested {opts.width}x"
            f"{opts.height} {info.fourcc_requested} {opts.fps:g} fps)"
        ),
    ]
    if info.fourcc_fallback:
        lines.append(
            f"format used: {info.fourcc or 'unknown'} "
            f"({info.fourcc_requested} not offered; the device's native format)"
        )
    else:
        lines.append(f"format used: {info.fourcc}")
    if info.rotate:
        lines.append(
            f"frames rotated {info.rotate} deg clockwise -> {info.width}x{info.height}"
        )
    return "\n".join(lines)


def record_camera(opts: RecordOptions, source_factory: Callable[[], object]) -> int:
    """Interactive (preview) or headless camera recording. Returns an exit code."""
    out = output_dir(opts.rec_id)
    paths = RecordingPaths.for_id(opts.rec_id, out)
    if existing := paths.existing():
        print(f"refusing to overwrite: {', '.join(map(str, existing))}")
        return 1
    out.mkdir(parents=True, exist_ok=True)

    cam = source_factory()
    info = cam.open()
    print(camera_report(info, opts))

    recorder: Recorder | None = None
    started_at = ""
    rec_start = 0.0
    latest: list = [None]
    stop = threading.Event()
    reader_error: list[BaseException] = []
    rec_lock = threading.Lock()

    def start_recording() -> None:
        nonlocal recorder, started_at, rec_start
        r = Recorder(
            paths,
            (info.width, info.height),
            info.fps_reported or opts.fps,
            opts.queue_frames,
        )
        r.start()
        with rec_lock:
            recorder = r
            started_at = ""
            rec_start = time.monotonic()
        print(f"recording {opts.rec_id} -> {out}")

    def read_loop() -> None:
        nonlocal started_at
        try:
            while not stop.is_set():
                got = cam.read()
                if got is None:
                    print("camera stopped delivering frames")
                    break
                bgr, t_ns = got
                latest[0] = bgr
                with rec_lock:
                    r = recorder
                    if r is not None and not started_at:
                        started_at = meta_mod.now_iso()
                if r is not None:
                    r.push(bgr, t_ns)
        except BaseException as exc:  # noqa: BLE001 - re-raised in the main thread
            reader_error.append(exc)
        finally:
            stop.set()

    reader = threading.Thread(target=read_loop, name="reader", daemon=True)
    reader.start()

    window = "isabet record"
    try:
        if not opts.preview:
            start_recording()
        while not stop.is_set():
            if (
                recorder is not None
                and opts.duration_s
                and time.monotonic() - rec_start >= opts.duration_s
            ):
                break
            if not opts.preview:
                stop.wait(0.1)
                continue
            key = _show_preview(window, latest[0], recorder)
            if key == ord("q"):
                break
            if key == KEY_SPACE:
                if recorder is None:
                    start_recording()
                else:
                    break  # one recording per ID: space stops and finishes
    except KeyboardInterrupt:
        print("interrupted")
    finally:
        stop.set()
        reader.join(timeout=5)
        cam.close()
        if opts.preview:
            cv2.destroyAllWindows()

    if recorder is None:
        print("nothing recorded")
        return 0 if not reader_error else 1
    t_ns = recorder.finish()
    if not t_ns:
        print("no frames recorded")
        for p in paths.existing():
            p.unlink()
        return 1
    timing = finalize(
        opts.rec_id,
        paths,
        t_ns,
        source="camera",
        device=opts.device,
        codec="MJPG",
        size=(info.width, info.height),
        mirrored=False,  # OpenCV frames are never mirrored
        fps_requested=opts.fps,
        started_at=started_at or meta_mod.now_iso(),
        operator=opts.operator,
        focal_px=opts.focal_px,
        focal_px_long_edge=opts.focal_px_long_edge,
    )
    print(format_report(timing, opts.fps))
    print(f"writer queue peak: {recorder.max_queue}/{opts.queue_frames} frames")
    print(f"files: {paths.video}, {paths.frames_csv}, {paths.meta}")
    if reader_error:
        print(f"reader error: {reader_error[0]!r}")
        return 1
    return 0


def _show_preview(window: str, frame, recorder: Recorder | None) -> int:
    if frame is not None:
        h, w = frame.shape[:2]
        scale = PREVIEW_WIDTH / w if w > PREVIEW_WIDTH else 1.0
        view = (
            cv2.resize(frame, (int(w * scale), int(h * scale)))
            if scale != 1.0
            else frame.copy()
        )
        if recorder is None:
            text, color = "READY  space: record  q: quit", (0, 255, 0)
        else:
            text, color = f"REC {recorder.frames}  space: stop  q: quit", (0, 0, 255)
        cv2.putText(view, text, (10, 30), cv2.FONT_HERSHEY_SIMPLEX, 0.8, color, 2)
        cv2.imshow(window, view)
    return cv2.waitKey(15) & 0xFF
