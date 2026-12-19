# Note for live mode: the per-frame step

From Sadık (P2) to Enes (P1). Live mode (`--source camera`, `--show`,
`--audio speaker`) calls the same per-frame step as file mode; `pipeline.py` and
`cli.py` changes stay with P2, so tell me before you need a different signature.

```python
from isabet.pipeline import Session

session = Session(
    tracker=tracker,          # FaceLandmarkerVideo (VIDEO mode), one per session
    f_px=focal.f_px,          # resolve_focal(...) or --focal-px; None: no distances
    mirrored=False,           # run.json video.mirrored; camera frames are not mirrored
    tip_detector=None,        # Model 2 or a fake (contracts.TipDetector)
    drop_classifier=None,     # Model 3 or a fake (contracts.DropClassifier)
    event_detector=None,      # contracts.EventDetector; None: tip_contact unknown
    second_drug_enabled=False,
)
for frame in camera.frames():             # contracts.Frame, t_ms increasing
    out = session.process(frame)          # or process(frame, [Event("DROP", frame.t_ms)])
    if out.started:                        # at most one sound starts per frame
        audio.play(out.started.id)         # AudioSink; out.started.interrupted: cut-off alert
    log.write(json.dumps(out.line()) + "\n")   # frames.jsonl line
    # drawing: out.points (478 landmark pixels), out.measures, out.tip,
    # out.step.state, out.step.conditions
result = session.result(started_at=..., app_version=..., git_commit=..., models={...})
```

- `process` does no I/O: no sound, no window, no file. Playing, drawing and writing
  are the caller's.
- `extra_events` is for a key press standing in for DROP until the drop model
  and the event rules exist; without a tip model the session stays in SETUP
  (`BOTTLE_NOT_VISIBLE`).
- If a sound is interrupted (`out.started.interrupted`), stop the playing one
  and start the new one: the alert manager assumes the new sound starts now.
- Sound lengths come from `shared/audio/<language>/*.wav`; the alert manager
  counts a sound as playing for that long, so the player should play the same files.

## Fake tip model for live mode

```python
from isabet.infer.fake_marker import FakeMarker, MarkerSettings

tip = FakeMarker()                                        # default: fluorescent green
tip = FakeMarker(MarkerSettings.from_file(Path("marker.json")))   # tuned settings
session = Session(..., tip_detector=tip)
```

A brightly coloured sticker right at the bottle tip; its box is used as the tip.
Settings (OpenCV HSV, areas in pixels of the corrected frame), any of them in
the JSON file: `hue_min`, `hue_max` (`hue_min > hue_max` wraps around 0 for
red), `sat_min`, `sat_max`, `val_min`, `val_max`, `min_area_px`, `open_px`,
`face_region_scale`. The colour is searched only in the face box scaled by
`face_region_scale` (default 2.0); without a face there is no tip. Session
passes the landmarks itself (`needs_face`), nothing to do on your side. They
are the stand-in's settings, not app rules, so they are not in rules.json. There
is no drop model or event detector with it yet: give DROP with `extra_events`
(e.g. a key). About 5 ms per 1080x1920 frame on this machine.
