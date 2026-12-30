# Android: the gone finder, a second way to find drops

A second drop finder next to the one in use (`DropFinder`). It needs no trained
model. In trial mode it runs when asked for and only writes to the log. Outside trial
mode it would send DROP if `AUTOMATIC_DROP` were on; that stays `false`, so today it
sends nothing.

**Do not merge or switch over before the exam.** The method is measured once on a
recording that did not exist when it was made. Until then every number about how many
drops it finds comes from the recordings it was made with. Before the exam it is
compared with another method, so the one that gets frozen for it may still change.

It takes the place of the trace finder (version 1), which needed trained weights and
failed its exam.

## How it works

A drop is reported when two things happen at the same moment:

1. **Gone.** Something the size of a drop was right under the nozzle just before and is
   not there just after.
2. **The trace.** At that moment something faint starts down a free-fall path. What
   changed against both neighbour frames is added up along the path.

- Reference: `app/src/isabet/events/drop_gone.py`, version 2, frozen on 2026-12-30
  together with its constants (`docs/notes/drop-gone.md`). If the port differs from it,
  the port is wrong.
- Port: `mobile/core/.../core/drop/`: `GoneFinder`, `GoneLook` (the first check),
  `TraceImages` (the changes in a frame), `Falls` (the paths). The motion between frames
  comes from the same `Background` as in `DropFinder`: OpenCV, or Kotlin when the
  library does not load.
- **When the report comes:** 0.2 s after the release at the earliest, since the frames
  after it are needed; with the delay of the tip, some 0.3 s. When AIMING ends in
  between, what is still open is decided with the frames there are.
- **No tip after the drop:** when the bottle leaves the picture, the frames without a
  tip serve as the timer (`onNoTip`). The decision is the same, only in time.

## From a drop to a DROP event (off)

Only with `AUTOMATIC_DROP`, never in trial mode:

- `DropGate` counts a drop when the session was in AIMING **at the release**,
  whatever it is in by the time of the report. A button press between the release
  and the report, or within `drop.window_ms` of either, is the same drop.
  A press before the session's first AIMING is not remembered: the session ignores
  it, so it must not hide a drop that falls soon after.
- `GuidanceRun` sends the event with the next frame and gives it that frame's time,
  so the state machine's clock never goes back.
- When the face was lost for `face_lost.tolerance_ms` before the report, the session
  is back in SETUP. The DROP counts there at once, also without a face (contracts
  README, "Event kinds"); the button's does too. In the first SETUP of a session,
  before any AIMING, a DROP is ignored.

## Work per frame

- The first check is cheap and runs on every frame with a tip.
- The motion between frames is the costly step. It is worked out only for frames that a
  trace looks at, and a trace is only looked for where the first check says yes. Such
  frames come in runs, so a call works out no more of them than camera frames went by;
  the rest waits for the next call. This changes when a drop is reported, by some 0.1 s
  at most, and nothing else.
- `GoneFinder.prepare()` goes through all of it once on made-up strips before the
  session, because new code runs slowly at first.
- Target: p95 under 16 ms per camera frame on the phone under load. **Not measured
  on a phone yet.**

## On the phone

Trial mode, as for the other finder, with one more extra:

```bash
adb shell am start -S -n org.isabet.app.modern/org.isabet.app.MainActivity \
    --ez drop_trial true --es drop_finder gone
adb logcat -s IsabetDrop
```

- `drop_finder gone: it runs`: this finder, not the other one.
- `"kind":"gone"`: a drop. `release_ms` is when it was let go, `gone` the change under
  the tip against the change round it (more than 1.25), `score` that of the trace (more
  than 4.13).
- `"kind":"timing"`: one tip. `frame_ms` is its work per camera frame, as for the
  other finder; `traced` is how many frames of a trace were worked out, `work_ms`
  the work in all.

`GoneBenchActivity` (modern debug and device builds) does the same without the
camera: it plays the drawn strips of `gone_fixture.json`, then every recording on
the phone, in real time.

```bash
D=/sdcard/Android/data/org.isabet.app.modern/files
adb push mobile/core/src/test/resources/gone_fixture.json $D/bench/
adb shell am start -S -n org.isabet.app.modern/org.isabet.app.GoneBenchActivity \
    --ei load 6 --es name gone_load
adb shell cat $D/bench/gone_load.gone.txt    # after "bench done" in the log
```

What to look for: `the same drops as in the file`, `over 16 ms` under 5% in both
`all tips` lines, and `tips skipped 0`. The second `all tips` line, the recordings,
is the one close to real use: in the drawn strips a drop hangs most of the time.

## Tests

- `GoneFixtureTest` (`:core`) against `gone_fixture.json`: drawn strips from
  `tools/make_gone_fixture.py`. No picture of a person is in it.
- `GoneRealStripsTest` (`:core`): real recordings against the frozen Python. Recordings
  and answers stay in `$ISABET_DATA/drop_gone`; without them the test is skipped.
