"""Live mode: camera -> Session -> window and speaker (docs/plan.md WP4/WP5).

`isabet run --source camera` (make live) lands here. The per-frame step is the
same Session as file mode (docs/notes/live-mode-session.md); this module adds
the camera, the window, the sound and the keys:

    space  DROP event (stands in for the drop model / event rules)
    r      restart the session (the result so far goes to result_<n>.json)
    q      quit

Keys need the window (--show and a display). Ctrl+C also stops cleanly.
Writes frames.jsonl, run.json and result.json like file mode, into --out-dir
or $ISABET_DATA/derived/live_<YYYYmmdd_HHMMSS>/, however the run stops; why it
stopped goes to run.json `stop` and the console (STOP_REASONS). Unless
--no-save-video, the same folder gets raw.mp4 (the camera frames as received,
upright) and annotated.mp4 (the window image), H.264; frame k of each is line k
of frames.jsonl unless the console reports dropped frames.
"""

from __future__ import annotations

import argparse
import json
import signal
import sys
import threading
import time
from collections.abc import Callable, Iterator, Mapping
from contextlib import contextmanager
from dataclasses import dataclass, field
from datetime import datetime
from pathlib import Path
from typing import Protocol

import cv2
import numpy as np

from isabet.contracts import Event, Frame, TipDetector
from isabet.guidance.alerts import Started
from isabet.guidance.rules import load_rules_override
from isabet.io.video_file import VideoInfo
from isabet.io.video_writer import RecordingReport, RecordingWriter
from isabet.io.window import NO_KEY
from isabet.measures import landmarks as lm
from isabet.paths import data_dir, load_rules
from isabet.pipeline import (
    FaceTracker,
    Focal,
    FrameOutput,
    Mirror,
    Session,
    build_run_json,
    sha256_file,
)

KEY_SPACE = 32
DISPLAY_WIDTH = 540  # window width in pixels; the frame is scaled to it
# Front camera of the test phone, measured with a card (docs/feasibility/focal.md).
PHONE_FRONT_F_PX = 1360.7
# run.json stop.reason (shared/contracts/run.schema.json).
STOP_REASONS = ("q_pressed", "camera_ended", "interrupted", "max_frames", "error")
# How long the window shows "camera disconnected" (any key closes it sooner).
DISCONNECT_HOLD_S = 3.0


class LiveCamera(Protocol):
    """io.camera.CameraSource or a fake: open() -> CameraInfo, frames(), close()."""

    def open(self): ...

    def frames(self) -> Iterator[Frame]: ...

    def close(self) -> None: ...


class LiveAudio(Protocol):
    def play(self, alert_id: str) -> None: ...

    def stop(self) -> None: ...


class LiveWindow(Protocol):
    def show(self, img: np.ndarray) -> int: ...

    def close(self) -> None: ...


class SilentAudio:
    """--audio none."""

    def play(self, alert_id: str) -> None:
        pass

    def stop(self) -> None:
        pass


class PrintAudio:
    """--audio log: prints each alert instead of playing it."""

    def __init__(self, log: Callable[[str], None] = print):
        self.log = log

    def play(self, alert_id: str) -> None:
        self.log(f"ALERT {alert_id}")

    def stop(self) -> None:
        pass


@dataclass
class LiveSummary:
    out_dir: Path
    frames: int = 0
    faces: int = 0
    seconds: float = 0.0  # camera time from the first to the last frame
    states: list[str] = field(default_factory=list)  # in the order first reached
    alerts: list[str] = field(default_factory=list)  # every alert that started
    restarts: int = 0
    stop_reason: str = "camera_ended"  # one of STOP_REASONS
    stop_detail: str | None = None  # the error, for stop_reason "error"
    videos: list[RecordingReport] = field(default_factory=list)  # saved videos

    @property
    def fps(self) -> float:
        return (self.frames - 1) / self.seconds if self.seconds > 0 else 0.0


class FpsMeter:
    """Frames per second over the last `window` frames (camera time)."""

    def __init__(self, window: int = 30) -> None:
        self.window = window
        self._t: list[int] = []

    def update(self, t_ms: int) -> float:
        self._t.append(t_ms)
        del self._t[: -self.window]
        span = self._t[-1] - self._t[0]
        return (len(self._t) - 1) * 1000 / span if span > 0 else 0.0


# --- drawing -------------------------------------------------------------------

_GREEN = (0, 255, 0)
_YELLOW = (0, 255, 255)
_MAGENTA = (255, 0, 255)
_ORANGE = (0, 165, 255)
_WHITE = (255, 255, 255)
_BLACK = (0, 0, 0)
_RED = (0, 0, 255)
_FONT = cv2.FONT_HERSHEY_SIMPLEX


def _text(img, text, org, color=_WHITE, scale=0.5) -> None:
    cv2.putText(img, text, org, _FONT, scale, _BLACK, 3, cv2.LINE_AA)
    cv2.putText(img, text, org, _FONT, scale, color, 1, cv2.LINE_AA)


def eye_boxes(points: np.ndarray, pad: float = 0.25) -> list[tuple[float, ...]]:
    """(x1, y1, x2, y2) around each eye's six EAR points, padded by `pad` x width."""
    out = []
    for idx in (lm.RIGHT_EYE_EAR, lm.LEFT_EYE_EAR):
        p = points[list(idx), :2]
        (x1, y1), (x2, y2) = p.min(axis=0), p.max(axis=0)
        d = pad * (x2 - x1)
        out.append((x1 - d, y1 - d, x2 + d, y2 + d))
    return out


def draw_live(
    bgr: np.ndarray,
    out: FrameOutput,
    *,
    fps: float,
    f_source: str,
    width: int = DISPLAY_WIDTH,
    recording: bool = False,
) -> np.ndarray:
    """The window image: the frame scaled to `width`, with eyes, tip and state;
    a red "REC" mark at the top right while `recording`."""
    s = width / bgr.shape[1]
    img = cv2.resize(
        bgr, (width, round(bgr.shape[0] * s)), interpolation=cv2.INTER_AREA
    )

    def pt(x: float, y: float) -> tuple[int, int]:
        return round(x * s), round(y * s)

    if out.points is not None:
        for x1, y1, x2, y2 in eye_boxes(out.points):
            cv2.rectangle(img, pt(x1, y1), pt(x2, y2), _GREEN, 1, cv2.LINE_AA)
    m = out.measures
    for c in (m.eye_l, m.eye_r):
        if c is not None:
            cv2.circle(img, pt(c.x, c.y), 3, _MAGENTA, -1, cv2.LINE_AA)
    if out.tip is not None:
        t = out.tip
        cv2.rectangle(img, pt(t.x1, t.y1), pt(t.x2, t.y2), _ORANGE, 2, cv2.LINE_AA)
        _text(img, f"tip {t.score:.2f}", pt(t.x1, t.y1 - 6 / s), _ORANGE, 0.45)

    dist = "-" if m.dist_mm is None else f"{m.dist_mm:.0f} mm"
    lines = [
        (f"{out.step.state.value}", _YELLOW),
        (f"{fps:4.1f} fps  f_px {f_source}  dist {dist}", _WHITE),
    ]
    lines += [(c, _ORANGE) for c in out.step.conditions]
    if out.started is not None:
        lines.append((f"> {out.started.id}", _MAGENTA))
    y = 22
    for text, color in lines:
        _text(img, text, (8, y), color, 0.55 if y == 22 else 0.5)
        y += 20
    _text(img, "space: drop  r: restart  q: quit", (8, img.shape[0] - 10), _WHITE, 0.45)
    if recording:
        x = img.shape[1] - 62
        cv2.circle(img, (x, 17), 7, _RED, -1, cv2.LINE_AA)
        _text(img, "REC", (x + 12, 23), _RED, 0.55)
    return img


def draw_disconnected(img: np.ndarray | None) -> np.ndarray:
    """The last window image (or a black one) with a "camera disconnected" banner."""
    if img is None:
        img = np.zeros((round(DISPLAY_WIDTH * 16 / 9), DISPLAY_WIDTH, 3), np.uint8)
    img = img.copy()
    h, w = img.shape[:2]
    y = h // 2
    cv2.rectangle(img, (0, y - 40), (w, y + 40), _BLACK, -1)
    _text(img, "camera disconnected", (16, y + 10), _ORANGE, 0.9)
    _text(img, "files are written; any key closes", (16, y + 32), _WHITE, 0.45)
    return img


# --- the loop ------------------------------------------------------------------


def play_started(audio: LiveAudio, started: Started) -> None:
    """Starts an alert sound; an interrupting one stops the playing sound first."""
    if started.interrupted:
        audio.stop()
    audio.play(started.id)


def default_out_dir(now: datetime | None = None) -> Path:
    stamp = (now or datetime.now()).strftime("%Y%m%d_%H%M%S")
    return data_dir() / "derived" / f"live_{stamp}"


SHUTTING_DOWN = "shutting down, please wait..."
NOT_FINALISED = "not finalised: the run stopped before the video was closed"


@contextmanager
def _ignore_sigint(log: Callable[[str], None]) -> Iterator[None]:
    """While the files are written, Ctrl+C prints SHUTTING_DOWN instead of
    stopping (a second Ctrl+C used to lose run.json). SIGTERM or kill still
    stop at once. Signal handlers can only be set from the main thread."""
    if threading.current_thread() is not threading.main_thread():
        yield
        return
    previous = signal.signal(signal.SIGINT, lambda *_: log(SHUTTING_DOWN))
    try:
        yield
    finally:
        signal.signal(signal.SIGINT, previous)


def _write_json(path: Path, data: Mapping) -> None:
    path.write_text(json.dumps(data, indent=2) + "\n", encoding="utf-8")


def run_live(
    camera: LiveCamera,
    out_dir: Path,
    *,
    tracker: FaceTracker,
    model: Path,
    focal: Focal,
    device: str,
    tip_detector: TipDetector | None = None,
    models: Mapping[str, str] | None = None,
    audio: LiveAudio | None = None,
    window: LiveWindow | None = None,
    second_drug_enabled: bool = False,
    rotation_applied: int = 0,
    max_frames: int | None = None,
    disconnect_hold_s: float = DISCONNECT_HOLD_S,
    save_video: bool = True,
    recorder: Callable[..., RecordingWriter] = RecordingWriter,
    rules: Mapping | None = None,
    rules_override: Mapping | None = None,
    log: Callable[[str], None] = print,
) -> LiveSummary:
    """Runs until q, Ctrl+C, the camera stops, an error or `max_frames`.

    The files are written whatever stopped it, with the reason in run.json
    `stop` (summary.stop_reason). Shutdown ignores Ctrl+C (_ignore_sigint)
    and writes run.json and result.json before closing the videos, whose
    entries say NOT_FINALISED until they are closed and run.json is written
    again: a hard stop (kill) while a video is finishing keeps the results,
    and run.json tells that video may be incomplete. When the camera stream ends the window shows
    "camera disconnected" for `disconnect_hold_s` (or until a key). With
    `save_video`, raw.mp4 and annotated.mp4 are written by `recorder` on
    background threads (io.video_writer.RecordingWriter). An error
    while running is caught and reported, not raised: what ran is kept.
    Camera frames are taken as not mirrored (mirror_source "camera"); their
    times come from the capture clock (timestamps.source "camera").
    """
    from isabet.record.meta import app_version, git_commit, now_iso

    audio = audio or SilentAudio()
    rules = rules if rules is not None else load_rules()
    out_dir.mkdir(parents=True, exist_ok=True)
    started_at = now_iso()
    info = camera.open()
    mirror = Mirror(False, "camera")
    log(
        f"camera {device}: {info.width}x{info.height}, format {info.fourcc}, "
        f"driver {info.fps_reported:g} fps; f_px {focal.f_px} ({focal.source}); "
        f"tip model {(models or {}).get('tip_detector', 'none')} -> {out_dir}"
    )

    def new_session() -> Session:
        return Session(
            tracker=tracker,
            f_px=focal.f_px,
            mirrored=mirror.mirrored,
            tip_detector=tip_detector,
            second_drug_enabled=second_drug_enabled,
            rules=rules,
        )

    def result_of(session: Session) -> dict:
        return session.result(
            started_at=started_at,
            app_version=app_version(),
            git_commit=git_commit(),
            models=models or {},
        )

    def _run_json() -> dict:
        return build_run_json(
            info=VideoInfo(
                path=device,
                width=info.width,
                height=info.height,
                fps=info.fps_reported or None,
                rotation_applied=rotation_applied,
                mirrored=mirror.mirrored,
                ts_source="camera",
                frames_total=summary.frames,
                ts_fixes=fixes,
            ),
            processing=(info.width, info.height),
            focal=focal,
            mirror=mirror,
            model=model,
            model_sha256=sha256_file(model),
            started_at=started_at,
            app_version=app_version(),
            git_commit=git_commit(),
            rules_version=rules["rules_version"],
            frames_processed=summary.frames,
            faces_found=summary.faces,
            rules_override=rules_override,
        )

    summary = LiveSummary(out_dir)
    writers: list[RecordingWriter] = []
    raw_w = ann_w = None
    session = new_session()
    meter = FpsMeter()
    drop_pending = False
    first_t = last_t = None
    fixes = 0
    last_img = None
    try:
        with (out_dir / "frames.jsonl").open("w", encoding="utf-8") as fl:
            if save_video:  # in the try: a writer that cannot start is an error
                rec_fps = info.fps_reported or 30.0
                ann_h = round(info.height * DISPLAY_WIDTH / info.width)
                raw_w = recorder(out_dir / "raw", info.width, info.height, rec_fps)
                writers.append(raw_w)
                ann_w = recorder(out_dir / "annotated", DISPLAY_WIDTH, ann_h, rec_fps)
                writers.append(ann_w)
            for frame in camera.frames():
                t = frame.t_ms
                if last_t is not None and t <= last_t:
                    t, fixes = last_t + 1, fixes + 1  # FaceLandmarker needs t up
                    frame = Frame(frame.idx, t, frame.bgr)
                first_t = t if first_t is None else first_t
                last_t = t
                extra = [Event("DROP", t)] if drop_pending else []
                drop_pending = False
                out = session.process(frame, extra)
                if out.started is not None:
                    play_started(audio, out.started)
                    summary.alerts.append(out.started.id)
                fl.write(json.dumps(out.line()) + "\n")
                if raw_w is not None:
                    raw_w.write(frame.bgr)  # after its line: frame k = line k
                summary.frames += 1
                summary.faces += int(out.measures.face)
                state = out.step.state.value
                if state not in summary.states:
                    summary.states.append(state)
                    log(f"t {t} ms: {state}")
                fps = meter.update(t)
                if window is not None or ann_w is not None:
                    last_img = draw_live(
                        frame.bgr,
                        out,
                        fps=fps,
                        f_source=focal.source,
                        recording=save_video,
                    )
                    if ann_w is not None:
                        ann_w.write(last_img)
                if window is not None:
                    key = window.show(last_img)
                    if key == ord("q"):
                        summary.stop_reason = "q_pressed"
                        break
                    if key == KEY_SPACE:
                        drop_pending = True
                        log(f"t {t} ms: DROP (key)")
                    elif key == ord("r"):
                        summary.restarts += 1
                        _write_json(
                            out_dir / f"result_{summary.restarts}.json",
                            result_of(session),
                        )
                        audio.stop()
                        session = new_session()
                        log(f"t {t} ms: session restarted")
                if max_frames is not None and summary.frames >= max_frames:
                    summary.stop_reason = "max_frames"
                    break
    except KeyboardInterrupt:
        summary.stop_reason = "interrupted"
    except Exception as exc:  # noqa: BLE001 - any error: keep what ran, report it
        summary.stop_reason = "error"
        summary.stop_detail = f"{type(exc).__name__}: {exc}"
    finally:
        with _ignore_sigint(log):
            camera.close()
            audio.stop()
            if first_t is not None:
                summary.seconds = (last_t - first_t) / 1000
            _finish(
                out_dir, summary, writers, window, last_img, disconnect_hold_s,
                run_json=_run_json,
                result_json=lambda: result_of(session),
                log=log,
            )  # fmt: skip
    return summary


def _finish(
    out_dir: Path,
    summary: LiveSummary,
    writers: list[RecordingWriter],
    window: LiveWindow | None,
    last_img: np.ndarray | None,
    disconnect_hold_s: float,
    *,
    run_json: Callable[[], dict],
    result_json: Callable[[], dict],
    log: Callable[[str], None],
) -> None:
    """Shutdown: results first (frames.jsonl is already closed), then the
    videos, then run.json again with their final entries."""
    log(
        f"stopped: {summary.stop_reason}"
        + (f" ({summary.stop_detail})" if summary.stop_detail else "")
    )
    run = run_json()
    run["stop"] = {"reason": summary.stop_reason, "detail": summary.stop_detail}
    if writers:
        run["videos"] = [
            RecordingReport(
                w.path, w.codec, w.frames, w.dropped, w.frames / w.fps, 0,
                NOT_FINALISED,
            ).entry()
            for w in writers
        ]  # fmt: skip
    _write_json(out_dir / "run.json", run)
    _write_json(out_dir / "result.json", result_json())
    if writers:
        _close_writers(writers, summary, log)
        run["videos"] = [v.entry() for v in summary.videos]
        _write_json(out_dir / "run.json", run)
    if window is not None:
        if summary.stop_reason == "camera_ended":
            _hold(window, draw_disconnected(last_img), disconnect_hold_s)
        window.close()
    log(
        f"done: {summary.frames} frames in {summary.seconds:.1f} s "
        f"({summary.fps:.1f} fps), {summary.faces} with a face; "
        f"states {' -> '.join(summary.states)} -> {out_dir}"
    )


def _close_writers(
    writers: list[RecordingWriter], summary: LiveSummary, log: Callable[[str], None]
) -> None:
    """Finishes every video (each close is bounded); a failure is reported, and
    one writer failing does not keep the others from finishing."""
    for w in writers:
        try:
            report = w.close()
        except Exception as exc:  # noqa: BLE001 - finish the others, report it
            report = RecordingReport(
                w.path, w.codec, w.frames, w.dropped, w.frames / w.fps, 0,
                f"{type(exc).__name__}: {exc}",
            )  # fmt: skip
        summary.videos.append(report)
        log(f"saved {report.line()}")
        if report.error:
            log(f"WARNING: {report.path.name} may be incomplete: {report.error}")


def _hold(window: LiveWindow, img: np.ndarray, seconds: float) -> None:
    """Shows `img` for `seconds` (at least once) or until a key is pressed."""
    end = time.monotonic() + seconds
    while window.show(img) == NO_KEY and time.monotonic() < end:
        time.sleep(0.05)


# --- `isabet run --source camera` ----------------------------------------------


def _tip_model(spec: str | None):
    """(detector, name) for --tip-model in live mode; default fake-marker."""
    from isabet.infer.fake_marker import FakeMarker, MarkerSettings

    kind, _, arg = (spec or "fake-marker").partition(":")
    if kind != "fake-marker":
        raise ValueError(f"--tip-model {kind} is not available in live mode")
    settings = MarkerSettings.from_file(Path(arg)) if arg else None
    return FakeMarker(settings), "fake-marker"


def cmd_live(args: argparse.Namespace) -> int:
    """isabet run --source camera: the CLI hook (cli.cmd_run calls this)."""
    from isabet.io.camera import DEFAULT_DEVICE, CameraSettings, CameraSource
    from isabet.io.window import Window, has_display
    from isabet.perception.face import FaceLandmarkerVideo, default_model_path

    if args.video:
        print("isabet run --source camera takes no --video", file=sys.stderr)
        return 2
    if args.mirrored:
        print(
            "isabet run --source camera: camera frames are not mirrored",
            file=sys.stderr,
        )
        return 2
    try:
        tip, tip_name = _tip_model(args.tip_model)
    except (OSError, ValueError, TypeError) as exc:
        print(f"isabet run: {exc}", file=sys.stderr)
        return 2
    try:
        rules, rules_override = load_rules_override(args.rules_override)
    except (OSError, ValueError, TypeError) as exc:
        print(f"isabet run: --rules-override: {exc}", file=sys.stderr)
        return 2
    if args.focal_px is not None:
        focal = Focal(args.focal_px, "cli")
    elif args.assume_focal_px is not None:
        focal = Focal(args.assume_focal_px, "assumed")
    else:
        focal = Focal(PHONE_FRONT_F_PX, "cli")  # measured; see the constant

    window = None
    if args.show:
        if has_display():
            window = Window("isabet live")
        else:
            print("no display: running without a window (stop with Ctrl+C)")
    if args.audio == "speaker":
        from isabet.io.audio import SpeakerAudio

        audio = SpeakerAudio()
    elif args.audio == "log":
        audio = PrintAudio()
    else:
        audio = SilentAudio()

    # scrcpy normal mode: 1080x1920 at 30 fps, already upright (tools/phone_cam.sh).
    settings = CameraSettings(device=DEFAULT_DEVICE, width=1080, height=1920, fps=30.0)
    out_dir = Path(args.out_dir) if args.out_dir else default_out_dir()
    model = default_model_path()
    with FaceLandmarkerVideo(model) as tracker:
        summary = run_live(
            CameraSource(settings),
            out_dir,
            tracker=tracker,
            model=model,
            focal=focal,
            device=settings.device,
            tip_detector=tip,
            models={"tip_detector": tip_name},
            audio=audio,
            window=window,
            second_drug_enabled=args.second_drug,
            save_video=args.save_video,
            rules=rules,
            rules_override=rules_override,
        )
    return 1 if summary.stop_reason == "error" else 0
