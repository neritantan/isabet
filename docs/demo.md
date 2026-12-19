# Demo checklist

How to run the live demo on the PC (docs/plan.md, WP8). The person at the machine
runs these commands; agents do not (AGENTS.md rule 2).

## Before the demo

- [ ] **10 min before: start the phone camera and check it connects.** Use a
      known-good USB cable. `adb devices` must list the phone as `device` (not
      `unauthorized` or nothing), then `make phone-cam MODE=normal` must show
      the picture; if scrcpy says "Could not find any ADB device", replug the
      cable, unlock the phone and run it again.
- [ ] **Privacy: video saving off, or consent from everyone in view.**
      `make demo` runs with `--no-save-video`. If you run live mode another way,
      it saves `raw.mp4` and `annotated.mp4` by default.
- [ ] Phone on its stand at eye level, about 40–50 cm from the face, front camera
      towards the user; USB cable in, phone unlocked, charged.
- [ ] Eye drop bottle with the fluorescent green band wrapped around the
      nozzle (10 mm high, on the 5 mm nozzle, right at the tip), so it shows
      from the side and from below while aiming (`fake-marker:green` preset).
      Check that the background around the face has no bright green or lime
      object (plants, clothes).
- [ ] Even light on the face, no strong light behind the user.
- [ ] Speaker on and loud enough: play one alert sound from `shared/audio/tr/`
      before the audience arrives.
- [ ] No network needed: the app works offline.
- [ ] **Rehearsal run with video, ready to replay.** Shortly before the demo,
      run the whole flow once with saving on and only your own face in view:
      the `make demo` command without `--no-save-video`, e.g.
      `uv run --project app isabet run --source camera --show --audio speaker
      --tip-model fake-marker:green --rules-override shared/rules/demo.json`
      (`make live` also saves video, but with the default tip settings and
      rules). The console must report `saved raw.mp4: ... 0 dropped`:
      `make demo-replay` refuses a raw video with dropped frames. Note the run
      folder it prints, and check that
      `make demo-replay RUN_DIR=<that folder>` plays (window and speaker, its
      space-key DROPs replayed; **d** or space adds one, **q** stops).
- [ ] The screen recording video on the desktop (plan WP8), the last backup.

## Run

```bash
# terminal 1: phone front camera into /dev/video10
make phone-cam MODE=normal
# terminal 2: the demo
make demo
```

`make demo` = live mode with the window and the speaker, `$(DEMO_ARGS)` (the
green tip preset `fake-marker:green` and `--rules-override shared/rules/demo.json`, the
demo timings, e.g. a 10 s eye-closed timer) and `--no-save-video`.

Keys in the window: **space** = drop given, **r** = restart the session,
**q** = quit. The console prints each state change, and at the end why the run
stopped (e.g. `stopped: q_pressed` or `camera_ended`) and where the files are.

**If the live camera drops during the demo** (the window shows "camera
disconnected", the console `stopped: camera_ended`), do not debug it in front
of the audience: switch to the rehearsal,
`make demo-replay RUN_DIR=<rehearsal folder>`.

## Flow to show

1. Calibration: look straight at the camera, keep still (about 12 s).
2. Setup: pick up the bottle, green band to the camera, tilt the head back.
3. Aiming: bring the tip over the eye; press space when the drop is given.
4. Eye closed: close the eye gently until the time is up.
5. Result: press q.

## After the demo

- [ ] Stop scrcpy (Ctrl+C in terminal 1).
- [ ] If video was saved, keep it only with the consent of everyone in it; it
      stays under `$ISABET_DATA`, never in the repo.
