# Demo checklist

How to run the live demo on the PC (docs/plan.md, WP8). The person at the machine
runs these commands; agents do not (AGENTS.md rule 2).

## Before the demo

- [ ] **Privacy: video saving off, or consent from everyone in view.**
      `make demo` runs with `--no-save-video`. If you run live mode another way,
      it saves `raw.mp4` and `annotated.mp4` by default.
- [ ] Phone on its stand at eye level, about 40–50 cm from the face, front camera
      towards the user; USB cable in, phone unlocked, charged.
- [ ] Eye drop bottle with the red stripe on the tip (`fake-marker:red` preset).
      Check that the background behind the user has no large red or orange object
      near the face.
- [ ] Even light on the face, no strong light behind the user.
- [ ] Speaker on and loud enough: play one alert sound from `shared/audio/tr/`
      before the audience arrives.
- [ ] No network needed: the app works offline.
- [ ] Backups ready on the desktop (plan WP8): a rehearsal live run with its
      video saved (live mode without `--no-save-video`, so its folder has
      `raw.mp4`, `frames.jsonl` and `run.json`), replayed with
      `make demo-replay RUN_DIR=<that folder>` (window and speaker, its
      space-key DROPs replayed; **d** or space adds one, **q** stops), and the
      screen recording video.

## Run

```bash
# terminal 1: phone front camera into /dev/video10
make phone-cam MODE=normal
# terminal 2: the demo
make demo
```

`make demo` = live mode with the window and the speaker, `$(DEMO_ARGS)` (the red
tip preset `fake-marker:red` and `--rules-override shared/rules/demo.json`, the
demo timings, e.g. a 10 s eye-closed timer) and `--no-save-video`.

Keys in the window: **space** = drop given, **r** = restart the session,
**q** = quit. The console prints each state change, and at the end why the run
stopped (e.g. `stopped: q_pressed` or `camera_ended`) and where the files are.

## Flow to show

1. Calibration: look straight at the camera, keep still (about 12 s).
2. Setup: pick up the bottle, red stripe to the camera, tilt the head back.
3. Aiming: bring the tip over the eye; press space when the drop is given.
4. Eye closed: close the eye gently until the time is up.
5. Result: press q.

## After the demo

- [ ] Stop scrcpy (Ctrl+C in terminal 1).
- [ ] If video was saved, keep it only with the consent of everyone in it; it
      stays under `$ISABET_DATA`, never in the repo.
