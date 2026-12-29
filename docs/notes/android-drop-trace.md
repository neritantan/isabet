# Android: the trace finder, a second way to find drops

A second drop finder next to the one in use (`DropFinder`). In trial mode it runs
when asked for and only writes to the log. Outside trial mode it would send DROP if
`AUTOMATIC_DROP` were on; that stays `false`, so today it sends nothing.

**Do not merge or switch over before the exam:** version 1 is measured once on a
recording that did not exist when it was made. Until then every number about how
many drops it finds comes from the recordings it was made with.

## How it works

1. **The sign.** A small network reads the length of the drop hanging from the
   nozzle in every frame with a known tip. The drop was there for 0.1 s and is
   gone a frame or two later: a sign.
2. **The trace.** Round that moment, what changed against both neighbour frames is
   added up along free-fall paths from the nozzle. A sign with a strong enough
   trace is a drop; a drop that was drawn back leaves none.

- Reference: `app/src/isabet/events/drop_trace.py`. It is version 1, frozen on
  2026-12-30 together with its constants and its weights. If the port differs from
  it, the port is wrong.
- Port: `mobile/core/.../core/drop/`: `TraceFinder`, `HangModel` (the network),
  `HangLook` (its picture), `TraceImages` (the changes in a frame). The motion
  between frames comes from the same `Background` as in `DropFinder`: OpenCV, or
  Kotlin when the library does not load.
- **The report is late:** a sign is over 0.5 s after its last frame, so a drop is
  reported about 0.7 s after it fell. When AIMING ends in between, the open sign is
  judged with the frames there are.
- **No tip after the drop:** when the bottle leaves the picture, the frames without
  a tip serve as the timer (`onNoTip`). The decision is the same, only in time.

## From a sign to a DROP event (off)

Only with `AUTOMATIC_DROP`, never in trial mode:

- `DropGate` counts a drop when the session was in AIMING **at the release**,
  whatever it is in by the time of the report. A button press between the release
  and the report, or within `drop.window_ms` of either, is the same drop.
- `DropInbox` gives the event the time of the frame it goes with, so the state
  machine's clock never goes back. The machine passes over a DROP in SETUP, where it
  is again when the face was lost for `face_lost.tolerance_ms`; the drop waits until
  it is out of there.
- **Open:** if the face or the bottle does not come back, the drop keeps waiting and
  the screen asks for the bottle again. The way out is a step from SETUP to DROP for
  a drop let go in AIMING. That changes the contract (Event kinds: AIMING -> DROP),
  so it is not done here. Settle it before switching `AUTOMATIC_DROP` on.

## The weights

`surum1.bin` (0.6 MB) was learned from recordings of a face and is a model file, so
it is not in git. Put it at `$ISABET_DATA/models/drop_trace/surum1.bin`; the build's
`stageDropModel` task copies it into the app and stops when its sha256 is not

    41cc2b7c0b0cdb23aa5beba25e89fe614a672c364c073c1c3a8e3168e802d48c

Without the file (CI) the app is built without this finder. The build for the phone,
as always: `cd mobile && ./gradlew :app:assembleModernDevice`.

## Work per frame

- Every frame with a tip: one picture of 40 x 30 px and two networks, about 8
  million multiplications.
- The trace needs the motion between frames, the costly step. It is worked out
  only for the 10 or so frames round a sign, one for every two camera frames, while
  the sign waits for its end. This changes when the work is done, not what comes
  out.
- `TraceFinder.prepare()` goes through all of it once on made-up strips before the
  session. New code runs slowly at first: without this the first drop of the bench
  was lost on a PC (one tip took 194 ms, four were skipped); with it, none.
- Target: p95 under 16 ms per camera frame on the phone under load. **Not measured
  on a phone yet.**

## On the phone

Trial mode, as for the other finder, with one more extra:

```bash
adb shell am start -S -n org.isabet.app.modern/org.isabet.app.MainActivity \
    --ez drop_trial true --es drop_finder trace
adb logcat -s IsabetDrop
```

- `drop_finder trace: drop/surum1.bin loaded`: it runs. An error line instead: the
  build has no weights, and no finder runs.
- `"kind":"sign"`: a hanging drop was gone. `drop` says whether it fell, `score` is
  that of the trace, `before` and `after` are its length (0 to 4).
- `"kind":"timing"`: one tip. `frame_ms` is its work per camera frame, as for the
  other finder; `traced` is how many frames of a trace were worked out, `work_ms`
  the work in all.

`TraceBenchActivity` (modern debug and device builds) does the same without the
camera: it plays the drawn strips of `trace_fixture.json`, then every recording on
the phone, in real time.

```bash
D=/sdcard/Android/data/org.isabet.app.modern/files
adb push mobile/core/src/test/resources/trace_fixture.json $D/bench/
adb shell am start -S -n org.isabet.app.modern/org.isabet.app.TraceBenchActivity \
    --ei load 6 --es name trace_load
adb shell cat $D/bench/trace_load.trace.txt    # after "bench done" in the log
```

What to look for: `the same signs as in the file`, `over 16 ms` under 5% in both
`all tips` lines, and `tips skipped 0`. The second `all tips` line, the recordings,
is the one close to real use: in the drawn strips a drop falls every second or two.

## Tests

- `TraceFixtureTest` (`:core`) against `trace_fixture.json`: drawn strips from
  `tools/make_trace_fixture.py`, with a small stand-in network fitted to drawings.
  No picture of a person and no weight of version 1 is in it.
- `TraceRealStripsTest` (`:core`): the weights of version 1 on real recordings
  against the frozen Python. Recordings and answers stay in
  `$ISABET_DATA/drop_trace`; without them the test is skipped.
