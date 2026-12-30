# Contracts

JSON Schemas (draft 2020-12) for the files the parts of Isabet hand each other
(docs/plan.md §6). A change here needs the schema, Python and Kotlin in the same
PR, with `[CONTRACT]` in its title.

| Schema | File |
| --- | --- |
| `rules.schema.json` | `shared/rules/rules.json` |
| `alerts.schema.json` | `shared/alerts/alerts.json` |
| `model_card.schema.json` | `model_card.json` next to every model file |
| `frame_log.schema.json` | one line of `frames.jsonl` |
| `session_result.schema.json` | `result.json` |
| `scenario.schema.json` | `shared/fixtures/scenarios/*.json` |
| `recording_meta.schema.json` | `<ID>.meta.json` written by `isabet record` |
| `run.schema.json` | `<out-dir>/run.json` written by `isabet run` |
| `results.openapi.yaml` | Results API (OpenAPI 3.1), served by `cloud/api`, called by the phone |

## Results API

`results.openapi.yaml` is the HTTP contract between the phone and the cloud
service: `POST/GET/DELETE /v1/results`, `GET /v1/models/latest` and
`GET /v1/healthz`. The uploaded `result` is exactly a `result.json`
(`session_result.schema.json`, referenced, not copied). `device_id` is a random
UUIDv4 made on the phone; no other identifying field exists. Model files from
`/v1/models/latest` must match their `sha256` before the phone uses them.

## Recordings (`isabet record`)

A recording is three files with the same base name, the recording ID, under:

| ID kind | Example | Folder |
| --- | --- | --- |
| data | `P07_S2_T05` | `$ISABET_DATA/raw/` |
| T1, T3 feasibility | `T1_P01_A30`, `T3_P01_L2_R03` | `$ISABET_DATA/feasibility/T1/`, `.../T3/` |
| dev | `dev01` | `$ISABET_DATA/raw/dev/` |

`dev` recordings are development clips for building and debugging the pipeline
(e.g. `isabet record --import phone.mp4 --id dev01`). They are not part of the data
set or the feasibility tests and are kept apart from `raw/` data recordings so that
data tools never pick them up by accident.


- `<ID>.avi`: MJPG video from the camera, or the original phone video
  (`<ID>.mp4`, `.mov` ...) for `source: phone_import`.
- `<ID>.meta.json`: see `recording_meta.schema.json`; its `video` field names the
  video file, so readers need not guess the extension.
- `<ID>.frames.csv`: one row per frame of the video file, in order.

### mirrored

`mirrored` in meta.json says whether the image is flipped left to right:

- `false`: not mirrored. Camera recordings always write `false` (OpenCV
  frames are not mirrored).
- `true`: mirrored, e.g. a phone front camera with selfie mirroring on.
- `null`: unknown. An import writes `null` unless it is given
  `isabet record --import <video> --id <ID> --mirrored true|false`.

Code that needs left and right (which eye is which) must not guess when it is
`null`. Every recording starts with the LEFT hand raised for 2 s (docs/plan.md,
WP2 recording protocol), so the value can be checked from the video: in a
non-mirrored video the raised hand appears on the image's right side.

### frames_dropped

- Camera recordings: an integer, the frames estimated lost from gaps between
  frame timestamps (longer than `rules.json` `camera.drop_gap_factor` x the median
  interval). Never `null`.
- `phone_import`: `null` (unknown). A phone video only holds the frames the phone
  encoded, so its timestamps cannot show what was dropped. Imports written before
  this rule carry an integer, which is still valid.

### frames.csv

```csv
frame_idx,t_ns
0,0
1,16683112
2,33349870
```

- Header row exactly `frame_idx,t_ns`; comma-separated, UTF-8, no index column.
- `frame_idx`: 0-based index of the frame in the video file; consecutive, no gaps.
  Row count = `frames_total` in meta.json.
- `t_ns`: integer nanoseconds since the first frame (first row is 0), never
  decreasing. Camera: monotonic clock when the frame was grabbed. Import: the
  container's presentation timestamps (ffprobe), sorted.
- A dropped frame leaves no row; it shows as a larger step in `t_ns`. The
  file's own frame rate (AVI header) is nominal; always use `t_ns` for time.

## Runs (`isabet run`)

`isabet run --source file --video <path> --out-dir <dir>` writes, in `<dir>`:

- `frames.jsonl`: one line per frame, see `frame_log.schema.json`.
- `run.json`: how the video was processed, see `run.schema.json`.

Live mode, `isabet run --source camera [--out-dir <dir>]`, writes the same
`frames.jsonl`, `run.json` and `result.json` into `<dir>`, or into
`$ISABET_DATA/derived/live_<YYYYmmdd_HHMMSS>/` without `--out-dir`. Its
`run.json` has `video.path` = the camera device, `video.mirror_source` =
`camera` (frames as the device delivers them, `mirrored` false) and
`timestamps.source` = `camera` (monotonic clock right after each grab).
Only live mode writes `stop`: `reason` is `q_pressed`, `camera_ended` (the
stream ended, e.g. the phone or scrcpy went away), `interrupted` (Ctrl+C),
`max_frames` or `error`, and `detail` is the error text for `error`, else
`null`. The three files are written whatever the reason, for the frames that ran.
Live mode also saves `raw.mp4` and `annotated.mp4` there unless
`--no-save-video`, and lists them in `run.json` `videos`: file, codec, frames
written, frames dropped, size and `error`. A non-null `error` (e.g. ffmpeg died)
means the file may be incomplete.

`--rules-override <json>` (both modes) applies a file of rules.json fields, in
the same nested structure, over rules.json for that run, for example
`shared/rules/demo.json` (a 10 s eye-closed timer for demos). The result must
still pass `rules.schema.json` (unknown keys, wrong values and the safety flag
are refused, and the run does not start); `schema_version` and `rules_version`
cannot be overridden. `run.json` `rules_override` records the file and its
values (null without one); `rules_version` stays that of rules.json.

### Pixel coordinate space

Every pixel quantity in `frames.jsonl` (`eye_l`, `eye_r`, `tip`, `iris_px`,
`mm_per_px`) is in pixels of the **corrected frame**: original resolution, with
the rotation and the mirror correction applied, so the image is upright and
un-mirrored. Origin top-left, x right, y down; size `video.width` x
`video.height` in `run.json`. Frames processed at a smaller size are converted
back before writing, so `mm_per_px` also converts tip-to-eye pixel distances.
`tip.x/y` is the centre of the tip box.

- `video.mirrored` (`run.json`): `true` means the file is a mirror image (e.g. a
  front camera) and each frame was flipped horizontally before the landmark
  model; `null` means unknown: frames are used as they are and left/right may
  be swapped. `video.mirror_source` says where it came from: `cli`
  (`--mirrored`), `meta` (`mirrored` in `<ID>.meta.json`), `unknown`, or
  `camera` (live mode).
- `_l` / `_r` fields are always the person's anatomical left/right.

### Focal length

`f_source` in `run.json`: `meta` (`focal_px` from `<ID>.meta.json`, scaled to
the corrected frame as below), `cli` (`--focal-px`, a real measurement typed in
by hand, for the corrected frame as it is), `assumed` (`--assume-focal-px`, not a
measurement: distances are unvalidated) or `none` (`f_px` and every `dist_mm`
are null).

`focal_px_long_edge` in meta.json is the long edge (pixels) of the frame f was
measured on. f does not change with rotation: a camera mode gives the same f for
its portrait and landscape frames, and a frame resized by a factor k has f x k.
So for the corrected frame `video.width` x `video.height`:

    f_px = focal_px x max(width, height) / focal_px_long_edge

e.g. f = 1371 measured on 1920 x 1080 is 1371 for a 1080 x 1920 portrait video
and 914 for 1280 x 720. Scaling by the width instead would give the portrait
video 1080 / 1920 of its f, and every distance 44% too short. Record it with
`isabet record ... --focal-px <f> --focal-px-long-edge <px>`.

`squint_score_l/_r`, `face_luma` and `face_width_px` were added after the first
frames.jsonl files were written, so they are optional in the schema; the app
always writes them.

## Guidance (state machine and alerts)

### Alert timing

Every alert in `alerts.json` has a `trigger`: when it is raised, in terms of
states, frames.jsonl fields and rules.json keys. `cooldown_s` and
`min_persist_ms` are optional; precedence:

1. the alert's own `cooldown_s` / `min_persist_ms`, if present;
2. else rules.json `alerts.default_cooldown_s` / `alerts.default_min_persist_ms`.

Only one sound plays at a time. A due alert with priority >=
`alerts.preempt_min_priority` interrupts the one playing (never itself); any
other waits. Among alerts due at once the higher priority plays first; equal
priorities keep catalogue order (earlier in `alerts.json` first). At most one
sound starts per frame.

The state machine hands the alert manager two kinds of alert per frame:

- **conditions** (level-triggered, e.g. `TIP_TOO_CLOSE`): due once the condition
  has held without a break for `min_persist_ms` (the first frame it holds is
  time 0); a gap restarts the count. A condition that stops holding while it
  waits for the sound to end is dropped.
- **cues** (one-shot, e.g. `CLOSE_EYE_GENTLY`, `TIME_UP`): due at once, without
  persistence; a cue waits while a sound plays and is **never dropped**.

**Cooldown** counts from the **start** of the alert's previous play: the same
alert does not start again until `cooldown_s` after it last started. A sound is
taken to play for the length of its audio file (or the scenario's `sound_ms`).

### Scenarios

`shared/fixtures/scenarios/*.json` are synthetic measurement series (no images,
no data from real people) with their expected output. Python
(`isabet.guidance.scenario.run_scenario`, `app/tests/test_scenarios.py`) and
Kotlin run every file and must give exactly `expected`:

- the measures, `tip`, `p_drop` and `events` of each frame come from the file;
  `rules_overrides` is applied to rules.json; an event detector runs (scripted),
  so no `TIP_CONTACT` means `tip_contact` false;
- `expected.alerts`: every alert sound that starts, `{t_ms, id}`, in order;
- `expected.states`: the state after the first frame and after every change;
- `expected.result`: the guidance fields of result.json;
- `sound_ms` fixes the sound length so the times do not depend on the audio.

They are golden outputs (docs/plan.md §10): `tools/make_scenarios.py` writes the frames
and fills `expected` from the Python runner; when behaviour changes on purpose
the files are regenerated and the diff is reviewed in the PR.
`app/tests/test_safety.py` checks every scenario for the safety rule.

### Event kinds

`events[].kind` in frames.jsonl and scenarios, from the event detector:

| Kind | Meaning |
| --- | --- |
| `SQUEEZE` | The bottle is squeezed (AIMING -> DROP) |
| `DROP` | A drop was released (AIMING -> DROP, or SETUP -> DROP when AIMING fell back to SETUP, see below); `p`: probability it entered the eye, if known |
| `TIP_CONTACT` | The bottle tip touched the eye or eyelid (result.json `tip_contact`) |

A `DROP` counts in SETUP only when the session is back there from AIMING, that is
after the face was lost for `face_lost.tolerance_ms`: the drop may have been let
go just before, or be reported late. The treated eye is then the one last nearest
the tip in AIMING (`"unknown"` if none was); the drop window, EYE_CLOSED and the
count go as from AIMING, also when no face is visible on that frame. It makes no
difference who reports the drop, the event detector or the button. In the first
SETUP of a session, before any AIMING, a `DROP` is ignored. `SQUEEZE` counts only
in AIMING.

### Calibration and the pitch baseline

Calibration has two parts.

**(a) CALIBRATION state, at the start**, while the person looks straight at the
camera: `rules.calibration.duration_s` of continuous face-visible time. Medians of

- `pitch_deg`: the pitch baseline;
- `iris_px` and `mm_per_px`: the calibration scale `mm_per_px_calib`;
- `face_width_px`: `face_width_calib`.

Straight-look guard: the person must hold the head upright, or the pitch
baseline would already contain the tilt and every relative pitch would be off
by it. A CALIBRATION frame whose raw `pitch_deg` differs from
`calibration.straight_pitch_deg` by more than
`calibration.straight_pitch_tolerance_deg` raises `LOOK_STRAIGHT` (a condition,
with the usual persistence and cooldown) and is left out: its values do not
enter the baseline and its time does not count. Calibration restarts (the time
sum and every collected value are dropped) only when such frames follow each
other without a break for `calibration.reset_after_ms` **[Estimate]**; any
other frame ends the run, so a single tilted frame never resets it. The baseline
is taken only from frames within the tolerance. Frames without a pitch are not
checked. Both values are **[Estimate]**. The raw pitch looking straight
depends on the setup and the person; measured so far, one person each:

| Setup | Raw pitch looking straight |
| --- | --- |
| Phone on the stand, at eye level, about 37 cm | -15.3° |
| Phone held in the hand, about 37 cm (2026-12-19) | -7° (median -7.2°; -1.8° looking at the wall) |
| T1 (P01, camera at eye level) | about -17° |

The reference -13° leaves room for both the stand and the hand, and the
tolerance is wide (12°: raw pitch from -25° to -1° is accepted).

Timeout: if no straight look is found within `calibration.timeout_s`
**[Estimate]** of the first CALIBRATION frame, the baseline is accepted anyway,
from the usable frames (face and both eyes) of the last `duration_s`, straight
or not, so a session is never stuck in CALIBRATION. `LOOK_STRAIGHT` stops, and
result.json `calibration_verified` is false: the relative pitch may then contain
the person's tilt. A normal acceptance writes true; a session that never leaves
CALIBRATION writes false. Without any usable frame in that window CALIBRATION
keeps waiting (FACE_NOT_VISIBLE / EYE_NOT_VISIBLE).

Safety: with `calibration_verified` false, **`TILT_HEAD_BACK` is never raised**:
the unchecked baseline may already hold a tilt, and the person must not be
led to tilt further on it. A low relative pitch then does not hold SETUP back.
All other setup alerts, `HEAD_TILTED_TOO_FAR` included, work as usual.

Squint baseline: the same part (a) frames also give each eye's squint level,
the 90th percentile of its `squint_score` (linear interpolation between order
statistics, as numpy's default; on the timeout, over the window's frames).
`DONT_SQUEEZE_EYE` is raised in EYE_CLOSED when the treated eye's (without
one, either eye's) `squint_score` is at or above that eye's threshold

    min(p90 + squeeze.margin, squeeze.max_threshold)

**[Estimate]** both. The cap keeps the alert possible for a person whose
relaxed eye already scores high: a p90 of 0.85 would otherwise give 1.05, which
no `squint_score` reaches. For an eye without a p90 (no squint score while
calibrating) the fixed `squeeze.squint_score_min` is used.

**(b) Drop posture, before DROP**: the open-eye EAR baseline is the median
`ear_l` / `ear_r` over the last `rules.calibration.ear_window_s` seconds of SETUP
and AIMING frames whose relative pitch is inside `head_pitch_deg`, taken on
entering DROP. The eye is open but the head is tilted back, and open-eye EAR
depends on the tilt (T1: 0.28 at 0°, 0.36 at 30°, 0.22 at 60°), so a straight-ahead
baseline would be wrong. No such frame: no EAR baseline, and `eye_closed_s` in
result.json is null. For a `DROP` in a SETUP that AIMING fell back to, the
baseline is the one from the moment AIMING was left; the frames of that SETUP are
not used, since the eye may already be closing after the drop. When the session
gets back to AIMING first, the baseline is taken on entering DROP as always.

`rules.head_pitch_deg` is **relative to the pitch baseline**: SETUP compares
`pitch_deg - pitch_baseline_deg` with `head_pitch_deg.min` / `.max`
(`TILT_HEAD_BACK`, `HEAD_TILTED_TOO_FAR`). `pitch_deg` in frames.jsonl stays the
raw value from MediaPipe.

Why: MediaPipe's pitch is relative to the camera, not to gravity. In T1 (P01,
docs/feasibility/T1.md) raw pitch minus the inclinometer angle was a constant
about -17° (-16 to -18°) at every angle from 0° to 60°. The camera was at eye level, so the
possible causes are MediaPipe's zero point or the way the angle label was
measured. The relative pitch (calibration baseline) removes this offset
whatever its cause.

### Guidance mm_per_px

The aiming alerts (`TIP_NOT_OVER_EYE`, `TIP_TOO_CLOSE`) convert pixels to mm with

    mm_per_px = mm_per_px_calib x face_width_calib / face_width_px

from calibration part (a) and the current frame. **[Estimate]**, to be validated
on T3 recordings. Why: with the head tilted back the iris looks smaller than the
face scale says (T1, P01: from 0° to 60° the iris shrank 38%, the face width 26%,
the inter-iris distance 28%), so the per-frame iris `mm_per_px` in frames.jsonl
would be about 15–20% off at steep angles. Face width follows the inter-iris
distance within 3% and is steadier than the iris (frame-to-frame std/mean
0.2–0.8% against 0.7–2%). When the frame or the calibration has no face width,
the frame's own `mm_per_px` is used. `mm_per_px` in frames.jsonl stays the
per-frame iris value.

### Aiming geometry

With `dx` = |tip.x - eye.x| and `gap` = eye.y - tip.y in mm (guidance
`mm_per_px`; image y points down, so `gap` < 0 is a tip below the eye centre),
eye = the eye centre nearest the tip:

- `TIP_TOO_CLOSE`: hypot(`dx`, `gap`) < `aim.tip_too_close_mm`, wherever the tip
  is. A tip that has slipped just below the eye is still too close; a tip
  90 mm to the side and 60 mm below is not (the old rule "below the eye is
  always too close" fired on it in the first live trial).
- `TIP_NOT_OVER_EYE`, only when `TIP_TOO_CLOSE` does not hold: `dx` >
  `aim.tip_over_eye_tolerance_mm`, or `gap` < 0 (below the eye centre).

Both are a 2D approximation **[Estimate]**: tip and eye may be at different
depths; to be validated on T3 recordings.

### Left, right and mirroring

When `video.mirrored` is null (run.json) or `mirrored` is null (scenario), left
and right are unknown. Every eye-dependent output is then `"unknown"`: result.json
`eye` is `"unknown"`, never a guess. The same applies when the treated eye
could not be found.

### Session settings

`second_drug_enabled` (result.json, scenario) is a user setting, not a rule: wait
`timers_s.second_drug_wait` for a second drug after a "yes" result. On the PC it
comes from `isabet run --second-drug`; default false.
