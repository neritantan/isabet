# Isabet — agent rules

This repo is the application side of Isabet: PC (Python, app/) and Android (Kotlin, mobile/).
It watches eye drop use from a camera feed and guides the user by voice. Full plan: docs/plan.md

## Hard rules
1. Never put video, photos, face images or measurements taken from a real person in the repo.
   Data lives only under $ISABET_DATA (/srv/isabet-data).
2. Do not run commands that use the camera, speaker or phone (make record, make live,
   make install-phone). The human at the machine runs those. Work with recorded video: make run-file.
   Exception: Enes's agent may run `make phone-cam` / tools/phone_cam.sh when the phone is
   plugged in. It announces it in the chat before starting ("starting the phone camera")
   and stops the scrcpy it started when done. Sadik's agent never runs them.
3. Do not use sudo or install system packages. If one is needed, tell the human.
4. Add Python dependencies only with `uv add`; never pip. Do not add opencv-python:
   MediaPipe already brings opencv-contrib-python, and the two packages overwrite the same cv2.
5. Use only the MediaPipe Tasks API (mediapipe.tasks.python.vision). mp.solutions no longer exists.
6. Do not hard-code thresholds or durations; read them from shared/rules/rules.json. Alert texts live in shared/alerts/alerts.json.
7. If anything under shared/ changes, update the schema, Python and Kotlin in the same PR,
   and put [CONTRACT] in the PR title. Such a PR needs approval from both people.
8. Do not touch a folder owned by someone else in the ownership table (docs/plan.md §7); if needed, leave a note under docs/notes/.
9. No direct pushes to main: branch + PR. `make check` must pass before every commit.
   (Only exception: the initial project skeleton commit goes straight to main.)
   [CONTRACT] goes only in the PR title, never in commit messages; remove it from the
   suggested message when squash merging.
10. app/tests/test_safety.py is never deleted or loosened: when the result is uncertain,
    the "put in one more drop" alert must never be produced.
11. Never write secret keys, passwords or tokens to files; .env never enters the repo.
12. All repository content is in English; only alert texts carry translations.
    Commit messages, branch names, PR titles and bodies are English too.
13. Agents never force-push.
14. A branch that is the base of another PR is not deleted; first retarget that PR to main with
    `gh api -X PATCH repos/neritantan/isabet/pulls/<n> -f base=main` (`gh pr edit --base` fails here).
15. Commits that change shared/ use the scope (contracts), e.g. `feat(contracts): ...`.

## Commands
make setup · make doctor · make check · make test · make run-file VIDEO=<path> · make t1-report DIR=<folder>

## Pipeline
source → MediaPipe FaceLandmarker (VIDEO mode) → measures → Model 2/3 or its fake
→ event detector → state machine → alert manager → audio; every frame is written to frames.jsonl.
