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
  (`--mirrored`), `meta` (`mirrored` in `<ID>.meta.json`) or `unknown`.
- `_l` / `_r` fields are always the person's anatomical left/right.

### Focal length

`f_source` in `run.json`: `meta` (`focal_px` from `<ID>.meta.json`, scaled to
`video.width`), `cli` (`--focal-px`, a real measurement typed in by hand),
`assumed` (`--assume-focal-px`, not a measurement: distances are unvalidated)
or `none` (`f_px` and every `dist_mm` are null).
