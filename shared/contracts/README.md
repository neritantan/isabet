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

## Recordings (`isabet record`)

A recording is three files with the same base name, the recording ID, under
`$ISABET_DATA/raw/` (data: `P07_S2_T05`) or `$ISABET_DATA/feasibility/T1|T3/`
(`T1_P01_A30`, `T3_P01_L2_R03`):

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
`null`. Every recording starts with the left hand raised and a paper reading
"ISABET" held to the camera (docs/plan.md, WP2 recording protocol), so the value
can be checked from the video: if the text reads backwards, the video is mirrored.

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
