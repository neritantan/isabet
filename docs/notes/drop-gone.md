# The gone finder: a drop was there, is gone, and something falls

A way to find drops without a trained model. It is here to be compared with other
methods. The app can run the tight form in trial mode, where it only writes to the log
(`docs/notes/android-drop-gone.md`); nothing else uses it.

## Which file is which

| File | Form | Status |
|---|---|---|
| `app/src/isabet/events/drop_gone.py` | **tight** | **version 2, frozen on 2026-12-30.** Never changed; the test compares its sha256. |
| `app/src/isabet/events/drop_gone_loose.py` | **loose** | candidate A of report 14. For comparison only, not frozen. |
| `app/src/isabet/events/drop_gone_track.py` | **version 3** | **frozen on 2026-12-30.** Version 2 unchanged, fed through tip gaps by following the bottle. Never changed; the test compares its sha256. |

sha256 of version 2:
`857fb6b530dbf42e383c839d2552e8792045e5157ab7f643f84cacfdf33965d8`

sha256 of version 3:
`9ebad9e1cfce73eedd2c0e0f096253e46fe11ecfb7d1324c72a48eaa98437063`

## What both do

A drop is reported when two things happen at the same moment:

1. **Gone:** something the size of a drop was right under the nozzle just before, and is
   not there just after. The frames before and after are laid on the nozzle and compared;
   the change under the tip must stand out from the change beside it and further down.
2. **The trace:** at that moment something faint starts down a free-fall path. What
   changed against both neighbour frames is added up along the path.

A drop that is drawn back into the bottle is gone as well. Only the trace tells it from
one that fell.

## Where they differ

For every frame there are two changes: against the frame before and against the one after.

- **tight:** the trace adds up the smaller of the two, where both have the same sign.
- **loose:** it may also add up their mean. That keeps more of a faint drop, and more of
  everything else that moves. The start of the fall is less exact, too.

Candidate A is a rule and not one set of constants. For every environment left out, the
rule chose the settings anew from the other environments: among 108 (loose), or among the
54 of them without the mean (tight). On all recordings together both choose the constants
of version 2, so `LooseGoneFinder()` without arguments decides as version 2 does. The
settings per environment are passed as `LooseParams(...)`.

## Version 3: through the tip gaps

In exam2 version 2 missed 6 of 20 drops. At each of the 6 releases, no tip had reached the
finder for 166 ms to over 2 s: the tip filter was settling, or the bottle box was late.
Version 2 decides nothing in such a gap. When the true nozzle was marked by hand in those
frames, the same frozen code found all 6. Its false alarm in recording B (120.9 s) stayed:
the bottle came towards the camera, and the nozzle grew by 5-10 %.

`drop_gone_track.py` wraps version 2 and does not change it:

- **Following:** in a gap longer than `tip_gap_ms`, a patch of the bottle 7-22 mm above
  the last tip is followed from frame to frame. The hanging drop is never in it. Every
  match must be clearly good and unique, and it must not jump. Otherwise there is no tip
  until the next real one. The gap is never filled with a guessed or joined position.
- **Nothing after a drop takes it back.** A drop is reported as soon as version 2 has
  the frames it needs, real or followed. Only those frames can stop it: the following
  was lost in them, the next real tip disagrees with the followed place (2 mm sideways,
  8 mm along the bottle), or two real tips jumped against the bottle.
- **Same spot:** after the release, the nozzle patch of every frame before it must be
  found clearly, where the tip says; over all of them the median size must be within 4 %
  and the median distance at most 8 mm (`still_mm`).
- **Timer:** `on_no_tip`, for a frame without a tip, as in the Android version 2, and
  the camera clock: every `on_strip` moves the following and version 2's time on to
  `late_ms` (150 ms) before that frame. A drop comes in time even when no tip comes again,
  so **`on_strip` may return drops.**
- Matches and sizes are worked out with whole numbers, so that the Android port can give
  the same decisions to the last bit.

Its settings are in `TrackParams`. They come from the exam2 proof and the tip delays
measured on the phone; `still_mm` was chosen after the two false alarms of recording B
(the bottle moved 16 and 20 mm, real drops at most 4 mm). Every drop of version 2 that it
does not pass on is listed in `dropped`, with the reason.

**Known gaps, not changed** (the recordings have no example of either):

- A drop that version 3 stops still counts inside version 2, which then stays quiet for
  `quiet_ms` (500 ms). In recording B this is why 120.9 s is not reported: the stopped
  decision at 120.3 s silenced it; the size check never saw it. A real drop in such a
  half second would not be reported either.
- A drop reported with followed tips cannot be taken back when the next real tip
  disagrees with the followed place.

## Numbers so far

All from recordings that helped to design the method, so **they do not show how well it
works.** Each environment was left out in turn; 64 drops, 14 minutes without one:

| | Found | False alarms |
|---|---|---|
| Method in the app today (`drop_finder.py`) | 43 | 0 |
| Loose | 61 | 1 |
| Tight | 61 | 0 |

The tight form was picked after the loose one had its false alarm, so its 0 is optimistic
as well. Version 2 failed its exam (exam2): 14 of 20, 1 false alarm.

Version 3 on all 22 recordings (84 drops, 18.4 minutes without one, exam2 included, so
development data too):

| | Found | False alarms | Tips cut 100 / 200 / 300 / 500 ms after the release |
|---|---|---|---|
| Version 2 | 76 | 1 | 72 / 76 / 76 / 76 |
| Version 3 | 84 | 0 | 84 / 84 / 84 / 84 |

No drop of version 2 is lost. In the 840 tip gaps of the drop-free parts, the 22 moments
where a false tip was held and the 7 tip jumps there is no false alarm. A report comes at
most 425 ms after the release. Version 3 has its exam on exam3, recorded after the freeze.

- **Found:** the reported release is at most 120 ms from the marked one, before or after.
- **False alarm:** a report where no drop is near, that is not between 360 ms before and
  500 ms after one. Reports less than 500 ms apart count once.

## Use

Fed like `DropFinder`: `on_strip` for every camera frame, `on_tip` for every filtered tip.
`on_tip` returns a list, nearly always empty; with version 3 so can `on_strip`. The decision comes 0.2 s after the release
at the earliest; `flush()` decides what is still open at the end of a recording.

The results were taken with OpenCV 5.1.0. Another version may differ in the motion step.

Recordings, the list of environments and drops, and the script that measures one
environment at a time are not in git: they come from recordings of a person.
