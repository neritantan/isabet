# Front camera focal length

One-off measurement of the phone front camera's focal length in pixels (`f_px`), used to turn iris size in pixels into distance in mm (`dist_mm`). No images or per-frame data here: the check images (frame with the measured card edges drawn on it) are under `$ISABET_DATA/feasibility/focal/`.

**Result: f_px = 1360.7 px (SD 8.3 px, 3 placements), at image width 1920 (landscape 1920x1080). It is valid as is for portrait 1080x1920 video of the same camera mode.**

## Method

- Target: an ID-1 card (ISO/IEC 7810, 85.6 mm x 53.98 mm), long side horizontal, 300 mm from the front camera lens, centred in the frame.
- Camera: phone front camera (Xiaomi 2506BPN68G), landscape, 1920x1080, 60 fps, hevc, 8-bit SDR (bt709). No rotation metadata, so the upright frame is the coded 1920x1080 frame.
- Three recordings, the card placed again for each one.
- From each video the middle frame was taken, upright (same rotation handling as `isabet run`) and not mirrored.
- Card width along x: the card was segmented by colour, then on every row through the middle 60% of the card height the left and right edges were found at the strongest horizontal gradient (sub-pixel), and the median over the rows was taken.
- Pinhole model: `f_px = width_px * 300 / 85.6`.

## Measurements

| Recording | Left edge x | Right edge x | Card width (px) | Card centre x | f_px |
| --- | ---: | ---: | ---: | ---: | ---: |
| 1 | 759.9 | 1146.1 | 386.3 | 953 | 1353.7 |
| 2 | 761.1 | 1152.0 | 390.9 | 957 | 1369.9 |
| 3 | 763.8 | 1151.4 | 387.6 | 958 | 1358.5 |
| **Mean** | | | 388.3 | | **1360.7** |

- Sample SD: 8.3 px (0.6%); range 1353.7–1369.9 (1.2%).
- Check on the segmentation: the measured card width/height ratio is 1.57–1.60 in every frame (ID-1: 1.585), and the card centre is within 7 px of the frame centre (x = 960).
- A 1% error in f_px equals a 3 mm error in the 300 mm card distance, so the spread is about the size of the hand placement error.

## Using it

Rotation does not change the size of a pixel: the portrait 1080x1920 frame is the same sensor image turned by 90°, so the focal length in pixels is the same for portrait recordings of the same camera mode (front camera, 1080p, no extra zoom or stabilisation crop).

`focal_px_long_edge` is the long side of the frame the focal length was measured on: write `focal_px_long_edge` = 1920, not 1080, also for portrait videos (`isabet run` scales `focal_px` by `max(width, height) / focal_px_long_edge`). On `isabet record` the flag is `--focal-px-long-edge 1920`, together with `--focal-px 1360.7`. For now f is not written into meta.json; pass `--focal-px 1360.7` to `isabet run`.

Earlier runs used `--assume-focal-px 1371`, 0.8% above this measurement.
