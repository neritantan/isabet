# Note for the tip preset: green band instead of the red stripe

From Enes (P1) to Sadık (P2). The bottle's tip marker is now a fluorescent green
band wrapped around the nozzle (10 mm high, on the 5 mm nozzle, right at the
tip). docs/demo.md already describes it and refers to `fake-marker:green`. Two
changes in your folders are needed for that to work:

1. `app/src/isabet/infer/presets/green.json` (there is only `red.json` today):

   ```json
   {"hue_min": 28, "hue_max": 52, "sat_min": 90, "sat_max": 255, "val_min": 90,
    "val_max": 255, "min_area_px": 60, "open_px": 3, "face_region_scale": 2.0,
    "marker_size_mm": [10, 4], "area_ratio_min": 0.4, "area_ratio_max": 5.0,
    "aspect_min": 1.0, "aspect_max": 4.5, "fill_min": 0.6}
   ```

2. Makefile: `DEMO_ARGS := --tip-model fake-marker:green --rules-override shared/rules/demo.json`
   (and the comment above `demo:` that says "red-stripe tip preset").

## Where the values come from

One calibration sitting on the phone camera (1080x1920, about 38 cm, 64 s), the
same file as `$ISABET_DATA/config/fake_marker_green.json`. The recording stays
under `$ISABET_DATA/derived/green_cal/`.

- Band colour (OpenCV HSV): H 29-48 (p1-p99 26-50), S median ~115, V median
  120-170. That is lime, at the bottom edge of the default green (H 40-85).
- Size with the calibrated scale: side-on about 14 x 9 mm (median area ~80 mm²);
  while aiming (tip pointing down) a strip of about 12 x 4 mm (~24 mm²). Hence
  `marker_size_mm` [10, 4] with `area_ratio_max` 5 so the side view passes too,
  and `aspect_max` 4.5 for the aiming strip (its aspect ~3 sat right on the
  default limit).
- Detections with these values, against the default green settings:

  | Part | Frames | These values | Default green |
  |---|---|---|---|
  | Aiming | 691 | 98% | 21% |
  | Side-on | 330 | 76% | 28% |
  | No bottle | 670 | 0 tips | 9 tips |

- Without the bottle, no pixel in this colour range on the face, eyes or lips in
  any frame; at most 7 px in the background or clothes (min area 60). The
  default range found up to 447 px of darker green in the background;
  `val_min` 90 keeps it out.

One person, one room and one light, so the margins are not known for other
setups; `make marker-diag RUN_DIR=... MARKER=green` on a rehearsal run will show.
