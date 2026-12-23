# Android: real-bottle tip models (sise -> crop -> uc)

The phone app's tip now comes from the real-bottle models instead of the
green-ring fake marker. Spec: `$ISABET_DATA/models/real_v2/ANDROID.md`;
models, crop and thresholds are frozen (`FROZEN.json` there) until the final
test set has been evaluated. Nothing here tunes them.

## What runs

```
camera frame (upright RGBA, 60 fps; 30 fallback)
  ├─ MediaPipe FaceLandmarker, ~30 Hz            (FramePipeline, as before)
  ├─ sise, ~10 Hz by frame timestamps (RateGate)  -> BoxHolder (capture time of its frame)
  └─ uc, every frame it keeps up with (one-frame mailbox):
        BoxHolder box at most 170 ms older than this frame? no -> no tip
        yes -> 320 crop around it -> uc -> tip in frame pixels -> TipTrack
session (each MediaPipe frame): the tip whose frame is nearest, at most one
MediaPipe period (33 ms) apart, else no tip -> :core guidance as before
```

- Code: `mobile/core/.../core/tip/` (pure Kotlin: decoding, letterbox, crop,
  BoxHolder, RateGate, TipTrack, reference checks) and `mobile/app/.../camera/`
  (`MsModel` MindSpore wrapper, `FrameWorker`, `TipPipeline`).
- Raw outputs `[1, 5, N]`: the best-scoring candidate, if its score is at least
  the frozen minimum. NMS is implemented (`Yolo.nms`) but not run per frame: it
  never drops the best box, and the app uses only that one (one bottle, one
  tip); a test checks this on every reference output.
- Thresholds are read from `FROZEN.json`, which ships next to the models; the
  app never hard-codes them.
- Ages and rates use sensor timestamps (`imageInfo.timestamp`), never result
  arrival times; a newer "no bottle" drops the box at once; a late result for an
  older frame never replaces a newer one; no tip -> nothing drawn.

## Models and runtime in the build

- MindSpore Lite 2.11.0 is not on Maven, and its AAR (4.7 MB) is over the repo's
  2 MB file limit. The build's `extractMindSpore` task takes it from the official
  release tarball next to the models
  (`$ISABET_DATA/models/real_v2/mindspore-lite-2.11.0-android-aarch64.tar.gz`)
  and checks the AAR's sha256
  (`72918c79b07dcd83da63455d67466eac21a62a783a9e7d970fe040f0e8fa34ca`). Only
  `libmindspore-lite.so` and its JNI library go into the APK (arm64-v8a; no
  training libraries). Without the tarball (CI), `:app` compiles against
  `mobile/mindspore-stub`, which has the same API signatures and is never
  packaged.
- The `.ms` files are not in git. The app build's `stageTipModels` task copies
  `sise_real640_640_raw.ms` and `uc_box25_nomos_320_raw.ms` (never `nmsfree.ms`)
  plus `FROZEN.json` from `$ISABET_DATA/models/real_v2` into the assets after
  checking each sha256 against `FROZEN.json`. A wrong file fails the build. No
  folder (CI) -> the APK has no models and the app shows "tip models missing".
  The app checks the sha256 again when it loads them.
- Debug APK: 170 MB (was 133.5 MB): +7 MB runtime, +19.5 MB models.

## Reference tests (ANDROID.md section 9)

Steps 1 to 6 are JVM tests (`TipRefTest`). They read `android_ref/` from the
data folder (camera frames, never in the repo), so CI skips them.

| # | Check | Limit | Largest difference (7 cases) |
|---|---|---|---|
| 1 | crop matrix / crop point (20 samples) | 0.001 / 0.01 | 0.0000 / 0.0005 |
| 2 | 170 ms rule (6 samples) | exact | 0 wrong |
| 3 | sise raw -> bottle box | 0.05 px | 0.0001 px |
| 4 | uc raw -> tip | 0.05 px | 0.0001 px |
| 5 | frame -> 640 letterbox | 1 | 0 |
| 6 | frame + box -> 320 crop | 2 | 1 |
| 7 | models on the reference inputs (phone) | score 0.01, tip 0.5 px | pending |
| 8 | frame -> tip, whole chain (phone) | tip 1 px, score 0.05 | pending |

Steps 7 and 8, and each model's speed back to back, run on the phone in
the debug-only `TipRefActivity` (no camera):

```
adb push $ISABET_DATA/models/real_v2/android_ref /sdcard/Android/data/org.isabet.app/files/
adb shell am start -n org.isabet.app/.TipRefActivity --ei threads 2
adb logcat -s IsabetTipRef      # also files/tipref.txt
```

## Face lost

When the head tilts far back, FaceLandmarker can lose the face for up to about
2 s. Guidance never uses an old eye position:

- The session only has the current MediaPipe frame's eyes. With no face it
  gives no aiming advice. After rules' `face_lost.tolerance_ms` it goes back
  to setup and says FACE_NOT_VISIBLE, and it aims again once the face is back
  (`FaceLostTest`).
- A tip is paired only with a face from the same moment (at most 33 ms apart).
- On screen, the eyes and the tip vanish when their frame is more than three
  MediaPipe periods (100 ms) older than the newest camera frame, and "YÜZ
  GÖRÜNMÜYOR" (face not visible) shows.

## Still open (phone)

- Steps 7 and 8, speed of sise / uc / MediaPipe together, delivered fps,
  end-to-end latency, heat over 5 minutes, how often the face is lost: the
  app logs all of these once a second (`adb logcat -s IsabetTip`, "sum" lines).
- Frame size: the app's frames are 720x1280; the references and the PC
  measurements are 1080x1920. The chain works at any size, but uc sees a
  far bottle's tip with fewer pixels. Check on the phone whether 1080x1920
  at 60 fps is affordable.
- Thread counts (`--ei sise_threads`, `--ei uc_threads`, `--es ms_bind`)
  start at 2 / 2 / no binding; measure before choosing.
