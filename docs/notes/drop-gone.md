# The gone finder: a drop was there, is gone, and something falls

A way to find drops without a trained model. It is here to be compared with other
methods. The app can run the tight form in trial mode, where it only writes to the log
(`docs/notes/android-drop-gone.md`); nothing else uses it.

## Which file is which

| File | Form | Status |
|---|---|---|
| `app/src/isabet/events/drop_gone.py` | **tight** | **version 2, frozen on 2026-12-30.** Never changed; the test compares its sha256. |
| `app/src/isabet/events/drop_gone_loose.py` | **loose** | candidate A of report 14. For comparison only, not frozen. |
| `app/src/isabet/events/drop_gone_track.py` | **version 3** | version 2 unchanged, fed through tip gaps by following the bottle. In progress, not frozen. |

sha256 of version 2:
`857fb6b530dbf42e383c839d2552e8792045e5157ab7f643f84cacfdf33965d8`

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
- **Agreement:** drops decided with followed tips wait for the next real tip. It must be
  where the bottle was followed: at most 2 mm sideways and 8 mm along the bottle (a tip
  on or off a hanging drop). If not, nothing in the gap counts.
- **Jump:** two real tips that version 2 joins must not move against the bottle more than that.
- **Same spot:** after the release, the nozzle patch from before must be found clearly,
  where the tip says, at the same size within 4 %.

Its settings are in `TrackParams`. They come from the exam2 proof and the tip delays
measured on the phone, and were fixed before the other recordings were run.
Every drop of version 2 that it does not pass on is listed in `dropped`, with the reason.

## Numbers so far

All from recordings that helped to design the method, so **they do not show how well it
works.** Each environment was left out in turn; 64 drops, 14 minutes without one:

| | Found | False alarms |
|---|---|---|
| Method in the app today (`drop_finder.py`) | 43 | 0 |
| Loose | 61 | 1 |
| Tight | 61 | 0 |

The tight form was picked after the loose one had its false alarm, so its 0 is optimistic
as well. Version 2 has not had its exam: one run on a recording made after the freeze.

- **Found:** the reported release is at most 120 ms from the marked one, before or after.
- **False alarm:** a report where no drop is near, that is not between 360 ms before and
  500 ms after one. Reports less than 500 ms apart count once.

## Use

Fed like `DropFinder`: `on_strip` for every camera frame, `on_tip` for every filtered tip.
`on_tip` returns a list, nearly always empty. The decision comes 0.2 s after the release
at the earliest; `flush()` decides what is still open at the end of a recording.

The results were taken with OpenCV 5.1.0. Another version may differ in the motion step.

Recordings, the list of environments and drops, and the script that measures one
environment at a time are not in git: they come from recordings of a person.
