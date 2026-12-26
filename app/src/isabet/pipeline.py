"""The processing loop (docs/plan.md WP4-WP6).

Per frame, `Session.process(frame)`: FaceLandmarker -> measures -> tip model
and drop classifier (or none) -> event detector -> state machine -> alert
manager. It returns a FrameOutput: the frames.jsonl line, the landmarks and
the alert sound that starts on this frame, if any. Playing it is the caller's
job (AudioSink), so file mode (`run_file`, here) and live mode (P1, camera,
docs/notes/ownership-file-mode.md) share the same per-frame step.

File mode writes frames.jsonl, run.json, result.json, landmarks.npy and the
annotated video.
"""

from __future__ import annotations

import dataclasses
import hashlib
import json
from collections.abc import Callable, Mapping, Sequence
from dataclasses import dataclass
from pathlib import Path
from typing import Protocol

import cv2
import numpy as np

from isabet.contracts import (
    AudioSink,
    Box,
    DropClassifier,
    Event,
    EventDetector,
    Frame,
    FrameMeasures,
    TipDetector,
)
from isabet.guidance.alerts import AlertManager, Started
from isabet.guidance.rules import GuidanceRules
from isabet.guidance.state import GuidanceMachine, Step
from isabet.infer.two_stage import save_timing
from isabet.io.video_file import VideoFileSource, VideoInfo
from isabet.io.video_writer import MjpgWriter, to_h264
from isabet.measures import landmarks as lm
from isabet.measures.frame import frame_measures
from isabet.measures.scale import scale_focal
from isabet.paths import SHARED, load_alerts, load_json, load_rules
from isabet.perception.draw import annotate, draw_guidance
from isabet.perception.face import FaceResult

FRAME_LOG_VERSION = 1
RUN_VERSION = 1
RESULT_VERSION = 1


class FaceTracker(Protocol):
    def detect(self, bgr: np.ndarray, t_ms: int) -> FaceResult | None: ...


@dataclass(frozen=True)
class Focal:
    f_px: float | None
    source: str  # "meta" | "cli" | "assumed" | "none"


@dataclass(frozen=True)
class Mirror:
    mirrored: bool | None
    source: str  # "cli" | "meta" | "unknown"


def meta_path(video: Path) -> Path:
    return video.with_name(video.stem + ".meta.json")


def _meta(video: Path) -> dict:
    path = meta_path(video)
    return load_json(path) if path.is_file() else {}


def resolve_focal(
    cli_f_px: float | None,
    video: Path,
    width: int,
    height: int,
    *,
    assumed_f_px: float | None = None,
) -> Focal:
    """f in pixels for the corrected full-resolution frame `width` x `height`.

    --focal-px (a real measurement, "cli") or --assume-focal-px ("assumed"),
    both given for that frame; else focal_px from <stem>.meta.json scaled as
    focal_px x max(width, height) / focal_px_long_edge ("meta"): f does not
    change with rotation, so a portrait and a landscape frame of the same
    camera mode get the same f; else unknown ("none").
    """
    if cli_f_px is not None and assumed_f_px is not None:
        raise ValueError("give --focal-px or --assume-focal-px, not both")
    for value, source, flag in (
        (cli_f_px, "cli", "--focal-px"),
        (assumed_f_px, "assumed", "--assume-focal-px"),
    ):
        if value is not None:
            if not value > 0:
                raise ValueError(f"{flag} must be > 0, got {value}")
            return Focal(float(value), source)
    meta = _meta(video)
    f = scale_focal(
        meta.get("focal_px"), meta.get("focal_px_long_edge") or 0, max(width, height)
    )
    return Focal(f, "meta") if f is not None else Focal(None, "none")


def resolve_mirror(cli_mirrored: bool | None, video: Path) -> Mirror:
    """--mirrored wins; else a boolean `mirrored` in <stem>.meta.json; else unknown."""
    if cli_mirrored is not None:
        return Mirror(bool(cli_mirrored), "cli")
    value = _meta(video).get("mirrored")
    if isinstance(value, bool):
        return Mirror(value, "meta")
    return Mirror(None, "unknown")


def frame_line(
    m: FrameMeasures,
    *,
    tip: Box | None = None,
    p_drop: float | None = None,
    events: Sequence[Event] = (),
    state: str | None = None,
    alerts: Sequence[str] = (),
) -> dict:
    """One frames.jsonl line (shared/contracts/frame_log.schema.json).

    `alerts`: the alert sounds that start on this frame (at most one).
    """
    return {
        "schema_version": FRAME_LOG_VERSION,
        **dataclasses.asdict(m),
        "tip": None
        if tip is None
        else {
            "x": (tip.x1 + tip.x2) / 2,
            "y": (tip.y1 + tip.y2) / 2,
            "score": tip.score,
        },
        "p_drop": p_drop,
        "events": [dataclasses.asdict(e) for e in events],
        "state": state,
        "alerts": list(alerts),
    }


@dataclass(frozen=True)
class FrameOutput:
    """Everything one frame produced."""

    measures: FrameMeasures
    points: np.ndarray | None  # (478, 3) landmark pixels of the corrected frame
    tip: Box | None
    p_drop: float | None
    events: tuple[Event, ...]
    step: Step  # state, conditions and cues of the state machine
    started: Started | None  # alert sound that starts on this frame

    def line(self) -> dict:
        """The frames.jsonl line of this frame."""
        return frame_line(
            self.measures,
            tip=self.tip,
            p_drop=self.p_drop,
            events=self.events,
            state=self.step.state.value,
            alerts=[self.started.id] if self.started else [],
        )


class Session:
    """One drop session: the per-frame step shared by file and live mode.

    Frames must come in time order, from one source (FaceLandmarker VIDEO
    mode). `mirrored` as run.json video.mirrored: None makes the result eye
    "unknown". Without an event detector `tip_contact` is unknown (null).
    """

    def __init__(
        self,
        *,
        tracker: FaceTracker,
        f_px: float | None,
        mirrored: bool | None,
        tip_detector: TipDetector | None = None,
        drop_classifier: DropClassifier | None = None,
        event_detector: EventDetector | None = None,
        second_drug_enabled: bool = False,
        rules: Mapping | None = None,
        alerts: Sequence[Mapping] | None = None,
        audio_folder: Path | None = None,
    ):
        self.rules = rules if rules is not None else load_rules()
        alerts = alerts if alerts is not None else load_alerts()
        folder = audio_folder or SHARED / "audio" / self.rules["language"]
        self.tracker = tracker
        self.f_px = f_px
        self.iris_mm = self.rules["measures"]["iris_diameter_mm"]
        self.tip_detector = tip_detector
        self.drop_classifier = drop_classifier
        self.event_detector = event_detector
        self.machine = GuidanceMachine(
            GuidanceRules.from_rules(self.rules),
            second_drug_enabled=second_drug_enabled,
            mirrored=mirrored,
            events_available=event_detector is not None,
        )
        self.alerts = AlertManager.from_files(alerts, self.rules, folder)

    def process(self, frame: Frame, extra_events: Sequence[Event] = ()) -> FrameOutput:
        """One frame. `extra_events` are added to the event detector's (e.g. a
        key press standing in for DROP in live mode before the real model)."""
        face = self.tracker.detect(frame.bgr, frame.t_ms)
        pts = face.points if face else None
        m = frame_measures(
            frame.t_ms,
            frame.idx,
            pts,
            face.blendshapes if face else None,
            face.matrix if face else None,
            iris_mm=self.iris_mm,
            f_px=self.f_px,
            bgr=frame.bgr,
        )
        tip = None
        if self.tip_detector is not None:
            if getattr(self.tip_detector, "needs_face", False):
                # e.g. fake-marker: searches near the face; its size check uses
                # the calibrated scale (None before calibration), not the
                # frame's iris scale, which grows as the head tilts back.
                found = self.tip_detector.detect(
                    frame, face=pts, mm_per_px=self.machine.calibrated_mm_per_px(m)
                )
            else:
                found = self.tip_detector.detect(frame)
            boxes = [b for b in found if b.cls == "tip"]
            tip = max(boxes, key=lambda b: b.score) if boxes else None
        p_drop = None
        if self.drop_classifier is not None and tip is not None:
            p_drop = self.drop_classifier.p_drop(frame, tip)
        events = list(
            self.event_detector.update(m, tip, p_drop) if self.event_detector else ()
        )
        events += extra_events
        step = self.machine.step(m, tip, p_drop, events)
        started = self.alerts.update(step.t_ms, step.conditions, step.cues)
        return FrameOutput(m, pts, tip, p_drop, tuple(events), step, started)

    def result(
        self,
        *,
        started_at: str,
        app_version: str,
        git_commit: str | None,
        models: Mapping[str, str],
    ) -> dict:
        """result.json (shared/contracts/session_result.schema.json)."""
        out = {
            "schema_version": RESULT_VERSION,
            "started_at": started_at,
            **self.machine.result().fields(),
            "app_version": app_version,
            "rules_version": self.rules["rules_version"],
            "models": dict(models),
        }
        if git_commit and not git_commit.endswith("-dirty"):
            out["git_commit"] = git_commit  # the schema has no -dirty form
        return out


KEY_DROP = (ord("d"), 32)  # d or space in the replay window: a DROP, as live


def events_from_frames_log(path: Path) -> dict[int, list[Event]]:
    """{line index: events} from a run's frames.jsonl, for a replay of that
    run's raw.mp4: frame k of raw.mp4 is line k of frames.jsonl (live mode;
    not after dropped frames). Lines without events are left out."""
    out: dict[int, list[Event]] = {}
    with Path(path).open(encoding="utf-8") as f:
        for k, text in enumerate(f):
            if not text.strip():
                continue
            events = json.loads(text).get("events") or []
            if events:
                out[k] = [Event(e["kind"], int(e["t_ms"]), e.get("p")) for e in events]
    return out


class NowSpeaking:
    """Which alert sound is playing at a frame time: the last one started, for
    the length of its file (the alert manager's timing); a later one replaces
    it."""

    def __init__(self, durations_ms: Mapping[str, int], texts: Mapping[str, str]):
        self.durations_ms = dict(durations_ms)
        self.texts = dict(texts)
        self.id: str | None = None
        self.until_ms = 0

    def update(self, t_ms: int, started: Started | None) -> str | None:
        """The text being spoken at t_ms, or None."""
        if started is not None:
            self.id = started.id
            self.until_ms = started.t_ms + self.durations_ms.get(started.id, 0)
        if self.id is None or t_ms >= self.until_ms:
            return None
        return self.texts.get(self.id, self.id)


class Pacer:
    """Holds frames back to their own times, for a replay heard and watched
    at the speed it was recorded. `clock` and `sleep` in seconds."""

    def __init__(self, clock=None, sleep=None):
        import time

        self.clock = clock or time.monotonic
        self.sleep = sleep or time.sleep
        self.start: tuple[float, int] | None = None

    def wait(self, t_ms: int) -> None:
        if self.start is None:
            self.start = (self.clock(), t_ms)
            return
        due = self.start[0] + (t_ms - self.start[1]) / 1000
        ahead = due - self.clock()
        if ahead > 0:
            self.sleep(ahead)


class LogAudio:
    """AudioSink for --audio log: prints the alert instead of playing it."""

    def __init__(self, log: Callable[[str], None] = print):
        self.log = log

    def play(self, alert_id: str) -> None:
        self.log(f"ALERT {alert_id}")


class NoAudio:
    def play(self, alert_id: str) -> None:
        pass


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
    mirror: Mirror,
    model: Path,
    model_sha256: str,
    started_at: str,
    app_version: str,
    git_commit: str | None,
    rules_version: str,
    frames_processed: int,
    faces_found: int,
    rules_override: Mapping | None = None,
) -> dict:
    """run.json (shared/contracts/run.schema.json). `rules_override`: {path,
    values} of --rules-override, None without one."""
    return {
        "schema_version": RUN_VERSION,
        "app_version": app_version,
        "git_commit": git_commit,
        "rules_version": rules_version,
        "rules_override": dict(rules_override) if rules_override else None,
        "started_at": started_at,
        "model": {"name": model.name, "sha256": model_sha256},
        "video": {
            "path": info.path,
            "width": info.width,
            "height": info.height,
            "fps": info.fps,
            "frames_total": info.frames_total,
            "rotation_applied": info.rotation_applied,
            "mirrored": mirror.mirrored,
            "mirror_source": mirror.source,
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
    assume_focal_px: float | None = None,
    mirrored: bool | None = None,
    out_video: Path | None = None,
    max_frames: int | None = None,
    tip_detector: TipDetector | None = None,
    drop_classifier: DropClassifier | None = None,
    event_detector: EventDetector | None = None,
    models: Mapping[str, str] | None = None,
    second_drug_enabled: bool = False,
    audio: AudioSink | None = None,
    rules: Mapping | None = None,
    rules_override: Mapping | None = None,
    window=None,
    realtime: bool = False,
    events_by_frame: Mapping[int, Sequence[Event]] | None = None,
    log=print,
) -> dict:
    """Processes `video` into `out_dir`; returns the run.json content.

    Writes frames.jsonl, run.json, result.json, landmarks.npy ((N, 478, 3)
    float32, NaN without a face) and the annotated video as MJPG .avi and
    H.264 .mp4 (`out_video` names the .mp4; default <out_dir>/annotated.mp4).
    `models` names the models for result.json (e.g. {"tip_detector":
    "scripted:<name>"}); `audio` gets every alert that starts (default: none).
    `rules`: the rules to use (default rules.json); `rules_override`: what
    changed them, for run.json (guidance.rules.load_rules_override).

    The annotated video shows the guidance too: state, waiting conditions,
    the text of the alert being spoken, eye centres and the tip box (a demo
    replay). `window` (io.window.Window): also shown there; q stops.
    `realtime`: frames are held to their own times, so `audio` (e.g. the
    speaker) is heard as it would be live. `events_by_frame` ({frame index:
    events}, e.g. events_from_frames_log of the live run): given to Session
    as extra_events on that frame, re-timed to it, so a DROP pressed live is
    replayed (the live run had no event detector, so its logged events are
    all such extra ones). In the window, d or space adds a DROP on the next
    frame.
    """
    from isabet.record.meta import app_version, git_commit, now_iso

    started_at = now_iso()
    out_dir.mkdir(parents=True, exist_ok=True)
    mp4 = out_video or out_dir / "annotated.mp4"
    avi = out_dir / (mp4.stem + ".avi")
    rules = rules if rules is not None else load_rules()
    audio = audio or NoAudio()

    mirror = resolve_mirror(mirrored, video)
    if mirror.mirrored is None:
        log(
            "WARNING: unknown whether the video is mirrored (no --mirrored, no "
            "mirrored in meta.json); frames are used as they are and L/R may be "
            "swapped"
        )
    with VideoFileSource(video, mirrored=mirror.mirrored) as src:
        info = src.info
        focal = resolve_focal(
            focal_px, video, info.width, info.height, assumed_f_px=assume_focal_px
        )
        log(
            f"video {info.width}x{info.height}, rotation applied "
            f"{info.rotation_applied} deg, mirrored {mirror.mirrored} "
            f"({mirror.source}), fps {info.fps}, f_px {focal.f_px} ({focal.source})"
        )
        if focal.source == "assumed":
            log("WARNING: f_px is assumed, not measured: every dist_mm is unvalidated")
        session = Session(
            tracker=tracker,
            f_px=focal.f_px,
            mirrored=mirror.mirrored,
            tip_detector=tip_detector,
            drop_classifier=drop_classifier,
            event_detector=event_detector,
            second_drug_enabled=second_drug_enabled,
            rules=rules,
        )
        writer = MjpgWriter(
            avi, _half(info.width), _half(info.height), info.fps or 30.0
        )
        scale = writer.size[0] / info.width
        lang = rules["language"]
        speaking = NowSpeaking(
            session.alerts.durations_ms,
            {a["id"]: a["text"].get(lang, a["id"]) for a in load_alerts()},
        )
        pacer = Pacer() if realtime else None
        all_points: list[np.ndarray] = []
        processed = faces = 0
        try:
            with (out_dir / "frames.jsonl").open("w", encoding="utf-8") as fl:
                key_drop = False
                for frame in src.frames():
                    extra = [
                        Event(e.kind, frame.t_ms, e.p)
                        for e in (events_by_frame or {}).get(frame.idx, ())
                    ]
                    if key_drop:
                        extra.append(Event("DROP", frame.t_ms))
                        key_drop = False
                    out = session.process(frame, extra)
                    m, pts = out.measures, out.points
                    if pacer is not None:
                        pacer.wait(frame.t_ms)
                    if out.started:
                        audio.play(out.started.id)
                    fl.write(json.dumps(out.line()) + "\n")
                    all_points.append(
                        pts.astype(np.float32)
                        if pts is not None
                        else np.full((lm.NUM_LANDMARKS, 3), np.nan, np.float32)
                    )
                    small = cv2.resize(
                        frame.bgr, writer.size, interpolation=cv2.INTER_AREA
                    )
                    img = annotate(
                        small,
                        pts[:, :2] * scale if pts is not None else None,
                        m,
                        f_source=focal.source,
                    )
                    draw_guidance(
                        img,
                        state=out.step.state.value,
                        eyes=(m.eye_l, m.eye_r),
                        tip=out.tip,
                        conditions=out.step.conditions,
                        alert_text=speaking.update(frame.t_ms, out.started),
                        scale=scale,
                    )
                    writer.write(img)
                    processed += 1
                    faces += int(m.face)
                    if processed % 300 == 0:
                        log(f"{processed} frames, {faces} with a face")
                    if max_frames is not None and processed >= max_frames:
                        break
                    key = window.show(img) if window is not None else -1
                    if key == ord("q"):
                        log("stopped (q)")
                        break
                    if key in KEY_DROP:
                        key_drop = True
                        log(f"t {frame.t_ms} ms: DROP (key)")
                if pacer is not None and speaking.id is not None:
                    # let the last sound end before returning
                    pacer.wait(max(speaking.until_ms, frame.t_ms))
        finally:
            writer.close()
    missed = sorted(k for k in (events_by_frame or {}) if k >= processed)
    if missed:
        log(
            f"WARNING: {len(missed)} frame(s) with events after the last frame "
            f"replayed (first: {missed[0]}); not given to the session"
        )
    empty = np.zeros((0, lm.NUM_LANDMARKS, 3), np.float32)
    np.save(out_dir / "landmarks.npy", np.stack(all_points) if all_points else empty)
    to_h264(avi, mp4)
    run = build_run_json(
        info=info,
        processing=(info.width, info.height),
        focal=focal,
        mirror=mirror,
        model=model,
        model_sha256=sha256_file(model),
        started_at=started_at,
        app_version=app_version(),
        git_commit=git_commit(),
        rules_version=rules["rules_version"],
        frames_processed=processed,
        faces_found=faces,
        rules_override=rules_override,
    )
    (out_dir / "run.json").write_text(
        json.dumps(run, indent=2) + "\n", encoding="utf-8"
    )
    result = session.result(
        started_at=started_at,
        app_version=app_version(),
        git_commit=git_commit(),
        models=models or {},
    )
    (out_dir / "result.json").write_text(
        json.dumps(result, indent=2) + "\n", encoding="utf-8"
    )
    save_timing(tip_detector, out_dir, log)
    log(f"done: {processed} frames, {faces} with a face -> {out_dir}")
    return run
