# Android: the gone finder, a second way to find drops

A second drop finder next to the one in use (`DropFinder`). It needs no trained
model. In trial mode it runs when asked for and only writes to the log. Outside trial
mode version 3 (below) sends DROP: `AUTOMATIC_DROP` is on since exam3 and the live
trial on the phone (branch `feat/automatic-drop-on`). The DAMLA button stays as a backup.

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

- **Too early to tell.** The finder needs the frames up to some 0.1 s after the release.
  When AIMING ends before that, the camera does not report the drop and only the button
  counts it.
- **An error in the finder**, on the drop thread or while the camera cuts a strip, turns
  automatic detection off until the next session (`drop finder failed` in the log).
  **A phone that cannot keep up** empties the queue and the finder starts afresh; what
  fell in between is not reported. In both cases camera, session and button go on: none
  of them waits for the drop thread. A crash inside a native library is not caught.
- The log (`IsabetDrop`) has one line per report: `automatic drop: ... DROP sent` or
  `not counted`.

**To turn it on**, one line in `GuidanceActivity.kt` (it holds for both flavors):

```kotlin
const val AUTOMATIC_DROP = true
```

```bash
(cd mobile && ./gradlew :app:assembleModernDevice)
adb install -r mobile/app/build/outputs/apk/modern/device/app-modern-device.apk
adb logcat -s IsabetDrop      # "drop_finder track: it runs" at the start
```

Start the app without `drop_trial`: trial mode never sends a DROP.

## Work per frame

In this order, the cheap steps first:

1. **The first check** (`GoneLook`), on every frame with a tip. A trace is only looked
   for where it says yes.
2. **A look** at each frame of such a trace (`TraceImages.still`). Where the
   surroundings of a pixel stand still, the motion makes no difference, and that is
   cheap to see. For the other pixels it gives the most and the least they can be, and
   so the most the frame can add to a trace.
3. **The motion** between a frame and a neighbour, the costly step. It is worked out
   only while the most a trace can add up to is still enough for a drop, first for the
   frame that adds most.

On the recordings so far this leaves 2,544 motions of 23,264, with the same decisions.

Traces are looked for in bursts, round each moment the first check says yes. So a call
begins no new step after 12 ms per camera frame that went by, by the clock, and leaves
the rest for the next one. **This changes when a drop is reported, and nothing else.**
Where head and hand move a lot, a report can come some 0.3 s later (an estimate, see
below); on a slower phone later still.

`GoneFinder.prepare()` goes through all of it once on made-up strips before the session,
because new code runs slowly at first.

**Target: p95 under 16 ms per camera frame on the phone under load. Not measured on a
phone yet.** An estimate, from the times on a PC and the 6 times longer that the same
code took on the phone under load (#67, #69), for the six phone recordings:

| | p95, ms per camera frame | Report later than at best |
|---|---|---|
| Recording with the most motion | 13.9 | median 83 ms, at most 333 ms |
| The other five | 1 to 12.4 | at most 50 ms |
| The first, on a phone 1.5 times slower | 18.6 | median 0.4 s, at most 1.3 s |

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
  other finder; `traced` is how many frames it looked at for a trace, `motions` how many
  motions it worked out for them, `work_ms` the work in all.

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
is the one close to real use: in the drawn strips a drop hangs most of the time. When
it takes longer than 16 ms, `GoneFinder.WORK_NS` is the number to lower; the drops then
come later, and `decided with the tip ... ms later` says by how much.

## Tests

- `GoneFixtureTest` (`:core`) against `gone_fixture.json`: drawn strips from
  `tools/make_gone_fixture.py`. No picture of a person is in it.
- `GoneRealStripsTest` (`:core`): real recordings against the frozen Python. Recordings
  and answers stay in `$ISABET_DATA/drop_gone`; without them the test is skipped.

## Version 3: the bottle is followed when there is no tip

`TrackedGoneFinder`, the port of `app/src/isabet/events/drop_gone_track.py`, frozen at
1126203 (`docs/notes/drop-gone.md`). Version 2 stays as it is inside it. It has not
passed an exam yet, so it runs in trial mode only. It is the one `AUTOMATIC_DROP` would
use.

- **Threads.** The camera thread only leaves the strip (`offer`). All else runs on the
  drop thread, in the order in which strips and tips came. The strips are its clock, so
  it gets no `onNoTip`, and a trial recording (`drop_record`) holds all it was given,
  in its order: the PC can repeat it.
- **Steps.** The work is cut into small steps: one match, one frame for version 2, one
  size of the check after a drop, one motion. A camera frame begins no new step after
  9 ms; what is left waits for the next frame.
- **Decisions do not depend on speed.** Each drop is judged by what was known when its
  last frame arrived (`Moment`), also when the work is done later. Tests cut the work at
  random places and get the same answers.
- **Too far behind.** With 1.5 s of frames waiting it starts afresh and counts that
  (`restarts`).
- **Matching** uses whole numbers only (`Correlation`), so every implementation gives
  the same sums and the followed tips are the same as Python's to the last bit.
  - On the phone the sums come from OpenCV's 64-bit Fourier transform
    (`OpenCvCorrelation`), rounded. Before rounding they are off by some 1e-8 at most.
    `matchTemplate` works in 32 bits and was off by whole units in the worst case, so it
    is not used.
  - At the start it is compared with the Kotlin code. If the library does not load or a
    sum differs, Kotlin takes over; the log says which one runs (`matching: ...`).
  - The 13 sizes of the check after a drop share one transform of the search area, and
    each size of a patch is transformed once for all frames.

On the phone:

```bash
D=/sdcard/Android/data/org.isabet.app.modern/files
adb push mobile/core/src/test/resources/track_fixture.json $D/bench/
adb shell am start -S -n org.isabet.app.modern/org.isabet.app.GoneBenchActivity \
    --es finder track --ei load 6 --es name track_load
adb shell cat $D/bench/track_load.gone.txt    # after "bench done" in the log

adb shell am start -S -n org.isabet.app.modern/org.isabet.app.MainActivity \
    --ez drop_trial true --es drop_finder track
adb logcat -s IsabetDrop                      # "drop_finder track: it runs"
```

Here a time is all work on the drop thread from one camera frame to the next, not
averaged over the frames of a tip as for version 2. What to look for: `the same drops as
in the file`, `over 16 ms` under 5% in both `all camera frames` lines, `tips skipped 0`,
`0 restarts`, and in the log `matching: OpenCV ..., the same sums as Kotlin`. When it is
too slow, `--ei work_ms 7` tries a smaller share of time without a new build; the drops
then come later.

**Target: p95 under 16 ms under load and no tip skipped. Not measured on a phone yet.**
An estimate for the ten phone recordings, from the steps' times measured for version 2 on
the phone under load (for version 2 it gives p95 4.6 and 11.0 ms where the phone took 4.7
and 10.4):

| Share per frame | p95 of the worst recording | Same, all steps 1.3 to 1.5 times slower | Reports later than Python's, median and most |
|---|---|---|---|
| 12 ms | 15.5 ms | - | 33 to 67 ms, 250 ms |
| **9 ms** | **13.8 ms** | 15.3 ms | 33 to 100 ms, 233 ms |
| 7 ms | 11.9 ms | - | 33 to 166 ms, 782 ms |

Tests: `TrackFixtureTest` against `track_fixture.json` (drawn strips from
`tools/make_track_fixture.py`), and `TrackRealStripsTest` on real recordings, whose
answers stay in `$ISABET_DATA/drop_track`; without them it is skipped.
`AutomaticDropTest`: version 3, `DropGate` and the real state machine together, with the
button on the same drop, late reports, an error and a drop thread that stands still.
