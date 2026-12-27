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

## MindSpore JNI bug and the "device" build

MindSpore Lite 2.11.0's JNI layer (`model.cpp`, `CheckAndConvertSharedPtrToPtr`)
reads the Java field `boolean Model.isModelSharePtr` with `GetIntField`. In a
debuggable app ART runs CheckJNI, which aborts the process on that (SIGABRT in
`Model.getInputs`, so the app closes as soon as the tip models load). The bug
is still on MindSpore Lite master, so a newer release does not help. Without
CheckJNI the call reads the field's 4 bytes; the low byte is the boolean, so
the value is right on arm64 (little-endian).

So every phone test and the demo use the `device` build type
(`./gradlew :app:assembleClassicDevice`, `app/build/outputs/apk/classic/device/app-classic-device.apk`;
the modern app: `assembleModernDevice`, `apk/modern/device/app-modern-device.apk`, see
[android-two-apps.md](android-two-apps.md)):
the debug build's code, test screens and key, but not debuggable, hence no
CheckJNI. It is also closer to the shipped app's speed. Without debuggable,
`adb shell run-as` does not work: copy `android_ref` in with a debug build
installed first, or keep the copy already in the app's files folder.

The proper fix, a small JNI bridge of our own over MindSpore's C++ API
(no `libmindspore-lite-jni.so`), is not done yet.

The MindSpore libraries are 4 KB-aligned (`LOAD` align `0x1000`). That is
fine on 4 KB-page phones such as the test phone; a 16 KB-page phone or
Google Play would need a 16 KB-aligned build (`-Wl,-z,max-page-size=16384`).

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

## Tip safety filter

On the final test some attempts showed the tip in a wrong place, and a wrong
tip is worse than no tip. So the app now uses a model tip only after these
checks (`TipFilter`, `EyeGate` in `:core`). The frozen models, crop and
thresholds are unchanged; these checks sit on top of them.

- **Consistent for a short time:** tips come one after another (a gap of at
  most 70 ms, which is one missed frame at 30 fps) for at least 100 ms of
  capture time, with at least 3 tips covering it (a steady tip gives 4 at
  30 fps and 7 at 60 fps; 3 lets one missed 30 fps frame through). Every tip in that time is
  within 0.25 bottle sides of the newest.
- **No implausible jumps:** a step faster than 3 bottle sides per second (steps
  under 0.1 side are jitter) starts the run again. So does a tip outside its
  bottle box (grown by 0.1 side).
- **Near the eyes only:** the session gets no tip, and so gives no aiming
  advice, when the tip is more than 60 mm from the nearest eye centre by this
  frame's scale, or when there is no face or no scale.
- Lengths are in bottle-box sides, so they hold at any distance from the
  camera. All values are `TipFilterSettings` defaults and can be changed for
  measurements with intent extras (`tf_window_ms`, `tf_min_samples`,
  `tf_max_gap_ms`, `tf_spread`, `tf_speed`, `tf_jitter`, `tf_margin`,
  `tf_eye_mm`). They are not in `rules.json`: moving them there is a
  [CONTRACT] change, best made once phone measurements have settled them.
- **Added delay:** the first tip of a run comes 100 ms after the tip appears
  (measured in `TipFilterTest` at 30, 60 and 120 fps: 100.0 ms each, since the
  window is time, not frames). After that the newest tip goes through as is,
  with no smoothing and no lag. After a jump, a tip outside the box or a gap
  over 70 ms, the next tip again waits 100 ms.
- **How the values were chosen:** by reasoning, not by fitting to data. No
  video was used to tune them, neither test_02 (the final test, which must
  not be tuned on) nor test_01. The window is the shortest that still needs 3
  frames at 30 fps. The gap lets one missed 30 fps frame through. The speed,
  spread, jitter and margin are rough bottle-size fractions for a hand that
  moves slowly near the eye. The 60 mm eye distance is a little more than
  half a face width. They are starting values to check on the phone (passed
  and held tips with the bottle held in the drop pose), not measured ones.
- The filter is applied once, on the uc results, so the guidance and the
  on-screen tip marker always show the same tip: what the filter holds back
  is neither used nor drawn.
- There is no green ring (fake marker) in the app any more, not even as a
  fallback: without the models there is simply no tip, and the screen says so.
- The `IsabetTip` "sum" lines count the tips let through (`passed`), held back
  by reason (`held`: settling, jump, outside bottle, spread, too few) and
  dropped as far from the eyes (`far_from_eye`), and the delay from a tip
  appearing to its first tip let through (`acquire_ms`, `AcquireDelay`).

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

## Closing the app

`onDestroy` used to freeze the app for seconds. `CameraXSource.stop()` posted
the camera unbind to the main thread and waited for it on the main thread,
which always timed out after 2 s. MediaPipe and the tip workers then waited
up to 3 s each, also on the main thread. Now the camera unbinds directly when
stop() is already on the main thread, and only the camera and the sound stop
there. The workers finish their current frame and free their models on a
background thread. Both times are logged (`IsabetRun` "onDestroy").

## Phone speed (2026-12-26, device build)

The test phone is a Xiaomi 2506BPN68G (MT6991: four cores at 2.4 GHz, three
at 3.3 GHz and one at 3.73 GHz, 4 KB pages, Android 17). All values are
medians in ms. "Alone" means TipRefActivity with no camera; "load" means
the app with the camera at 60 fps, MediaPipe at about 30 Hz and the bottle
held in the drop pose, measured over 40 s.

| setup | sise alone | sise load | uc load | uc runs/s | tips passed |
|---|---|---|---|---|---|
| FP32, 2 threads (old default) | 116 | 132-168 | 48-57 | 1-4 | 0 |
| FP32, 4 threads (new default) | 64 | 135-138 | 68-70 | 3-4 | 0 |
| FP32, 4 threads, big cores | 62 | 130-148 | 80-93 | 1-3 | 0 |
| + MediaPipe on GPU | | 157 | 101 | 2 | 0 |
| + camera at 30 fps | | 132 | 85 | 5 | 0 |
| FP16, 4 threads (experiment) | 41 | 109 | 45 | 12 | 84 in 40 s |

- Image prep is now 3-5 ms (it was 17-20 ms); `compile -m speed` changes nothing.
- Under load every model runs about twice as slow as alone, even with
  MediaPipe on the GPU. The cores are shared with MediaPipe, uc and the
  camera, and a pool thread that gets interrupted makes the others wait.
- Why no tip gets through: a box arrives prep + sise ≈ 140 ms after its
  frame, and the 170 ms rule leaves uc about 30 ms per sise result. The
  filter needs 3 tips over 100 ms with gaps ≤ 70 ms, so it never passes. A
  steady tip needs prep + sise plus the sise period to stay under 170 ms,
  i.e. about 70 ms at 10 Hz.
- FP16 against the references (steps 7 and 8, worst case vs. limit):
  - sise score 0.0021 / 0.01
  - uc score 0.0018 / 0.01
  - tip 0.13 px / 0.5
  - step 8 tip 0.84 px / 1.0 (FP32: 0.0004)
  - step 8 score 0.0066 / 0.05

  FP16 is not the default.

## GPU, FP16 and the box limit (2026-12-26, device build, camera at 60 fps)

- **sise does not run on the GPU on the test phone.** The MindSpore build has
  OpenCL, and `libOpenCL.so` loads.
  - GPU only (`--es sise_dev gpu_only`): the build fails, because sise has ops
    with no OpenCL kernel (Split with 3 outputs, MatMul with a transposed
    input, StridedSlice with fewer than 4 inputs).
  - GPU with CPU fallback (`gpu`): the build succeeds (first load 1.2-1.3 s),
    but the first predict fails with `Create OpenCL shared memory failed ...
    Out of host memory` (IMG_to_BUF between subgraphs), with FP32 and FP16.
- **FP16 on both models** (`--ez sise_fp16 true --ez uc_fp16 true`):
  - Steps 7 and 8 pass; the worst case is step 8 at 0.84 px vs 1.0.
  - In 30 s steady in the drop pose, 5.5 tips passed per second and the
    longest gap was 1.3 s.
- **FP16 plus the box limit experiment** (`--ei box_age_ms`, logged as
  EXPERIMENT; FROZEN stays at 170):
  - 200 ms: 10.9/s and a longest gap of 0.53 s in one run, but only 1.1/s
    and 4.2/s in two repeat runs (gaps 4.6 s and 2.5 s).
  - 225 ms: 10.4/s, longest gap 1.1 s.
  - No passed tip was found outside sise's later box of the same moment
    (TipPlaceCheck, the box grown by 0.1 of its side), including while the
    bottle moved fast: 0 of 29-146 checked per run.
- **Not steady in any setup.** The rate changes a lot from run to run, with
  most tips held as "settling". The eye rule also drops a large share of the
  passed tips (`far_from_eye`, up to half).
- **Heat:** the battery went from 29 to 40 °C over the session, and the
  thermal status stayed 0.
- **Defaults are unchanged:** FP32, CPU, 170 ms.

## Defaults changed after the final test (2026-12-26)

These three app values were changed **after the final test (test_02)**, at
the project owner's request. FROZEN.json is unchanged.

1. **FP16 for sise and uc** (`TipPipeline.Options`). Reference steps 1-8
   pass on the phone; the worst case is step 8 at 0.84 px vs 1.0.
2. **A 300 ms box age limit**, an app setting
   (`TipPipeline.APP_MAX_BOX_AGE_MS`; FROZEN's max_box_age_ms stays 170).
   The rule that a newer "no bottle" result drops the box stays: on the PC
   sise misses fewer than 1% of frames.
3. **The eye rule at 100 mm instead of 60** (`TipFilterSettings.eyeMaxDistanceMm`,
   still `--ef tf_eye_mm`). A tip this rule drops reaches the state machine
   as "no tip", so at 60 mm the app could say BOTTLE_NOT_VISIBLE in SETUP
   while the bottle approached. Correctly aimed tips on a PC video were at
   35 mm median and 42 mm p95.

## Pairing a face frame with its tip

`MainActivity.process()` used to look the tip up as soon as the face frame
came, before the uc result of that moment existed. Now each face frame
waits in `FacePairQueue` (session thread, no thread blocks) until a uc
result for its time or later has arrived. Results without a box come at
once, at 60/s. After 100 ms (`PAIR_MAX_WAIT_NS`) the frame goes on without a
tip. The pairing limit stays one MediaPipe period (33 ms). Frames keep their
order and none is dropped; without the models nothing waits. The on-screen
stale limit grew by the same 100 ms.

## Logging (IsabetTip "sum", IsabetTipRaw "raw")

- `guided`: the main number, tips that reach the guidance (paired with a
  face frame and inside the eye rule). `paired` counts paired tips before the
  eye rule. `guided_t` holds their times, for the gaps.
- `eye_mm`: the tip-to-eye distance of every paired tip.
- `box_time`: every camera frame counted by where the box stood, so these
  are shares of time:
  - `usable`
  - `no_bottle`: sise's newest result found no bottle
  - `none_yet`
  - `old_sise_running`: the box is too old and sise is busy on a newer frame
  - `old_sise_late`: the box is too old and no newer run is under way

  The old "usable box share of uc offers" was biased, because tries
  without a box return at once.
- `pair_timeouts` / `pair_max_held`: from the pairing queue.

## Aim log, non-square sise, speed switches (2026-12-26)

- **`aim` line (IsabetRun)** for every tip that reaches the guidance, with
  the same eye and scale as `GuidanceMachine.aiming` (`aimInfo`):
  - signed `dx_mm` (tip.x - eye.x, frame x to the right) and `gap_mm`
    (eye.y - tip.y; below the eye is < 0);
  - `dist_mm`, and `eye_mm` from the eye rule;
  - `roll_deg`, the phone's sideways tilt from the gravity sensor (0 upright;
    drops fall along gravity, the rules use image axes);
  - `eye_off_px` / `eye_off_mm`, the eye's horizontal distance from the
    frame centre;
  - `cause`: `dx`, `below` or `too_close` when the frame trips an aim rule;
  - `alert`: the alert started on that frame.
- **demo.json:** the aim tolerance is 8 mm in the demo; rules.json stays 5.
- **Non-square sise input:** `Letterbox(frameW, frameH, inW, inH)`, and
  `TipChain(siseW, siseH)`. The app reads sise's size from the model's input
  shape [1, 3, H, W], and the decoder takes N = output size / 5 (8400 for
  640 x 640, 5040 for 640 x 384). For a portrait 720 x 1280 frame, 384 wide
  x 640 high is the 640 letterbox without its grey side bands (TipNonSquareTest
  checks that the pixels are identical).
- **Switches** (off by default):
  - `--es sise_cores 4,5,6,7` / `--es uc_cores 0,1,2,3` (MindSpore
    setThreadAffinity);
  - `--ef mp_hz 20`, the MediaPipe rate;
  - `--es delegate gpu`, MediaPipe on the GPU.
- **sise threads, FP16, no camera** (median ms, 100 runs, battery 32.5 °C
  throughout):

  | threads | 3 | 4 | 5 | 6 | 8 |
  |---|---|---|---|---|---|
  | ms | 47.1 | 37.7 | 44.9 | 44.8 | 43.7 |

  4 stays the default.

## Speed series and MediaPipe on the GPU (2026-12-26)

Bottle held over the eye, 30 s after AIMING starts, battery under 36 °C at
each start. guided/s: tips that reach the guidance per second; gap: the
longest time without one.

| run | setup | guided/s | gap ms | face/s | sise ms | uc ms | MediaPipe ms | battery °C |
|---|---|---|---|---|---|---|---|---|
| a | current (MediaPipe CPU) | 24.5 | 948 | 25.5 | 106 | 35 | 26 | 26.7 → 26.8 |
| b | sise cores 4-7, uc cores 0-1 | 2.7 | 2479 | 20.1 | 86 | 71 | 36 | 28.1 → 29.1 |
| c | MediaPipe 20 Hz | 17.8 | 166 | 17.9 | 98 | 32 | 38 | 30.1 → 30.9 |
| d | MediaPipe GPU | 25.3 | 67 | 25.3 | 98 | 34 | 27 | 30.9 → 32.1 |
| e | MediaPipe GPU (again; b and c did not help) | 24.3 | 200 | 24.4 | 100 | 34 | 29 | 32.7 → 32.4 |
| f | current again | 22.7 | 1198 | 24.9 | 115 | 37 | 27 | 32.5 → 33.8 |

- b: uc on the slow cores takes 71 ms, longer than the tip filter's 70 ms
  gap, so most tips are held.
- c: fewer face frames, so fewer guided tips.
- d/e vs a/f: the rate is within noise, but both GPU runs had no gap over
  500 ms and both CPU runs had 1-2 gaps near or over 1 s. sise is a little
  faster with MediaPipe off the CPU.
- **Default is now the GPU delegate** (falls back to CPU if it fails).
- Two full runs to the result screen with the GPU default: CALIBRATION ->
  SETUP -> AIMING -> DAMLA -> EYE_CLOSED -> RESULT. No crash, freeze or
  stuck step; the tip was there in every AIMING frame but a few (longest
  gap 67 and 217 ms). Result: right eye, 1 drop, eye closed 8.8 / 8.7 s,
  entered eye "unsure" (no event model on Android yet, the safe answer).

## sise 640 x 384 (2026-12-26)

The same sise weights with a 640 x 384 input (high x wide): the 640
letterbox without its grey side bands, for portrait 9:16 frames only. It is
an experiment next to the frozen 640 x 640 one, not in FROZEN.json; its
package (models/sise_640x384, README_384.md) carries its own SHA256SUMS and
references. On the PC it was slightly worse on some close, tilted bottles
(test_01: right tip 673/696 vs 679/696 at 10 Hz).

- Phone, FP16, no camera: reference steps 1 to 8 pass (7: sise score
  0.0021, uc score 0.0037, tip 0.15 px; 8: tip 0.58 px, score 0.0062).
  sise 17.4 ms vs 38.6 ms for 640 x 640 (4 threads, 100 runs).
- Phone with the camera, 30 s of aiming each, MediaPipe on the GPU. Missed
  bottles: sise runs without a bottle (bottle_hz vs sise_hz). Wrong place:
  tips outside sise's later box of the same moment.

  | run | sise | pose | guided/s | gap ms | sise ms | box age ms | missed | wrong place | battery °C |
  |---|---|---|---|---|---|---|---|---|---|
  | 1 | 640x640 | over the eye | 24.3 | 516 | 100 | 150 | 0 | 0/398 | 31.0 → 30.7 |
  | 2 | 640x384 | over the eye | 25.0 | 216 | 70 | 117 | 0 | 0/435 | 31.2 → 32.5 |
  | 3 | 640x640 | over the eye | 24.4 | 67 | 100 | 150 | 0 | 0/381 | 33.1 → 33.6 |
  | 4 | 640x384 | over the eye | 25.4 | 67 | 68 | 117 | 0 | 0/452 | 33.7 → 33.5 |
  | 5 | 640x640 | close (~2 cm), tilted ~45° | 21.9 | 1098 | 112 | 167 | 0 | 0/310 | 34.2 → 34.4 |
  | 6 | 640x384 | close (~2 cm), tilted ~45° | 24.2 | 100 | 75 | 117 | 0 | 0/420 | 34.4 → 35.1 |

- **Default is now 640 x 384**: faster (sise about 30 ms less, boxes about
  35 ms younger), no worse in the close, tilted pose here. One person, one
  session: the PC's close, tilted failures (the box on the bottle's body
  only) did not show, which does not mean they cannot. `--es sise 640`
  goes back to the frozen one. On a frame that is not portrait 9:16 the app
  swaps in the frozen 640 x 640 sise on the first frame and logs it
  (IsabetTip; `SiseInput`).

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
