# Isabet

**Isabet watches you put in eye drops through a phone's front camera and guides you by voice.**

Putting in eye drops alone is awkward: your head is tilted back, you cannot see the bottle
tip, and you cannot tell whether it is above your eye. Isabet is for people who use eye drops
without a helper, including older users. It speaks one short instruction at a time (in
Turkish), such as "Tilt your head back a little more" or "The bottle tip is not right above
your eye". Camera frames are processed on the device.

> Isabet is a competition prototype. It is **not a medical device**, makes no health claims,
> and does not replace advice from a doctor or pharmacist.

## How it works

```mermaid
flowchart LR
    A[Front camera] --> B[Face tracking<br/>eyes, head angle, distance]
    A --> C[Find the bottle] --> D[Find its tip<br/>in a crop around the bottle]
    B --> E[Guidance<br/>step-by-step rules]
    D --> E --> F[Voice alerts]
```

1. **Camera:** the phone's front camera, on a stand facing the user.
2. **Face tracking:** MediaPipe Face Landmarker finds the eyes. From them we compute head
   tilt, distance to the camera and whether the eye is closed.
3. **Bottle:** a small detector finds the eye drop bottle in the whole frame, about 10 times a second.
4. **Tip:** a second detector looks only at a crop around the bottle and finds the tip.
5. **Guidance and voice:** a state machine goes through calibration, setup, aiming, drop and
   eye closed, and plays the matching recorded alert. A tip too close to the eye interrupts other alerts.

The PC and Android versions read the same rules, alert texts and sounds from `shared/`, and
both are tested against the same scenarios.

### What works today

| Part | Status |
| --- | --- |
| Face tracking, measurements, guidance and voice, on PC and Android | On `main` |
| Results API on Huawei Cloud | On `main`, deployed |
| Sending results from the app to that API | On `main`. Off until an API key is put on the phone |
| Real bottle and tip detection, on the phone and the PC | On `main` (the model files are not public) |
| Detecting the drop itself | In the demo build ([PR #79](https://github.com/neritantan/isabet/pull/79), not merged yet) the app detects a falling drop by itself; the DAMLA ("drop") button stays as a backup. On `main` the user presses the button |

**Two Android apps** are built from the same code and can be installed side by side. They differ only in the screen:

- **modern** ("İsabet") is the main app, with the screen made for users.
- **classic** ("İsabet Test") is the technical screen, with boxes, eye lines and numbers.

### Automatic drop detection

The demo build ([PR #79](https://github.com/neritantan/isabet/pull/79), not merged yet) detects a
falling drop by itself, without a trained model: a drop that was under the bottle tip is gone, and
something starts to fall. The DAMLA ("drop") button stays as a backup; a press and a camera report
on the same drop count as one drop.

| Test | Drops found | False alarms |
| --- | --- | --- |
| Recorded test, made after the method was frozen and run once | 20 of 20 | 0 in 2 minutes without drops |
| Live on the phone | 10 of 10 | 0 in 2 minutes without drops |
| Full sessions on the phone, start to result | 4 of 4 | nothing reported in a 2-minute session without a drop |

- A drop is reported about 0.4 s after it lets go of the tip, 0.6 s at most in the live test.
- An earlier version found 14 of 20 drops, with 1 false alarm. The final version was developed after that test.
- All tests are from one person and one phone, with the camera at 60 fps and the drops put on the cheek
  or the closed eyelid.

It sees that a drop fell; it cannot tell whether the drop went into the eye.

## Huawei technologies

- **MindSpore Lite 2.11.0, on the phone.** It runs the bottle and tip detectors on the
  phone's CPU, from models converted to MindSpore Lite's `.ms` format.
- **Huawei Cloud Flexus L.** One small server hosts our HTTPS results API
  ([`cloud/api`](cloud/api)).
- **Huawei Cloud OBS.** A private bucket where the API stores session results and from which it
  can offer model updates through short-lived links.

The first result sent from a real phone through the Flexus server to OBS was verified on
26 December 2026.

The API accepts only a session summary (counts, times, flags) and a random device ID, never
images or video. The app sends this summary after each session, but only if an
[API key has been put on the phone](docs/notes/android-cloud-client.md). Without a key it sends nothing.

## Test result

We ran the bottle and tip detectors on `test_02`, a recorded video kept aside as the final
test. We marked the tip by hand in 61 frames of 1080x1920 pixels and tried each one with a bottle
box that was 0, 1 and 2 frames old, which gives 183 attempts. The attempts are not independent
of each other, so they should not be counted as 183 separate samples.

| Measure | Result |
| --- | --- |
| Tip found in the right place | **160 / 183 (87.4%)** |
| Tip shown in a wrong place | 6 / 183 |
| Median error, the 160 correct attempts | 2.3 px |
| Median error, all 166 attempts where a tip was shown | 2.4 px |

| Direction of the tip | Found in the right place |
| --- | --- |
| Down | 106 / 108 (98.1%) |
| Sideways | 27 / 39 (69.2%) |
| Up | 27 / 36 (75.0%) |

**"Right place"** means the predicted tip is within 25% of the bottle box's shorter side, or
15 px if that is larger, of the hand-marked tip. On `test_02` the median limit was 25.6 px. The
bottle box came from the model, and if the bottle was not found, the tip counted as missed.

`test_02` was filmed 3 days after the last training recording and after the models were frozen,
with the same person, the same phone model and the same bottle as in training. The detectors have
never been tried on another bottle.

**Read this with care:** one person, one bottle (same bottle as in training), one phone model; without the wrong-tip filter
that was added later. It measures finding the tip in the image, not whether a drop lands in the eye.

### The app's settings differ from the test

**The 87.4% was not measured with the settings the app uses.** These were changed or added after the final test:

| Setting | In the app |
| --- | --- |
| Number format of both models | FP16 (16-bit) |
| Input of the bottle model | 640x384, with the same weights as the 640x640 model |
| How long a bottle box may be used | 300 ms (170 ms in the frozen test settings) |
| Wrong-tip filter | On (the test had none) |
| Largest tip-to-eye distance for aiming guidance | 100 mm (first set to 60 mm) |

The filter was added because the final test showed some wrong tips. It uses a tip only after it has
been consistent for 100 ms, and rejects sudden jumps and tips outside the bottle box. We have not
measured how many wrong tips it stops on the phone.

### Speed on the phone

Short trials with these settings: **one phone (Xiaomi 2506BPN68G), one person, one session**, 30 seconds of aiming each,
with the camera at 60 fps. Times are medians.

| Trial | Bottle model | Tips reaching the guidance | Longest gap without a tip |
| --- | --- | --- | --- |
| Bottle over the eye | 70 ms | 25.0 per second | 216 ms |
| Bottle over the eye, repeated | 68 ms | 25.4 per second | 67 ms |
| Bottle about 2 cm away, tilted about 45° | 75 ms | 24.2 per second | 100 ms |

These trials show speed, not accuracy: the tips were not compared with hand-marked ones.
Details and other settings: [docs/notes/android-real-tip.md](docs/notes/android-real-tip.md).

## Limits and next steps

**Limits**

- The test is small (see above). Other people and phones are not tested, and lighting has not been tested systematically.
- In one phone trial with strong light behind the user, the tip was found less often. The cause has not been isolated: the bottle model also ran slower at that moment.
- **Only one bottle:** the test used the same bottle as in training. No other bottle has been tried.
- Accuracy with the app's settings is not measured. Speed was measured only in short trials on one phone.
- Automatic drop detection is only in the demo build (PR #79, not merged yet). All its tests are from one person and one phone, with drops on the cheek or the closed eyelid. Its speed over long use has not been measured.
- The app sees that a drop fell; it cannot tell whether the drop went into the eye.
- **Weak spot:** tips pointing sideways or up are found less often than tips pointing down (69.2% and 75.0%, against 98.1%).
- The tip can be missed when it points straight at the camera (not covered by the final test).
- The bottle can be missed when it is very close to the camera.
- Face tracking can be lost for a moment when the head is tilted far back.
- Tip-to-eye distance is estimated from a flat image, so depth is not measured.
- The Android build uses a 10-second demo timer for keeping the eye closed; the standard rules use 120 seconds.

**Next steps**

1. Measure accuracy on the phone with the app's settings, including the wrong-tip filter.
2. Review and merge automatic drop detection (PR #79), and measure its speed over long use on the phone.
3. Test with more people, bottles, phones and lighting.
4. Replace the synthetic voice with human recordings.

## Repository layout

| Folder | Contents |
| --- | --- |
| [`app/`](app) | PC version and evaluation code (Python) |
| [`mobile/`](mobile) | Android version (Kotlin): `core` is the guidance logic, `app` the camera and the two apps' screens |
| [`cloud/`](cloud) | Results API (`api`) and server setup (`deploy`) |
| [`shared/`](shared) | Rules, alert texts, sounds, data formats and test scenarios used by all parts |
| [`tools/`](tools) | Reports and helper scripts |
| [`docs/`](docs) | [Plan](docs/plan.md), [demo checklist](docs/demo.md), [cloud guide](docs/cloud.md), notes |

Recordings and trained models are not in this repository.

## Quick setup

**PC** (developed on Ubuntu 24.04; needs [uv](https://docs.astral.sh/uv/), `make`, `curl`, `ffmpeg` and `libportaudio2`)

```bash
export ISABET_DATA="$HOME/isabet-data"   # models and outputs go here
make setup                               # packages and the face model
make check                               # all checks and tests, no camera needed
make run-file VIDEO=/path/to/video.mp4   # face tracking and guidance on a video, no tip model
```

**Android** (needs JDK 21, the Android SDK and a phone with Android 9 or later; run `make setup` first)

```bash
make android                              # tests and debug APKs of both apps
cd mobile
./gradlew :app:assembleModernDevice       # the main app, "İsabet"
./gradlew :app:assembleClassicDevice      # the technical app, "İsabet Test"
adb install -r app/build/outputs/apk/modern/device/app-modern-device.apk
adb install -r app/build/outputs/apk/classic/device/app-classic-device.apk
```

Use these `device` builds on the phone. With the tip models inside, a debug build closes as soon as
they load, because of a [bug in MindSpore Lite](docs/notes/android-real-tip.md#mindspore-jni-bug-and-the-device-build).
Only one of the two apps can use the camera at a time, and each needs its own API key. More:
[docs/notes/android-two-apps.md](docs/notes/android-two-apps.md).

The build takes the bottle and tip models from `$ISABET_DATA/models`. They are not public.
Without them the app runs but cannot find the tip.

**Cloud** (tests run locally, no cloud account needed)

```bash
uv run --project cloud/api --locked pytest cloud/api/tests
```

To deploy on a Flexus L server with an OBS bucket, follow [docs/cloud.md](docs/cloud.md).

## Licences and credits

Our own code is licensed under the [GNU AGPL-3.0](LICENSE). That does not cover the Turkish sounds
(CC BY-NC-SA 4.0) or the other third-party parts, which keep their own licences:

| Part | Used for | Licence |
| --- | --- | --- |
| [Ultralytics YOLO](https://github.com/ultralytics/ultralytics) | Base model (YOLO26n) and training of the bottle and tip detectors | [AGPL-3.0](https://github.com/ultralytics/ultralytics/blob/main/LICENSE), or a paid enterprise licence |
| [MediaPipe](https://github.com/google-ai-edge/mediapipe) and its [Face Landmarker model](https://huggingface.co/litert-community/MediaPipe-FaceLandmarker) | Face tracking | [Apache-2.0](https://github.com/google-ai-edge/mediapipe/blob/master/LICENSE) |
| [MindSpore Lite](https://github.com/mindspore-ai/mindspore-lite) | Running the bottle and tip detectors on the phone | Apache-2.0 |
| [OpenCV](https://github.com/opencv/opencv) | Finding the falling drop. In the app: the library itself (`org.opencv:opencv` 5.1.0, arm64-v8a). In `mobile/core`: DIS optical flow ported to Kotlin (`drop/Flow.kt`), used when the library does not load | [Apache-2.0](https://github.com/opencv/opencv/blob/5.x/LICENSE); the ported files carry a BSD notice, kept in `Flow.kt` |
| [Nunito](https://github.com/googlefonts/nunito) | Digits in the modern app | [SIL OFL 1.1](mobile/app/src/modern/assets/fonts/OFL-Nunito.txt) |
| [Atkinson Hyperlegible Next](https://github.com/googlefonts/atkinson-hyperlegible-next) | Text in the modern app | [SIL OFL 1.1](mobile/app/src/modern/assets/fonts/OFL-AtkinsonHyperlegibleNext.txt) |
| [CoTracker3](https://github.com/facebookresearch/co-tracker) (Meta) | Carrying hand-clicked tip labels across training frames (`cotracker3_offline`) | Mostly [CC BY-NC 4.0](https://github.com/facebookresearch/co-tracker/blob/main/LICENSE.md), non-commercial |
| [SAM 2.1](https://github.com/facebookresearch/sam2) (Meta) | Tracking the bottle box between clicks; its output was used to train both detectors (`sam2.1_b.pt`) | [Apache-2.0](https://github.com/facebookresearch/sam2/blob/main/LICENSE) |
| Turkish sounds in `shared/audio/tr/` | Voice alerts | [CC BY-NC-SA 4.0](https://creativecommons.org/licenses/by-nc-sa/4.0/), non-commercial |
| [Eyedrop Bottle Project](https://universe.roboflow.com/eyedrop-identification-android-app-nz8zn/eyedrop-bottle-project) v4 by Eyedrop Identification Android App, Roboflow Universe | Training the bottle detector. **Changed by us:** 8 medicine classes were merged into one "bottle" class | [CC BY 4.0](https://creativecommons.org/licenses/by/4.0/) |
| [Drip Infusion V2](https://universe.roboflow.com/andika-rizaldy/drip-infusion-v2) v2 by Andika Rizaldy, Roboflow Universe | Training the tip detector. **Changed by us:** we made the tip labels | [CC BY 4.0](https://creativecommons.org/licenses/by/4.0/) |

**How the detectors were trained.** Each step started from the best checkpoint (`best.pt`) of the one before:

- **Bottle:** `yolo26n.pt` → Eyedrop Bottle Project v4 (640 px, 60 epochs) → our own videos (43 epochs, best: 18th)
- **Tip:** `yolo26n.pt` → crops from Drip Infusion V2 v2 (320 px, 88 epochs, best: 58th) → crops from our own videos (34 epochs, best: 9th)

The Turkish sounds were made with Piper TTS from the voice `tr_TR-dfki-medium`, trained on
DFKI OT Data, Copyright 2009 DFKI GmbH. Details: [`shared/audio/README.md`](shared/audio/README.md).
