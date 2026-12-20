# Android camera frame rate and the analysis pipeline

Measured on the test phone (Xiaomi 2506BPN68G, MediaTek MT6991, Android 17,
8 CPUs: 4 × 2.4 GHz, 3 × 3.3 GHz, 1 × 3.73 GHz), front camera (id 1), no NPU.
All numbers come from `tools/android_bench.sh` runs (debug `BenchActivity`)
summarised by `tools/android_bench_report.py`; raw logs and CSVs are under
`$ISABET_DATA/derived/android_bench/` (never in the repo). Medians and p95 are
taken after a 5 s warm-up. The gallery app was force-stopped before the final
runs: in the background it kept user CPU at 81–93 % and slowed MediaPipe.

The code on main has the CameraX backend only. The Camera2 backend (normal
session and constrained high-speed), its GL readback and the JNI code (EGLImage
import, CPU pinning) that the Camera2 rows below were measured with are on the
branch `exp/camera2-highspeed`, not merged.

## What the camera can do

- Advertised: AE target ranges only up to [30, 30], 30 fps at every size;
  constrained high-speed 1280x720 and 1920x1080 at [120, 120], batch 4.
- Delivered anyway: a normal session with AE range [60, 60] gives 60.1 fps,
  [120, 120] gives 120.1 fps with no gaps (camera only). Exposure is capped by
  the frame time, so ISO rises (about 4500 at 30, 5400 at 60, 8250 at 120 in
  the same room) and the image is noisier.
- High-speed sessions take only preview or video-encoder surfaces: a YUV
  ImageReader is refused; a preview-only session runs at 30. A PRIVATE
  ImageReader with `USAGE_VIDEO_ENCODE | USAGE_GPU_SAMPLED_IMAGE`, its buffers
  imported to GL as EGLImages (`HwBufferImporter`, JNI), delivers 113–118 fps,
  but only once images are acquired on their own thread and handed to the GL
  thread (acquiring on the GL thread got 2 of every 4 frames; why is not proven).

## Results (720x1280 upright RGBA, full pipeline)

MediaPipe FaceLandmarker (CPU, VIDEO mode) at ~30 Hz on its own thread; a
per-frame crop model (stand-in, below) on another thread at the camera rate.
ADPF performance hint on for both. Latency = sensor timestamp → result.

| Backend, mode | Delivered fps | MediaPipe ms (p95), Hz | Crop ms (p95), share of frames | Latency MP / crop ms | Kept up |
| --- | --- | --- | --- | --- | --- |
| CameraX, 30 | 30.0 | 16.8 (19.4), 29.9 | 8.4 (10.5), 100 % | 77 / 69 | yes |
| Camera2, 30 | 30.1 | 16.2 (19.0), 30.0 | 8.3 (10.2), 100 % | 154 / 147 ¹ | yes |
| CameraX, 60 | 60.1 | 18.4 (22.9), 28.9 | 8.9 (11.9), 100 % | 63 / 54 | **yes** |
| Camera2, 60 | 60.1 | 20.0 (25.0), 28.9 | 9.5 (13.5), 100 % | 99 / 89 | yes |
| CameraX, 120 ² | 110.8 | 37.5 (52.9), 18.8 | 11.0 (17.4), 70 % | 78 / 55 | no |
| Camera2 normal, 120 ² | 109.1 | 40.1 (63.9), 17.5 | 11.4 (18.9), 67 % | 97 / 74 | no |
| Camera2 high-speed, 120 ² | 113.4 | 22.6 (28.7), 27.0 | 7.0 (11.0), 76 % | 84 / 69 | no |

¹ GL readback with two PBOs costs one frame; synchronous readback: 119 / 112 ms.
Camera2 also adds about 5.9 ms per frame to fetch (GL draw + readback) against
0.4 ms for CameraX's copy, and its frames arrive later (78 ms vs 38 ms at 60).
² Crop model with 3 threads (2 elsewhere). At 120 fps the camera alone keeps
120, but copying/reading back every frame plus the two models overload the CPU:
MediaPipe slows to 38–40 ms and the crop step can take only about 70 % of frames.

**Recommended default: CameraX at 60 fps, falling back to 30.** It is the
highest rate at which MediaPipe stays near 30 Hz and the per-frame step sees
every frame, with the lowest latency. 120 is possible on this phone but does not
keep up with a per-frame model of this size; revisit with a lighter crop model.

## Per-frame cost and tuning

- Bitmap round-trips are gone: frames are one pooled direct RGBA buffer, copied
  once from the camera (0.4 ms at 720x1280) and fed to MediaPipe with
  `ByteBufferImageBuilder`; the crop is read from it in bulk rows (prep 0.14–0.3
  ms, was 14.8 ms with per-pixel reads).
- MediaPipe threads, camera off, back to back: default 10.8 ms, 1 thread 21.6,
  2 → 16.1, 4 → 14.8, 6 → 14.2; XNNPACK on/off no difference. Live, the default
  is best. The ADPF hint (`PerformanceHintManager`, actual durations reported)
  helps most: CameraX 30, MediaPipe only, 19.6 → 16.4 ms median, p95 27.5 →
  19.7. Pinning to the big cores adds nothing (16.4 with both).
- GPU delegate, measured again: 21.7 ms back to back (CPU 10.8); live at 60 fps
  22.0 ms at 26.8 Hz (CPU 18.4 at 28.9). CPU stays the default.
- Crop step: at 60 fps CameraX frames arrive bunched (sensor 16.6 ms apart,
  arrival sometimes 9 ms), so "drop when busy" skipped 4 %. A one-frame mailbox
  (the newest frame waits, never a longer queue) brings it to 100 %. ORT
  spinning off made it slower (21 ms vs 11 at 120 fps); XNNPACK EP not better.
- App, live at 60 fps: MediaPipe 20.8 ms; result + pixels for the session
  1.6 ms; session (measures + fake-marker tip + state machine) 15.7 ms; overlay
  drawing 0.1 ms. The fake marker is 54 ms on a 720x1280 frame, so the session
  gets every second pixel (360x640): the session runs at 29.6 Hz (17.7 before).

## Stand-in crop model

`tools/make_standin_model.py` writes an untrained YOLOv8n-like ONNX model
(C2f backbone and heads, no neck; lighter than YOLOv8n) to
`$ISABET_DATA/models/standin/`. Input 160 (121 MMAC) on a 320 px crop around the
eyes: 7.1 ms with 2 threads, 5.1 with 4, camera off. Input 320: 24.9 / 16.5 ms,
too slow for 60 fps. ONNX Runtime is a debug-only dependency until a real model
exists.

## Timestamps, not frame counts

`:core` times everything from `t_ms` (windows, persistence, cooldowns, eye
closed time); the frame index `i` is only a label and the key of scripted
events. The app gives `:core` sensor timestamps. `RateIndependenceTest` feeds
every shared scenario at 2x and 4x its frame rate and gets the same states,
alerts and result (times within one original frame interval). On the phone the
same build at 60 and forced to 30 (`--es fps 30`) went through the same states
in the same order with the same alert types.

## Building

No NDK or CMake is needed (the JNI code is on `exp/camera2-highspeed`, which
needs NDK 30.0.16248370 and CMake 4.1.2). ONNX Runtime is packed for arm64-v8a
only: debug APK 248.0 MB → 133.5 MB (clean builds); release 92.4 MB (no ONNX
Runtime).

## Sources

- CameraX 1.5 (frame rate in `SessionConfig`, high-speed):
  android-developers.googleblog.com/2025/11/introducing-camerax-15-powerful-video.html
- `CameraConstrainedHighSpeedCaptureSession` reference (allowed outputs, batches)
  and `SessionConfiguration.SESSION_HIGH_SPEED`
- MediaPipe Face Landmarker Android guide (`MediaImageBuilder`,
  `ByteBufferImageBuilder`, running modes)
- `HardwareBuffer` reference (`USAGE_GPU_SAMPLED_IMAGE`, EGL import)
- ONNX Runtime XNNPACK execution provider docs (intra-op threads)
- Android Dynamic Performance Framework (`PerformanceHintManager`)
