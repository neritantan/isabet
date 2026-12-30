# Isabet — Application side plan (Ubuntu 24.04, two people + agents)

Dec 13, 2026 · @Enes İbrahim Doğan

## 1. Summary

This plan organizes part A's eight jobs (environment, recording tool, T1/T3/T5, PC skeleton, alerts and audio, model integration, Android, demo) so that two people and their agents can run them at the same time on Enes's Ubuntu 24.04 machine. Today's realistic goal: shared setup, contracts, the recording tool, and the PC skeleton running end to end on recorded video (§9).

The document has two roles. **Person 1 = Enes**: owns the machine; the camera, speaker and phone are with him. **Person 2 = the teammate who connects over SSH**. Wherever a command says `person2`, use your teammate's user name. "A" and "B" are the names of the two parts of the project, not of two teams: A is the app (this plan), B is the models (bottle tip, drop detection; training data; cloud). Part B is also done by Enes and Sadik (split per work package, decided later); where this plan says "B", read it as that part's work. The \[Estimate\] tag is used as in the PDF: a starting suggestion, updated once measured.

Three principles drive every decision:

1. **Headless first.** Every part also works without camera, speaker or window, on recorded video. Analogy: you test the engine on the bench before fitting the steering wheel. Why: an agent connected over SSH cannot use the camera, speaker or screen, and automated tests only work this way.
2. **Contracts first.** The data formats between parts are written in the first hour. Analogy: a plug-and-socket standard; whoever builds the device, the plug fits the socket. This lets two people move forward without waiting for each other.
3. **Single source.** Thresholds, durations, alert texts and audio files exist as a single copy in the `shared/` folder. PC and Android read the same file; this extends the PDF's "shared rules file" principle.

| Topic | Decision | Why |
| --- | --- | --- |
| Operating system | Ubuntu 24.04 (PDF: 22.04) | Existing machine. Key difference: ships with Python 3.12 |
| Python environment | Project-local virtual environment with `uv`, Python 3.12, `uv.lock` lock file | Fast, needs no sudo, installs exactly the same versions for both people |
| Docker | Not on the application side | Camera, audio, window and the USB phone are extra work in Docker. B will set up the MindSpore image anyway |
| MediaPipe | Only the new "Tasks" API (`FaceLandmarker`) | The old `mp.solutions` API was removed from the package as of 0.10.30; old sample code does not run |
| Access | A separate Linux user and SSH key per person; Tailscale if on different networks | Agents do not overwrite each other's files; no passwords passed around |
| Code | Private GitHub repo, each person's own clone, branch + PR, automatic checks with GitHub Actions | Few conflicts, errors caught early |
| Data | `/srv/isabet-data`, accessible only to the `isabet` group; never enters the repo | KVKK (Turkish personal data protection law) and the PDF's "videos never enter the repo" rule |
| Android | Android Studio (Enes, with a screen) + command line SDK, JDK 21 and Gradle (agents, headless) | So agents can also build and test the APK |
| Models | Interface + fake model; the real model arrives from B with a "model card" | Work continues without waiting for B |

## 2. Environment decision: no Docker, a project-local virtual environment

The application side is set up without Docker: a project-local virtual environment with `uv` for Python, and Android Studio and the SDK directly for Android. B will install Docker for the MindSpore image; that is the subject of a separate plan.

Three concepts:

- **Virtual environment:** A project-specific library folder (`app/.venv`). Analogy: each project has its own toolbox; changing the hammer in one does not break the other.
- **uv:** A fast tool that installs Python and libraries. The `uv.lock` file it produces is like a receipt: it records exactly which version of each library was installed. The second person installs exactly the same set from the same receipt.
- **Docker:** Runs a program together with parts of the operating system in a sealed box (container). Analogy: a portable kitchen; complete inside, but you have to run separate pipes to hook it up to the stove outside.

The application side's "stoves" are the camera, speaker, screen and phone. Docker needs a separate connection for each:

| Need | In a virtual environment | In Docker |
| --- | --- | --- |
| Webcam | `/dev/video0` opens directly | The device must be passed into the container |
| Speaker | The desktop's audio system (PipeWire) is ready | The audio socket must be mounted inside |
| Preview window | Ready | The display socket must be mounted and permission granted |
| USB phone (adb) | Ready | The USB device must be passed into the container |
| Pinning versions | `uv.lock` | Dockerfile |

Since `uv.lock` already pins versions, Docker brings no benefit here, only extra work. One warning if Docker is installed: a user added to the `docker` group effectively gains root. Think carefully before adding accounts that run agents to that group.

The PDF used Miniconda; there are four reasons for choosing `uv` for the application environment:

1. On Ubuntu 24.04, `pip install` into the system Python fails with "externally-managed-environment". This is a safeguard; the fix is a virtual environment.
2. `uv` creates a separate `.venv` for each git working copy. Thanks to a shared cache this takes seconds; important for agents working in parallel (§7).
3. It downloads Python itself if needed and pins it in a `.python-version` file. Nobody touches the system Python.
4. The `requirements.txt` the PDF asks for is still produced: `uv export --format requirements-txt > requirements.txt`.

The PDF's `isabet-app` environment is the `app/` project in this plan. `isabet-ms` and `isabet-yolo` are B's environments and are outside this plan.

| Topic | PDF | This plan | Why |
| --- | --- | --- | --- |
| Ubuntu | 22.04 | 24.04 | Existing machine |
| Python of the app environment | 3.10, Miniconda | 3.12, uv | 24.04's Python is 3.12; MediaPipe supports 3.12 |
| Phase 0 exit criterion | MediaPipe webcam sample runs on everyone's computer | Live webcam test for Enes; video file test over SSH for Person 2 | Everyone works on the same machine |
| Windows and WSL notes | Present | None for now | Everyone is on Ubuntu. If a Windows version is needed, the ONNX Runtime path stays open |
| MediaPipe sample code | Not specified | Tasks API only | `mp.solutions` was removed as of 0.10.30 |

## 3. Machine setup (Enes, once, with sudo)

Everything in this section is done once, on Enes's account, with `sudo`. Person 2 and the agents do not use `sudo`; if a system package is needed, they tell Enes.

| What | What it is for | Who, how |
| --- | --- | --- |
| `openssh-server` | Person 2 connecting to the machine | Enes, apt |
| `tmux` | The terminal session and the agent inside it keep running even if SSH drops | Enes, apt |
| `git`, `gh` | Version control; `gh` is the tool to log into GitHub from the terminal | Enes, apt |
| `make`, `curl`, `unzip` | Short commands (Makefile), downloads, unzipping | Enes, apt |
| `ffmpeg` | Video conversion; H.264 output for viewing in a browser; fallback recording path | Enes, apt |
| `v4l-utils` | Seeing which resolutions and fps the camera supports (`v4l2-ctl`) | Enes, apt |
| `libportaudio2` | Audio from Python to the speaker; the `sounddevice` library uses it | Enes, apt |
| `acl` | Making group permissions on the shared data folder permanent | Enes, apt |
| `openjdk-21-jdk-headless` | Building the Android project from the command line (Gradle) | Enes, apt |
| `android-sdk-platform-tools-common` | Permission rules to recognize the phone over USB (a udev rule: a rule telling Linux "normal users may also access this USB device") | Enes, apt |
| `uv` | Python and libraries | Everyone, on their own account, without sudo (§4) |
| Android Studio | Designing Android screens, debugging | Enes (§4) |
| Android command line tools | Headless builds by the agent | Person 2, on their own account (§4) |
| Tailscale | Secure connection from another network; only if needed | Enes and Person 2 |
| `scrcpy`, `obs-studio` | Mirroring and recording the phone screen on the PC; demo screen recording | Enes, apt, in the demo phase |
| Not installed today | Docker, Huawei Cloud tools, MindSpore | Left to B's plan |

### Step 1 — Packages

```bash
sudo apt update && sudo apt upgrade -y
sudo apt install -y openssh-server tmux git gh make curl unzip ffmpeg \
  v4l-utils libportaudio2 acl openjdk-21-jdk-headless android-sdk-platform-tools-common
```

### Step 2 — Person 2's account and the shared group

```bash
sudo groupadd isabet
sudo usermod -aG isabet "$USER"     # adds Enes to the group
sudo adduser person2                 # asks for a password; this password will not be used for SSH
sudo usermod -aG isabet person2
```

Two things are deliberately not done. `person2` is not added to the `sudo` group, so their agent cannot break the system. Nor to the `video` group, so the camera cannot be opened remotely (there is one camera and it is with Enes). Group membership takes effect in a new session: Enes must log out and back in once.

### Step 3 — SSH key

An SSH key is a lock-and-key pair. The public key (`.pub`) is the lock and is installed on the machine; the private key stays in its owner's pocket and is never sent to anyone.

Person 2, on their own computer (Linux/macOS terminal or Windows PowerShell):

```bash
ssh-keygen -t ed25519 -C "person2-laptop"
# send Enes the SINGLE line in ~/.ssh/id_ed25519.pub
```

Enes, on his machine:

```bash
sudo install -d -m 700 -o person2 -g person2 /home/person2/.ssh
echo 'ssh-ed25519 AAAA...person2-single-line... person2-laptop' | sudo tee -a /home/person2/.ssh/authorized_keys >/dev/null
sudo chown person2:person2 /home/person2/.ssh/authorized_keys
sudo chmod 600 /home/person2/.ssh/authorized_keys
hostname -I    # on the same network, the first IP is the address Person 2 connects to
```

Person 2 tries: `ssh person2@<address>`. It must log in without asking for a password.

### Step 4 — Turn off password login (once key login works)

```bash
echo "PasswordAuthentication no" | sudo tee /etc/ssh/sshd_config.d/10-isabet.conf
sudo sshd -t && sudo systemctl restart ssh
ssh -o PubkeyAuthentication=no person2@localhost   # expected: Permission denied (publickey)
```

`sshd -t` tests the config file; if there is an error, the restart never happens. On Ubuntu 24.04 SSH runs with "socket activation", meaning it starts when a connection arrives. Changing the port additionally requires `systemctl daemon-reload`; this plan does not change the port.

### Step 5 — On different networks: Tailscale

Tailscale builds an encrypted private network between two computers; no ports need to be opened on the router. Analogy: digging your own private tunnel between two houses.

```bash
curl -fsSL https://tailscale.com/install.sh | sh
sudo tailscale up
```

Then share the machine with Person 2's account in the Tailscale admin panel (Share). Person 2 installs Tailscale on their own computer, accepts the invitation and connects with `ssh person2@<machine-tailscale-name>`. Skip this step if you are on the same Wi-Fi.

### Step 6 — Shared data folder

```bash
sudo mkdir -p /srv/isabet-data/{raw,feasibility,derived,models,demo}
sudo chown -R root:isabet /srv/isabet-data
sudo find /srv/isabet-data -type d -exec chmod 2770 {} +
sudo setfacl -R -m g:isabet:rwX,d:g:isabet:rwX /srv/isabet-data
```

- `770`: owner and group can do everything, others cannot see anything. Face videos are sensitive data, hence this.
- The leading `2` (setgid): every file placed in the folder automatically belongs to the `isabet` group.
- The default permission (ACL) starting with `d:`: files created later are also writable by the group. It does not matter who created the file with which settings.

Subfolders: `raw/` raw recordings, `feasibility/` T1 and T3 recordings, `derived/` processed outputs (frame logs, annotated videos), `models/` model files, `demo/` demo backups. Check free space with `df -h /srv`; §11 works out step by step how much space is needed.

### Step 7 — Identify the camera and speaker

```bash
v4l2-ctl --list-devices
v4l2-ctl -d /dev/video0 --list-formats-ext    # is 1920x1080 at 60 fps listed under MJPG?
speaker-test -t wav -c 2 -l 1                 # does sound come out of the speaker?
```

A USB camera may create several `/dev/videoN` devices; the one that delivers images is usually the first, the other is for metadata. If 60 fps at 1080p is listed only under MJPG, the recording tool will request MJPG (§8).

## 4. Personal setup (everyone on their own account, without sudo)

Enes and Person 2 each do the steps below on their own accounts; no step needs `sudo`. The `make` commands in Step 3 work only after the repo skeleton exists (§9, Block 0).

### Step 1 — Git identity and GitHub login

```bash
git config --global user.name "Your Name"
git config --global user.email "your-github-email@example.com"
gh auth login        # GitHub.com → HTTPS → Login with a web browser
gh auth setup-git
```

`gh auth login` also works over SSH: it prints a code and a URL. Open the URL in your own computer's browser and enter the code.

### Step 2 — uv

```bash
curl -LsSf https://astral.sh/uv/install.sh | sh
source "$HOME/.local/bin/env"      # or close and reopen the terminal
uv --version
```

### Step 3 — Clone and set up the repo

**Order matters:** This step runs only once the repo has a skeleton. While the repo is empty, `make` finds nothing. Person 2 (Sadık) builds and pushes the skeleton in Block 0 (§9); only after that does Enes clone the repo. On the first day `make setup` deliberately stops once: the model file downloads, but because `MODEL_SHA256` is still empty the check fails. Once the `sha256sum` output is written into the Makefile, it passes. `make doctor` does not work until the `isabet doctor` subcommand is written; Sadık's agent writes its simplest version in Block 0.

```bash
gh repo clone <github-user>/isabet ~/isabet
cd ~/isabet
make setup     # Python 3.12 + libraries + pre-commit hooks + MediaPipe model file
make doctor    # reports each missing item one by one
```

Behind the scenes `make setup` runs `uv sync --locked`: it installs exactly the versions in `uv.lock` into the `app/.venv` folder. `uv` finds Python 3.12 (already on Ubuntu 24.04) or downloads it if needed; no package is installed into the system Python.

### Step 4 — tmux and the agent

tmux is a parking spot for the terminal: even if the SSH connection drops, the program inside keeps running and you pick up where you left off.

```bash
tmux new -s isabet       # first start
# Ctrl-b, then d → detach from the session (the program keeps running)
tmux attach -t isabet    # come back
```

Start the agent inside this tmux session, in the repo folder. The agent works with the files and tools on the machine; it reads its rules from `AGENTS.md` in the repo (§7). VS Code users can connect to the same folder with the "Remote - SSH" extension.

### Step 5 — Android tools (in the Android phase; not required today)

**Enes installs Android Studio for work with a screen.** He downloads the Linux `.tar.gz` from developer.android.com/studio, unpacks it into his home folder (`tar -xzf android-studio-*-linux.tar.gz -C ~`) and starts it with `~/android-studio/bin/studio.sh`; no sudo needed. On first start the SDK is installed under `~/Android/Sdk`. The first skeleton of the Android project is also created here, with the "New Project" wizard.

**Person 2 and the agents install the command line tools for headless builds.** Copy the Linux zip link from the "Command line tools only" section of the same page:

```bash
mkdir -p ~/Android/Sdk && cd ~/Android/Sdk
curl -LO <commandlinetools-linux-zip-link-from-the-page>
unzip commandlinetools-linux-*_latest.zip     # produces a cmdline-tools/ folder
mv cmdline-tools latest && mkdir cmdline-tools && mv latest cmdline-tools/
cat >> ~/.bashrc <<'EOF'
export ANDROID_HOME=$HOME/Android/Sdk
export JAVA_HOME=/usr/lib/jvm/java-21-openjdk-amd64
export PATH=$ANDROID_HOME/cmdline-tools/latest/bin:$ANDROID_HOME/platform-tools:$PATH
export ANDROID_ADB_SERVER_PORT=5038
EOF
source ~/.bashrc
yes | sdkmanager --licenses
sdkmanager "platform-tools"
```

- The `mv` line fixes a quirk: `sdkmanager` does not work unless the tools sit under `cmdline-tools/latest/`.
- Once the licenses are accepted, Gradle downloads missing SDK parts (platform, build-tools) itself during the build.
- Android Gradle plugin 9.x needs at least JDK 17; JDK 21 meets that. In Android Studio, also set "Gradle JDK" to the same JDK 21 so both environments build the same way.
- The `ANDROID_ADB_SERVER_PORT=5038` line goes only into Person 2's account. If two users' `adb` servers on the same machine share the same port (5037), they can shut each other down and drop the phone connection.

Phone testing is Enes's job: the phone is plugged into his machine over USB (visible with `adb devices`). Person 2 builds the APK, Enes installs it. If the phone is on the same network, Person 2 can also connect with `adb pair` and `adb connect` using "Wireless debugging" on Android 11 and later.

## 5. Repo structure and architecture

A single repo is used: the PC app, the Android app and the `shared/` folder both read sit in the same place. The tree keeps the PDF's `app/ mobile/ models/ tools/ docs/` layout; only `shared/` is added. The P1/P2 marks on the right show the folder's owner (§7).

```text
isabet/
├── AGENTS.md               agent rules (§7)
├── CLAUDE.md               one line: @AGENTS.md (for Claude Code users)
├── README.md
├── Makefile                single entry point: make setup / check / run-file ... (§10)
├── .gitignore  .pre-commit-config.yaml  .github/workflows/ci.yml  ruff.toml
├── shared/                 single source read by PC and Android (shared; PR + two approvals)
│   ├── contracts/          JSON schemas: rules, alerts, model_card, frame_log, session_result, scenario
│   ├── rules/rules.json    thresholds and durations (A writes the first version, B tunes it)
│   ├── alerts/alerts.json  alert catalogue: id, text, audio file, priority, cooldown
│   ├── audio/<lang>/*.wav  prerecorded spoken alerts per language (tr, en)
│   └── fixtures/scenarios/ synthetic scenarios (no images, no personal data)
├── app/                    PC app = the PDF's "isabet-app" environment (uv project)
│   ├── pyproject.toml  uv.lock  .python-version
│   ├── src/isabet/
│   │   ├── contracts.py    Python interfaces and data classes (shared)
│   │   ├── io/             camera, video file, audio output, window, video writer (P1)
│   │   ├── record/         recording tool (P1)
│   │   ├── perception/     MediaPipe FaceLandmarker wrapper (P2)
│   │   ├── measures/       EAR, blink, head angle, iris scale, distance (P2)
│   │   ├── infer/          model runners and fake models (P2)
│   │   ├── events/         event detector interface + temporary stand-in (interface A, rules B)
│   │   ├── guidance/       state machine and alert manager (P2)
│   │   ├── pipeline.py     the loop that ties it all together (P1 + P2)
│   │   └── cli.py          isabet record | run | doctor | t1-report ...
│   └── tests/
├── mobile/                 Android (Gradle project)
│   ├── core/               pure Kotlin: measures, state machine, rules; tested on the JVM (P2)
│   └── app/                CameraX, MediaPipe, sensors, screens, audio (P1)
├── models/                 B's training code (empty today)
├── tools/                  scripts: t1_report, frame_stepper, fps_check, make_audio
└── docs/                   decisions, feasibility reports (T1, T3, T5), journal, notes
```

The app's model folder is deliberately named `infer/` so it is not confused with B's top-level `models/`.

### Processing pipeline

&#91;embedded content: PC processing pipeline · 8 parts\]

The three highlighted ends (source, models, audio) are swapped for different parts in live use and in tests; the pipeline in between never changes. The state machine also reads the measures directly for setup alerts.

### External connections are pluggable ends

The inside of the pipeline is always the same; only the outer ends change. Analogy: the same stereo connects to headphones or to speakers. Agents, tests and CI always use the right-hand column.

| End | Live (the human at the machine) | Headless (agent, test, CI) |
| --- | --- | --- |
| Image source | Camera: `--source camera` | Video file: `--source file --video <path>` |
| Audio | Speaker: `--audio speaker` | Log: `--audio log` (the alert to be played is written out as text) |
| Image output | Window: `--show` | Annotated video: `--out-video <path>` |
| Model 2 and 3 | Real model or colored-marker stand-in | Fake output read from a scenario |

### Live and playback take the same path

On the PC, MediaPipe runs in VIDEO mode in both cases: frames are processed in order with timestamps. Google's documentation describes this mode as synchronous, frame-dropping-free operation, and builds its live web camera sample with it too. Result: processing the same video twice yields the same alerts; this is needed both for tests and as a demo backup.

On Android the live stream runs in LIVE\_STREAM mode. That PC and Android reach the same decision is tested at the logic layer (measures → alerts), not at the image layer (§10).

## 6. Contracts: file formats and interfaces

A contract is an agreement that states up front what two parts will hand each other. Today's first joint job is writing the first versions of these files; afterwards everyone builds their side against them and nobody waits for anybody.

Every JSON file has a JSON Schema (under `shared/contracts/`). A JSON Schema is the file's blank form: which fields are required, of what type, in what range. If a filled-in file does not match the form, the automatic checks (pre-commit and CI, §10) reject it.

| File | Who writes → who reads | Content | When it changes |
| --- | --- | --- | --- |
| `shared/rules/rules.json` | A writes the first version, B tunes it; PC and Android read | Thresholds and durations | As B tunes the rules, via PR |
| `shared/alerts/alerts.json` | A writes; PC and Android read | Alert id, text, audio file, priority, cooldowns | When an alert is added |
| `model_card.json` | B writes, A reads | Next to every model file: input, output, version, sha256 | With every new model version |
| `frames.jsonl` | A writes, B's evaluation tool reads | One line per frame: time, measures, model outputs, state, alerts | With the app version |
| `run.json` | A writes (`isabet run`), B's evaluation tool reads | How a video was processed: versions, model, video size, rotation and mirroring, focal length and its source, timestamp source | With the app version |
| `result.json` | A writes; the evaluation tool and the cloud service read | Session result (the fields in PDF Phase 6) and versions | With the app version |
| `scenario.json` | A (both people) | Measurement time series + expected alerts and result | As tests are added |
| `isabet` command | A writes, B uses | `isabet run --source file --video <path> --out-dir <folder>` | With the app version |

Every file carries a required `schema_version` field (integer, currently 1); it goes up when a schema changes incompatibly. All repository content is in English; only alert texts carry translations. Each alert has `"text": {"tr": "...", "en": "..."}`, and `rules.json` names the default spoken language (`"language": "tr"`).

### rules.json initial values and where they come from

| Field | Initial value | Source |
| --- | --- | --- |
| `timers_s.close_eye` | 120 | PDF Phase 3: default eye-closed time is 2 minutes, adjustable |
| `timers_s.second_drug_wait` | 300 | PDF Phase 3: 5 minutes before the second drug |
| `measures.iris_diameter_mm` | 11.7 | PDF Phase 3: average iris diameter |
| `camera.min_fps_phone` | 15 | PDF target: faster than 15 frames per second on the phone \[Estimate\] |
| `alerts.max_latency_ms` | 500 | PDF target: alert latency under half a second \[Estimate\] |
| `ear.closed_ratio` | 0.6 | Placeholder \[Estimate\]: the eye counts as "closed" once EAR drops below 60% of the person's open-eye value |
| `head_pitch_deg.min` / `max` | 20 / 60 | Placeholder \[Estimate\]; T1 decides |
| `distance_mm.min` / `max` | 250 / 600 | Placeholder \[Estimate\]; T3 decides |
| `aim.tip_over_eye_tolerance_mm` | 5 | Placeholder \[Estimate\]; B tunes it on recorded videos |
| `alerts.default_cooldown_s` | 4 | Placeholder \[Estimate\]: the same alert does not play again within 4 seconds |
| `alerts.default_min_persist_ms` | 300 | Placeholder \[Estimate\]: an alert does not play until the condition has lasted 0.3 seconds |
| `language` | "tr" | Default spoken language; every alert must have a text in it (ISO 639-1) |
| `safety.redrop_prompt_enabled` | false | PDF safety rule: no "put in one more drop" alert in the first version |

Cooldown and the latency target are linked: the 0.5-second target also covers this 0.3-second wait. That is why urgent alerts (tip too close to the eye) get their own `min_persist_ms`, e.g. 100 ms \[Estimate\]; the calculation is in §11.

### Sample records

Two entries from `alerts.json`. The `text` object holds one spoken text per language; `audio` is the file name, found under `shared/audio/<lang>/`. Adjustable durations are never written into the spoken text; otherwise when the duration grows to 3 minutes the recorded audio would keep saying "two minutes".

```json
{"id": "TIP_TOO_CLOSE", "phase": "aiming", "text": {"tr": "Şişenin ucu gözüne çok yakın. Biraz uzaklaştır.", "en": "The bottle tip is too close to your eye. Move it away a little."}, "audio": "tip_too_close.wav", "priority": 90, "cooldown_s": 2, "min_persist_ms": 100}
{"id": "CLOSE_EYE_GENTLY", "phase": "after_drop", "text": {"tr": "Gözünü yavaşça kapat. Süre bitince haber vereceğim.", "en": "Close your eye gently. I will tell you when the time is up."}, "audio": "close_eye_gently.wav", "priority": 60, "cooldown_s": 0, "min_persist_ms": 0}
```

One line from `frames.jsonl` (one line per frame). The numbers match the example in §11: with a 41-pixel iris the scale is 11.7 / 41 = 0.285 mm/pixel and the distance is 1371 × 11.7 / 41 ≈ 391 mm. `eye_l` / `eye_r` are the iris centres and `blink_score_l` / `blink_score_r` MediaPipe's blink scores; `_l` / `_r` are always the person's anatomical side. With `"face": false` every face measure is null; `state` is null while no state machine runs.

All pixel values (`eye_l`, `eye_r`, `tip`, `iris_px`, `mm_per_px`) are in pixels of the corrected frame: original resolution, rotation and mirror correction applied, upright; origin top-left, x right, y down. `tip` is the centre of the tip box.

```json
{"schema_version": 1, "t_ms": 1533, "i": 92, "face": true, "ear_l": 0.29, "ear_r": 0.31, "blink": false,
 "pitch_deg": 34.2, "yaw_deg": -3.1, "roll_deg": 1.0, "iris_px": 41.0, "mm_per_px": 0.285, "dist_mm": 391,
 "eye_l": {"x": 1012.5, "y": 498.0}, "eye_r": {"x": 868.0, "y": 501.25},
 "blink_score_l": 0.04, "blink_score_r": 0.05,
 "tip": {"x": 812, "y": 455, "score": 0.81}, "p_drop": null, "events": [], "state": "AIMING",
 "alerts": ["TIP_NOT_OVER_EYE"]}
```

`run.json`, written once per `isabet run` next to `frames.jsonl`. `mirrored` comes from `--mirrored` (`cli`), the recording's `meta.json` (`meta`) or is null (`unknown`); when true, each frame is flipped back before MediaPipe. `f_source` is `meta`, `cli` (`--focal-px`, a real measurement), `assumed` (`--assume-focal-px`, distances unvalidated) or `none`.

```json
{"schema_version": 1, "app_version": "0.1.0", "git_commit": "dc2b37a", "rules_version": "0.2.0",
 "started_at": "2026-12-13T20:30:00.123+03:00",
 "model": {"name": "face_landmarker.task", "sha256": "64184e22..."},
 "video": {"path": "/srv/isabet-data/raw/dev/dev01.mp4", "width": 1080, "height": 1920, "fps": 60.1,
           "frames_total": 1879, "rotation_applied": 270, "mirrored": true, "mirror_source": "cli"},
 "processing": {"width": 1080, "height": 1920}, "f_px": 1371, "f_source": "assumed",
 "timestamps": {"source": "container", "fixes": 0}, "frames_processed": 1879, "faces_found": 1879}
```

`result.json`: the fields from PDF Phase 6; no first or last name. The `decision` field is "yes", "no" or "unsure".

```json
{"schema_version": 1, "started_at": "2026-12-13T14:05:00+03:00", "eye": "left",
 "entered_eye": {"p": 0.82, "decision": "yes"}, "tip_contact": false, "drop_count": 1, "eye_closed_s": 118,
 "app_version": "0.1.0", "rules_version": "0.1.0", "models": {"tip_detector": "fake-marker"}}
```

`model_card.json` (values are examples; B writes the real one). The `mindspore_lite_version` field is required: B's converter version and the MindSpore Lite version on Android must match.

```json
{"schema_version": 1, "model": "tip_detector", "model_no": 2, "version": "0.1.0",
 "files": {"ms": "tip_detector-0.1.0.ms", "onnx": "tip_detector-0.1.0.onnx"}, "sha256": {"ms": "...", "onnx": "..."},
 "mindspore_lite_version": "<B's converter version>",
 "input": {"shape": [1, 3, 320, 320], "dtype": "float32", "layout": "NCHW", "color": "RGB", "range": [0, 1], "resize": "letterbox"},
 "output": {"format": "xyxy_score_class", "classes": ["bottle", "tip"], "coords": "input_pixels"},
 "postprocess": {"score_min": 0.25, "nms_iou": 0.5}}
```

### Python interfaces (`app/src/isabet/contracts.py`)

An interface (Protocol) says "what a part can do", not "how it does it". The real model and the fake model carry the same interface; the pipeline does not know which one is plugged in.

```python
from dataclasses import dataclass
from typing import Iterator, Protocol

import numpy as np


@dataclass(frozen=True)
class Frame:
    idx: int
    t_ms: int          # monotonically increasing time
    bgr: np.ndarray    # OpenCV image (BGR order)


@dataclass(frozen=True)
class Box:
    x1: float
    y1: float
    x2: float
    y2: float
    score: float
    cls: str           # "bottle" or "tip"


class FrameSource(Protocol):
    def frames(self) -> Iterator[Frame]: ...


class AudioSink(Protocol):
    def play(self, alert_id: str) -> None: ...


class TipDetector(Protocol):       # Model 2 or its fake
    def detect(self, frame: Frame) -> list[Box]: ...


class DropClassifier(Protocol):    # Model 3 or its fake
    def p_drop(self, frame: Frame, tip: Box) -> float: ...


class EventDetector(Protocol):     # B's event rules or a stand-in
    def update(self, measures: "FrameMeasures", tip: Box | None,
               p_drop: float | None) -> list["Event"]: ...
```

### Handoffs between A and B

B's evaluation tool reads A's frame log and result file; that is why the table has a second handoff from A to B. Both parts are done by the same two people; the handoffs stay written down as contracts, so each part can change without breaking the other.

| Who → whom | What | Format and location | When |
| --- | --- | --- | --- |
| A → B | Recording tool and recorded videos | `isabet record`; `/srv/isabet-data/raw/P07_S2_T05.*` | At the start of data collection |
| A → B | Frame log and session result | `frames.jsonl`, `result.json`, the `isabet run` command | Once the PC skeleton is done |
| B → A | Model files and a "what goes in, what comes out" description | `.ms` / `.onnx` + `model_card.json`; `manifest.json` in OBS | With every new model version |
| B → A | Rules and thresholds file | `shared/rules/rules.json`, schema-valid, via PR | Whenever the rules are updated |
| B → A | Address and usage of the cloud service | An OpenAPI document (the standard document that lists a service's endpoints and what they take and return) | When the cloud is added to Android |

## 7. Parallel work setup and agent rules

Three rules prevent conflicts: everyone works on their own user and their own clone; every folder has a single owner; the camera, speaker and phone belong only to the human at the machine.

### Clones, branches, worktrees

- **Clone:** Everyone clones the repo into their own home folder (`~/isabet`). Nobody works in someone else's folder.
- **Branch:** Your own line of work split off from the main code. When done, it returns to the main branch (`main`) via a PR (merge request). Names: `feat/recorder`, `feat/measures`, `fix/...`, `docs/...`.
- **Commit message:** A short message prefixed with its type, e.g. `feat(record): report real fps`. Makes the history easy to read and release notes easy to produce.
- **Language:** Everything that goes to GitHub (commit messages, branch names, PR titles and bodies, comments, code, docs) is in English.
- **PR:** Kept small (less than half a day of work). Not merged until CI is green; the other person takes a look; merged as a single commit (squash).
- **Staying current:** Every morning and before every PR, `git fetch && git rebase origin/main`.
- **Protecting main:** GitHub's "protected branch" feature is not available for private repos on the free plan; it is on GitHub Pro. If you have Pro through the student pack, turn it on; otherwise the rule stays written in AGENTS.md.

If one person runs two agents at once, they use git worktree. A worktree is a second desk for the same repo: separate folder, separate branch, shared history.

```bash
git worktree add ../isabet-wt/recorder -b feat/recorder
cd ../isabet-wt/recorder && make setup      # each desk gets its own .venv
# when done, back in the main clone:
git worktree remove ../isabet-wt/recorder
```

### Ownership table

| Folder or file | Owner | To change it |
| --- | --- | --- |
| `shared/` (schemas, rules, alerts, scenarios) and `contracts.py` | Shared | PR + approval from both people; schema, Python and Kotlin in the same PR |
| `app/src/isabet/io/`, `record/` | P1 (Enes) | P2 leaves a note |
| `perception/`, `measures/`, `infer/`, `guidance/`, `events/` (interface) | P2 | P1 leaves a note |
| `pipeline.py`, `cli.py` | P1 + P2 | Small PR, announce first |
| `mobile/` (`:core` and `:app`) | P1 (Enes) | P2 leaves a note |
| `Makefile`, `.github/`, `.pre-commit-config.yaml` | P2 | PR |
| `cloud/` (results API, deploy files) | P2 | P1 leaves a note |
| `tools/`, `docs/` | Whoever writes it | Free |

### Single-instance resources

| Resource | Who uses it | What agents do |
| --- | --- | --- |
| Webcam | Only Enes, at the machine | Work with recorded video; `person2` is not in the `video` group anyway |
| Speaker | Enes's desktop session | Use `--audio log` |
| Screen | Enes | Write to a file with `--out-video` |
| Phone (USB) | Enes | Build the APK; Enes installs it |
| CPU | Both | Long jobs processing dozens of videos are started one after another, not at the same time |

The remote person can view the annotated video in two ways. The first is to copy the file to their own computer: `scp person2@<machine>:/srv/isabet-data/derived/sample.mp4 .`. The second is to look at it in a browser:

```bash
# Person 2, on their own computer (opens the tunnel):
ssh -L 8101:localhost:8101 person2@<machine>
# Inside the same SSH session, on the machine:
python3 -m http.server 8101 --bind 127.0.0.1 --directory /srv/isabet-data/derived
# In their own browser: http://localhost:8101
```

Thanks to `--bind 127.0.0.1` this page is not exposed to the network; it is only visible through the SSH tunnel. If Enes needs the same, he uses port 8100 so the ports do not clash. To play in a browser, the video must be H.264 (§12).

### AGENTS.md

AGENTS.md is the rules file agents read first in every session; many coding agents recognize this name. Recent versions of Claude Code read AGENTS.md directly when there is no CLAUDE.md next to it. For older versions, a one-line `CLAUDE.md` (`@AGENTS.md`) sits next to it; this import works in both cases. The file is kept short; the Claude Code docs say adherence may drop for files longer than 200 lines.

```markdown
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
```

## 8. Work packages

A's eight items become eight work packages (WP1–WP8). Each package has its owner, its dependencies and its "done" criterion written down; following the PDF's exit-criterion logic, a package does not close until its criterion is met.

| Package | Owner | Depends on | Order |
| --- | --- | --- | --- |
| WP1 Environment | P1 the machine; everyone their own account | — | Today, first |
| WP2 Recording tool | P1 | WP1 | Today |
| WP3 Feasibility T1, T3, T5 | T1 and T3: P1 recording, P2 report; T5: P1 | WP2; the perception part of WP4; WP7 skeleton for T5 | T1 and T3 start today, T5 with Android |
| WP4 PC skeleton | P2 perception and measures; P1 live wiring | WP1, contracts | Today |
| WP5 Alerts and audio | P2 logic; P1 audio files and speaker | WP4 | Starts today |
| WP6 Model integration and fake model | P2 | Contracts; real models from B | Fake today, real one when B is ready |
| WP7 Android | P1 (`:core` and `:app`) | WP4–WP6 settled on PC; T5 | Following days |
| WP8 Demo | P1; P2 the backup flow | All | Last |

### WP1 — Environment

The work is in §3 and §4. The PDF's Phase 0 criterion is adapted to everyone working on the same machine.

**Done when:**

- `make doctor` is clean for both users.
- Enes sees face landmarks in a window on the live webcam with `make live`.
- Person 2 produces `frames.jsonl` from a video over SSH with `make run-file VIDEO=...`.
- In the Android phase: Android Studio opens; Person 2 builds the empty project headless with `./gradlew assembleDebug`.

### WP2 — Recording tool (`isabet record`)

The tool records from the webcam and stores the time of every frame. Both sides will use it for data collection.

- Through OpenCV's Linux camera driver (V4L2), first MJPG format, then 1920×1080 and 60 fps are requested. The fps the camera actually delivers is measured; the requested value is not trusted.
- Two threads are used. A thread is a second branch running at the same time in the same program. One reads from the camera, the other writes to disk; the queue between them is a buffer, so if writing slows down, reading does not drop frames.
- Three files are written under the same name: `P07_S2_T05.avi` (MJPG: every frame is a separate JPEG, easy to step forward and back frame by frame), `P07_S2_T05.frames.csv` (frame number and capture time) and `P07_S2_T05.meta.json` (camera, requested and actual fps, resolution, recorder, git version, date).
- The name is validated. Data recordings: `P07_S2_T05` (PDF format). Feasibility recordings: `T1_P01_A30` (test, person, angle) and `T3_P01_L2_R03` (test, person, location, repeat). Development clips: `dev01`, stored under `$ISABET_DATA/raw/dev/`, apart from data recordings. Unknown formats are rejected.
- Recording protocol: every recording starts with the person holding their LEFT hand up for 2 s. This lets anyone check mirroring from the video itself: in a non-mirrored video the raised left hand appears on the image's right side; if it appears on the left, the video is mirrored.
- `meta.json` carries `mirrored`: `false` for camera recordings (OpenCV frames are not mirrored); for phone imports the value given with `isabet record --import <video> --id <ID> --mirrored true|false`, or `null` (unknown) without the flag.
- The preview opens only if there is a screen. Space starts or stops recording, `q` quits.
- At the end of a recording a report is written: actual fps and number of dropped frames. A gap between two frames longer than 1.5 times the expected interval counts as a drop.
- The tool writes only under `$ISABET_DATA/raw` (data recordings; dev clips in `raw/dev`) and `$ISABET_DATA/feasibility`, never into the repo folder.
- Fallback: if frames drop at 1080p60, ffmpeg copies the stream without re-encoding and does not load the CPU (no preview):

```bash
ffmpeg -f v4l2 -input_format mjpeg -video_size 1920x1080 -framerate 60 -i /dev/video0 -c copy recording.mkv
```

**Done when:** In a 60-second test recording, dropped frames are under 1% \[Estimate\] or the drops are stated clearly in the report. Whoever records data for part B can do it with the five-line instructions in the README. If fps drops in dim light, it shows in the meta file; many webcams lengthen exposure in the dark and drop fps on their own.

### WP3 — Feasibility tests: T1, T3, T5

The PDF's Phase 1 rule applies: only artificial tears are used, and the tip never touches the eye. Per the PDF, only team members are recorded until ethics approval arrives. If T1's "at least 5 people" requirement needs people outside the team, settle it first with the team and the ethics application.

**T1 — Face model with the head tilted back** (P1 recording, P2 report script)

- Target angles are set per person, e.g. 0°, 15°, 30°, 45°, 60° back \[Estimate, team decides\]. 10 seconds are recorded at each angle (PDF).
- The angle is measured independently of MediaPipe, because MediaPipe cannot give an angle in a frame where it fails to find the face; taking the angle from it would hide failures.
- Practical method: an inclinometer app on a phone placed on top of the head (on a cap or a band). The phone is not placed on the forehead; it would cover part of the face.
- The angle is written into the file name: `T1_P01_A30`.
- `make t1-report DIR=/srv/isabet-data/feasibility/T1` computes, for each angle, the share of frames where the face was found and the stability of the iris diameter. Sudden jumps count as a sign of unreliability. Output: `docs/feasibility/T1.md` and a CSV.
- Pass criterion (PDF): face and iris are found in more than 95% of frames in the target angle range. If not, the camera or phone is tilted back too (PDF).

**T3 — Camera position and hand occlusion** (P1)

- Recordings are made at three positions (PDF): straight in front of the eye, slightly to the side, slightly below. Several drops are made at each position.
- `tools/frame_stepper.py` steps through the video frame by frame with the arrow keys. Keys mark "eye visible", "tip visible", "occluded", written to a CSV. This tool can be the basis for B's event labelling tool; decide this when the part B work packages are split.
- Pass criterion (PDF): at the moment of the drop, eye and tip are visible in the same frame. The camera position decision is written under `docs/decisions/`.

**T5 — Speed on the phone** (P1; needs the Android skeleton from WP7)

- Measurement app: CameraX, MediaPipe FaceLandmarker and a small model with MindSpore Lite. Camera, MediaPipe, model and total time are measured separately.
- The model is the small `.ms` file B will produce in T6. Speed depends on the model's architecture and input size, not on the weights; an untrained copy of the same architecture is enough.
- Until B's file arrives, the measurement setup is built with a ready-made `.ms` model from the MindSpore Lite samples.
- Tried on two phones (one Huawei, one other brand) and in different lighting.
- Pass criterion (PDF): total processing faster than 15 frames per second. If not, a smaller input is used; the model runs every N frames with tracking in between (PDF).

### WP4 — PC skeleton

- **Perception (P2):** FaceLandmarker, Tasks API, VIDEO mode. Options: `num_faces=1`, `output_face_blendshapes=True`, `output_facial_transformation_matrixes=True` (the "matrixes" spelling is MediaPipe's own). The image yields 478 points; the last 10 (468–477) are the iris points.
- **Model file:** `face_landmarker.task`, downloaded from the Hugging Face address on Google's Face Landmarker page. Its sha256 is written into the repo; `make setup` verifies the downloaded file against it.
- **Eye openness (P2):** EAR (Eye Aspect Ratio) is the ratio of the eye's vertical opening to its horizontal width. Formula and a worked example below. MediaPipe's `eyeBlinkLeft` and `eyeBlinkRight` scores are used as a second signal.
- **Which points:** 6 points are chosen per eye (two corners, two on the upper lid, two on the lower lid). The indices live in one place, `measures/landmarks.py`. They are verified by drawing the points on the frame and checking by eye.
- **Head angle (P2):** Pitch, yaw and roll are computed from the 4×4 transformation matrix MediaPipe returns. The PDF's OpenCV route (`solvePnP`) remains as a cross-check.
- **Scale and distance (P2):** The iris diameter is about 11.7 mm (PDF). From it follow the millimetre/pixel scale and the distance to the camera; step-by-step calculation in §11.
- **Calibration (P2, PDF):** 10–15 seconds on first start; the person's open-eye EAR and iris diameter are recorded and thresholds are scaled to the person.
- **Live wiring (P1):** Camera source, window drawing and the `make live` target.
- **Command:** `isabet run --source camera|file --video <path> --show --out-video <path> --audio speaker|log|none --tip-model fake-marker|scripted:<path>|onnx:<path>`

```latex
\mathrm{EAR} = \frac{\lVert p_2 - p_6 \rVert + \lVert p_3 - p_5 \rVert}{2\,\lVert p_1 - p_4 \rVert}
```

Here p1 and p4 are the eye corners, p2 and p3 the upper lid, p5 and p6 the lower lid points (Soukupová and Čech, 2016). Example: if the eye width |p1 − p4| = 30 pixels and the two vertical distances are 9 pixels each, EAR = (9 + 9) / (2 × 30) = 18 / 60 = 0.30; the eye is open. If the vertical distances drop to 2 pixels each as the eye closes, EAR = (2 + 2) / 60 = 4 / 60 ≈ 0.07; the eye is closed. If the person's open EAR is 0.30, the closed threshold is 0.30 × 0.6 = 0.18 (`ear.closed_ratio`, §6).

**Done when:** `frames.jsonl`, an annotated video and `result.json` come out of a recorded video. Unit tests for the measurement functions pass. In live mode the frame rate is shown on screen; target at least 25 fps \[Estimate\]. If needed, the image is downscaled before going to MediaPipe.

### WP5 — Alerts and audio

The state machine (P2) tracks which stage the app is in at any moment. Analogy: an elevator; on each floor only the buttons for that floor work.

1. **CALIBRATION:** 10–15 seconds; face and eye must be visible.
2. **SETUP:** Are face, eye and bottle visible; are light, distance and head angle in range. When all are fine, it moves to AIMING.
3. **AIMING:** Is the tip over the eye, is it too close to the eye. When a squeeze or drop event arrives, it moves to DROP.
4. **DROP:** Did it enter the eye, how many drops, did the tip touch — these are measured.
5. **EYE_CLOSED:** The "close your eye gently" alert and its timer (default 120 s); an alert if the eye is squeezed.
6. **RESULT:** Result notification and `result.json`.
7. **SECOND_DRUG_WAIT** (optional): at the end of the 300-second timer, "you can put in the second drug now".

If the face disappears during SETUP or AIMING, the state returns to SETUP. A drop event that arrives in SETUP after such a return from AIMING still moves it to DROP; in the first SETUP of a session it is ignored. If it disappears during EYE_CLOSED, the timer does not stop and the eye-closed time is recorded as "could not be measured" (suggestion).

The alert manager (P2) applies four rules:

- **Priority:** If two alerts are due at once, the higher-priority one plays (e.g. `TIP_TOO_CLOSE` 90, setup alerts 30).
- **Single voice:** A new sound does not start until the current one ends; only urgent alerts with priority 80 and above interrupt \[Estimate\].
- **Cooldown:** The same alert does not play again until `cooldown_s` has passed.
- **Persistence (debounce):** An alert does not play unless the condition lasts for `min_persist_ms`. Analogy: a doorbell should not ring three times because a hand trembled.

The safety rule is guarded by a test: `app/tests/test_safety.py` checks that in no scenario does a "one more drop" alert follow an uncertain result. In the first version this alert is not in the catalogue at all (`safety.redrop_prompt_enabled = false`).

Initial alert catalogue (the spoken texts are drafts; short sentences that ask for one thing, for elderly users). `alerts.json` is the source of truth; this table mirrors it:

| ID | Phase | Spoken text (tr) | Spoken text (en) |
| --- | --- | --- | --- |
| `FACE_NOT_VISIBLE` | setup | Yüzün görünmüyor. Kameraya doğru bak. | Your face is not visible. Look at the camera. |
| `LOOK_STRAIGHT` | setup (calibration) | Başını dik tut ve kameraya düz bak. | Hold your head upright and look straight at the camera. |
| `EYE_NOT_VISIBLE` | setup | Gözün görünmüyor. Elini ya da saçını gözünün önünden çek. | Your eye is not visible. Move your hand or hair away from your eye. |
| `BOTTLE_NOT_VISIBLE` | setup | Şişe görünmüyor. Şişeyi kameranın görebileceği yerde tut. | The bottle is not visible. Hold it where the camera can see it. |
| `LOW_LIGHT` | setup | Ortam karanlık. Işığı aç. | It is dark. Turn on the light. |
| `TOO_CLOSE` | setup | Kameraya biraz fazla yakınsın, biraz geri çekil. | You are a bit too close to the camera. Move back a little. |
| `TOO_FAR` | setup | Kameraya biraz yaklaş. | Move a little closer to the camera. |
| `TILT_HEAD_BACK` | setup | Başını biraz daha geriye yatır. | Tilt your head back a little more. |
| `HEAD_TILTED_TOO_FAR` | setup | Başını biraz öne getir. | Bring your head forward a little. |
| `HOLD_PHONE_STEADY` | setup (Android) | Telefonu sabit tut. | Hold the phone steady. |
| `TIP_NOT_OVER_EYE` | aiming | Şişenin ucu gözünün tam üstünde değil. | The bottle tip is not right above your eye. |
| `TIP_TOO_CLOSE` | aiming | Şişenin ucu gözüne çok yakın. Biraz uzaklaştır. | The bottle tip is too close to your eye. Move it away a little. |
| `CLOSE_EYE_GENTLY` | after_drop | Gözünü yavaşça kapat. Süre bitince haber vereceğim. | Close your eye gently. I will tell you when the time is up. |
| `DONT_SQUEEZE_EYE` | after_drop | Gözünü sıkma, hafifçe kapalı tut. | Do not squeeze your eye. Keep it gently closed. |
| `TIME_UP` | after_drop | Süre doldu. Gözünü açabilirsin. | Time is up. You can open your eye. |
| `WAIT_SECOND_DRUG` | second_drug | İkinci ilaç için biraz bekle, ben haber vereceğim. | Wait a little for the second drug. I will tell you when. |
| `SECOND_DRUG_READY` | second_drug | Şimdi ikinci ilacı damlatabilirsin. | You can put in the second drug now. |

Audio files (P1):

- **Quick draft:** Piper is an offline text-to-speech tool; the Python package is `piper-tts`, Turkish voices are under `tr_TR` (e.g. `tr_TR-dfki-medium`), English ones under `en_US` / `en_GB`. The package is now imported as `piper_tts`; the old `import piper` is being deprecated.
- **Automation:** `tools/make_audio.py` writes each language's text in alerts.json to `shared/audio/<lang>/<id lowercase>.wav`, with one Piper voice per language, with `PiperVoice.load(...)` and `synthesize_wav(...)`. `make audio` runs it; when a text changes, the audio is regenerated with one command.
- **License:** The license of the dataset the `tr_TR-dfki` voice was trained on (CC BY-NC-SA 4.0) does not allow commercial use; the voice is also not on Piper's list of voices suitable for commercial use. Not a blocker for the competition; a product would need a human voice.
- **Final version:** A human voice (PDF: prerecorded audio is the most reliable path). Quiet room, same person, same distance.
- **Format:** WAV, mono, 16-bit; PC and Android play the same files.
- **Playback on PC:** `sounddevice` (MediaPipe already brings it) and Python's own `wave` module are enough; no extra package needed.

**Done when:** Scenario tests produce the expected alert sequence in every scenario. The safety test passes. In live use the same alert does not repeat back to back. Every alert has an audio file; `make check` catches a missing file.

### WP6 — Plugging in B's models and the fake model (P2)

Each model gets a runner under `infer/`; they all carry the interface from §6. A single flag selects which one is plugged in: `--tip-model`.

| Option | What it does | When |
| --- | --- | --- |
| `scripted:<scenario>` | Reads the tip position and drop probability from a scenario file; the same result on every run | Tests and CI |
| `fake-marker` | Finds a small, brightly colored sticker attached next to the bottle tip with an OpenCV color threshold | Showing the live flow end to end before the model arrives |
| `keyboard` (event stand-in) | In live use the `d` key produces a "drop released" event | Until B's event rules arrive |
| `onnx:<file>` | Real model with ONNX Runtime | When B's first model arrives |
| `mslite:<file>` | Real model with MindSpore Lite's Python package | If Python 3.12 support is confirmed (§12) |

- The runner reads the model card and verifies the sha256. It prepares the input (size, color order, scale) and decodes the output according to the card; if the card does not match the schema, it raises a clear error.
- The `mindspore-lite` package on PyPI is old (2.0.0, Python 3.7 only). MindSpore Lite's Python package comes from MindSpore's own download page; if there is none for Python 3.12, ONNX Runtime is used on the PC. On Android, MindSpore Lite comes separately anyway (AAR).

**Done when:** Switching between fake and real model on the same video takes a single flag. When B's first model arrives, it runs without code changes.

### WP7 — Android app

- **Project (Enes, Android Studio):** Kotlin and Jetpack Compose; two modules: `:core` (pure Kotlin) and `:app`.
- **`:core` (P1):** Measures, state machine, alert manager, reading rules and alerts (kotlinx.serialization). Tested against `shared/fixtures/scenarios` to give exactly the same result as Python: `./gradlew :core:test`, no phone needed.
- **`:app` (P1):** Front camera with CameraX; MediaPipe Tasks Vision FaceLandmarker in LIVE\_STREAM mode; MindSpore Lite AAR for B's `.ms` files (version equal to the one in the model card).
- **Sensors:** Phone tilt from the gravity or accelerometer sensor, shake from the gyroscope; if it shakes, "hold the phone steady". Real head angle = angle measured by the camera + phone tilt (PDF); example in §11.
- **Audio and screens:** Short alert sounds are played with SoundPool (low latency). Screens as in the PDF: calibration, dropping, result, history, settings. History is kept locally first; the cloud comes in Phase 6.
- **Shared files:** The `shared/` folder is linked into the app's assets folder via Gradle configuration; no copy is kept.
- **Playback:** A video copied to the phone can be processed frame by frame (`MediaMetadataRetriever.getFrameAtIndex`, Android 9 and later). The PDF's "same result as the PC on the same test video" requirement is tested this way.
- **Pinning versions:** The MediaPipe docs write the dependency as `latest.release`; write that day's version number instead. On Maven a nightly build named `0.20230731` looked like the newest version because of its high number; if you see a number like that, do not pick it.
- **Huawei phone:** Google services may be missing. Since MediaPipe and MindSpore Lite come embedded in the app, it is expected to work \[Likely, PDF\]; verified in T5. The APK is installed with `adb install` instead of the Play Store.
- **Frame rate:** Most front cameras stay at 30 fps. On devices that support it, 60 fps is requested through Camera2 settings and the actual value is measured.

**Done when (PDF Phase 5):** The phone gives the same result as the PC on the test videos; faster than 15 frames per second in live use \[Estimate\].

### WP8 — Demo

- **Live flow (PDF Phase 8):** Setup, alerts in three stages, one miss, a tip contact on a mannequin head and the result screen.
- **Backup 1, playback:** The same software processes a recorded video and the sounds really play. If the live demo breaks, the same flow starts within a few seconds (PDF).
- **Backup 2, screen recording video:** OBS Studio for the PC (a screen recording program; not to be confused with Huawei Cloud's OBS storage service). For the phone, `scrcpy --record demo.mp4`; scrcpy mirrors the phone screen to the PC and records it.
- **Checklist:** Light, charge, cables, volume, backup videos ready on the desktop. The app works offline; the demo should not be connected to a network. The full checklist and the commands are in [docs/demo.md](demo.md).

**Done when (PDF Phase 8):** At least one rehearsal including the backup has been done.

## 9. Today's plan

Today proceeds in five blocks: joint setup, joint contracts, two parallel development blocks and a joint merge. Durations are estimates \[Estimate\]; agents speed up the code, but physical work such as setup and recording moves at human speed. The full Android app, real models, the cloud and the demo are not today's work.

&#91;embedded content: today's flow · 5 blocks, 2 lanes\]

In Block 0 the two people start on separate jobs and meet at the SSH door. Once the contracts are written, they work in blocks 2 and 3 without waiting for each other and come back together in Block 4.

**Block 0 — Setup (together, \~1 hour)**

- Enes: all of §3 (packages, user, SSH, data folder; Tailscale if needed).
- Person 2, at the same time, from their own computer: generates an SSH key and sends it to Enes. Opens an empty, private `isabet` repo on GitHub and adds Enes as a collaborator.
- As soon as SSH works, Person 2 builds and pushes the skeleton on their own account (commands below). Then Enes clones the repo; both do §4 and run `make doctor`.

```bash
gh repo clone <repo-owner>/isabet ~/isabet && cd ~/isabet
mkdir -p shared/{contracts,rules,alerts,audio/{tr,en},fixtures/scenarios} mobile models tools \
  docs/{decisions,feasibility,journal,notes}
uv init --package --name isabet --python 3.12 --vcs none app
cd app
uv add mediapipe onnxruntime jsonschema      # opencv, numpy and sounddevice come with MediaPipe
uv add --dev pytest ruff pre-commit
uv add --group tts piper-tts                  # only for generating audio
cd ..
# AGENTS.md, CLAUDE.md, Makefile, .gitignore, .pre-commit-config.yaml: with the content from §7 and §10
git add -A && git commit -m "chore: project skeleton"
git branch -M main && git push -u origin main
```

`--vcs none` stops `uv` from creating a second git repo inside `app/`. This resolution was tried on 13 December 2026: MediaPipe 1.4.0, OpenCV (contrib) 5.1.0.95, NumPy 2.5.5, ONNX Runtime 1.32.0 and sounddevice 0.5.6 locked cleanly on Python 3.12.

**Block 1 — Contracts (together, \~1 hour)**

- `shared/contracts/*.schema.json`, `rules.json` 0.1.0 (the values in §6), `alerts.json` (the catalogue in §8) and `contracts.py` are written.
- A single PR is opened, both approve it, it goes into main. From then on everyone works in their own folders.

**Block 2 — Parallel development I (\~2–3 hours)**

- Enes: recording tool (WP2) and fps report; draft audio with Piper; T1 recordings (team members, different angles) and T3 recordings (three positions).
- Person 2: perception and measures (WP4); `frames.jsonl` and annotated video from a file; unit tests; the `t1-report` script; the CI workflow.

**Block 3 — Parallel development II (\~2 hours)**

- Enes: live mode (`make live`: camera → pipeline → window and speaker); the `fake-marker` and `keyboard` stand-ins.
- Person 2: state machine and alert manager (WP5); scenario files; safety test; `scripted` fake models (WP6).

**Block 4 — Merge (together, \~45 minutes)**

- The T1 report is run on Enes's recordings. The live flow is tried end to end: with the color-labelled bottle and the `d` key.
- `docs/journal/2026-12-13.md` is written: what got done, what is left, which threshold changed.
- Tomorrow's work is chosen: the T3 decision, the Android skeleton (WP7), T5 preparation.

### End-of-day criteria

- [ ] Both users connect over SSH; `make check` passes for both; CI is green.
- [ ] The recording tool records 1080p; there is a report of actual fps and dropped frames.
- [ ] `frames.jsonl` and an annotated video come out of a video.
- [ ] Team members' recordings for T1 are taken and the first report is out.
- [ ] Scenario tests and the safety test pass.
- [ ] In live mode, setup alerts (no face, too far or too close, head angle) play from the speaker.

## 10. Automation: Makefile, pre-commit, CI, tests

The backbone of automation is single-command jobs: humans and agents run the same `make` targets, and the same checks run automatically on every commit and every PR. Analogy: the guard at the door (pre-commit) checks every commit, a second guard (CI) checks every PR.

### Makefile targets

| Target | What it does | Can an agent run it |
| --- | --- | --- |
| `make setup` | `uv sync --locked`; installs the pre-commit hooks; downloads `face_landmarker.task` and verifies its sha256 | Yes |
| `make doctor` | Python version, packages, model file, `$ISABET_DATA` write access, camera list, audio device, `ANDROID_HOME` and `JAVA_HOME` | Yes |
| `make fmt`, `make lint` | Formatting and linting with Ruff; JSON schema check | Yes |
| `make test` | `pytest -m "not data and not live"` | Yes |
| `make check` | lint + test + does every alert have an audio file; required before commit | Yes |
| `make run-file VIDEO=<path>` | Processes a recorded video: `frames.jsonl`, annotated video, `result.json` | Yes |
| `make t1-report DIR=<folder>` | T1 report | Yes |
| `make test-data` | Tests on real videos (`pytest -m data`) | Yes, only on this machine |
| `make audio` | Generates WAV files for every language in `alerts.json` | Yes |
| `make android` | Copies model files into assets (outside git), `./gradlew :core:test :app:assembleDebug` | Yes |
| `make record ID=<name>` | Recording tool | No, human |
| `make live` | Live mode: camera, window, speaker | No, human |
| `make install-phone` | Installs the APK on the phone on USB | No, human |

The core of the Makefile is below. The `.RECIPEPREFIX` on the first line lets recipe lines start with `>` instead of TAB, so the Makefile does not break even if copy-paste loses the TAB. `MODEL_SHA256` is filled in from the `sha256sum` output after the first download; until then the check deliberately fails.

```makefile
.RECIPEPREFIX = >
SHELL := /bin/bash
ISABET_DATA ?= /srv/isabet-data
export ISABET_DATA
RUN := uv run --project app
MODEL := $(ISABET_DATA)/models/face_landmarker.task
MODEL_URL := https://huggingface.co/litert-community/MediaPipe-FaceLandmarker/resolve/main/face_landmarker.task
MODEL_SHA256 := SET-AFTER-FIRST-DOWNLOAD

.PHONY: setup doctor fmt lint test check run-file t1-report test-data audio android record live install-phone

setup:
> uv sync --project app --locked
> $(RUN) pre-commit install
> test -f $(MODEL) || curl -fL -o $(MODEL) $(MODEL_URL)
> echo "$(MODEL_SHA256)  $(MODEL)" | sha256sum -c -

doctor:
> $(RUN) isabet doctor

fmt:
> $(RUN) ruff format app tools

lint:
> $(RUN) ruff check app tools
> $(RUN) pre-commit run check-jsonschema --all-files

test:
> $(RUN) pytest app/tests -m "not data and not live"

check: lint test
> $(RUN) isabet check-audio

run-file:
> $(RUN) isabet run --source file --video $(VIDEO) --audio log --out-dir $(ISABET_DATA)/derived

t1-report:
> $(RUN) python tools/t1_report.py $(DIR)

test-data:
> $(RUN) pytest app/tests -m data

audio:
> uv run --project app --group tts python tools/make_audio.py

android:
> mkdir -p mobile/app/src/main/assets && cp $(MODEL) mobile/app/src/main/assets/
> cd mobile && ./gradlew :core:test :app:assembleDebug

record:
> $(RUN) isabet record --id $(ID)

live:
> $(RUN) isabet run --source camera --show --audio speaker

FLAVOR ?= classic
install-phone:
> adb install -r mobile/app/build/outputs/apk/$(FLAVOR)/debug/app-$(FLAVOR)-debug.apk
```

### pre-commit

pre-commit is the door guard that runs the checks at every `git commit`; if a check fails, there is no commit. The versions are the latest tags as of 13 December 2026; update them later with `pre-commit autoupdate`.

```yaml
repos:
  - repo: https://github.com/pre-commit/pre-commit-hooks
    rev: v6.0.0
    hooks:
      - id: check-added-large-files
        args: [--maxkb=2048]
      - id: check-json
      - id: check-yaml
      - id: detect-private-key
      - id: end-of-file-fixer
  - repo: https://github.com/astral-sh/ruff-pre-commit
    rev: v0.17.7
    hooks:
      - id: ruff-check
      - id: ruff-format
  - repo: https://github.com/python-jsonschema/check-jsonschema
    rev: 0.40.0
    hooks:
      - id: check-jsonschema
        name: rules.json schema
        files: ^shared/rules/rules\.json$
        args: [--schemafile, shared/contracts/rules.schema.json]
      - id: check-jsonschema
        name: alerts.json schema
        files: ^shared/alerts/alerts\.json$
        args: [--schemafile, shared/contracts/alerts.schema.json]
  - repo: local
    hooks:
      - id: no-data-files
        name: Video, image and model files may not enter the repo
        entry: This file belongs under /srv/isabet-data, not in the repo
        language: fail
        files: \.(mp4|avi|mkv|mov|jpg|jpeg|png|bmp|task|ms|onnx)$
        exclude: ^(docs/img/|mobile/app/src/main/res/)
```

Ruff 0.17 also formats Python code blocks inside Markdown files. A root `ruff.toml` (`extend-exclude = ["docs"]`) keeps it away from the code samples in `docs/`.

### .gitignore

The Android template generates app icons as images under `res/`; the image ban deliberately leaves that folder and `docs/img/` out.

```gitignore
# data never enters the repo
*.mp4
*.avi
*.mkv
*.mov
*.jpg
*.jpeg
*.png
!docs/img/**
!mobile/app/src/main/res/**
# model files live in the data folder or in OBS
*.task
*.ms
*.onnx
# environments and caches
.venv/
__pycache__/
.pytest_cache/
.ruff_cache/
# Android
mobile/.gradle/
mobile/**/build/
mobile/local.properties
# secrets
.env
*.keystore
*.jks
```

### CI (GitHub Actions)

On every PR, CI spins up a clean Ubuntu 24.04 on GitHub's servers and runs setup and tests from scratch. That ends the "it worked on my machine" problem. CI has no real video or model files; only synthetic tests run. A free personal account gets 2,000 minutes a month for private repos; this workflow takes a few minutes.

```yaml
name: ci
on:
  pull_request:
  push:
    branches: [main]
jobs:
  python:
    runs-on: ubuntu-24.04
    steps:
      - uses: actions/checkout@v7
      - uses: astral-sh/setup-uv@v10.4.2
      - run: sudo apt-get update && sudo apt-get install -y libportaudio2 libgl1
      - run: uv sync --project app --locked
      - run: uv run --project app ruff check app tools
      - run: uv run --project app pytest app/tests -m "not data and not live"
  android:
    runs-on: ubuntu-24.04
    steps:
      - uses: actions/checkout@v7
      - uses: actions/setup-java@v6
        with:
          distribution: temurin
          java-version: '21'
      - uses: gradle/actions/setup-gradle@v6
      - run: cd mobile && ./gradlew :core:test :app:assembleDebug
```

The `astral-sh/setup-uv` repo does not publish a short version tag like `v10`; the full version (`v10.4.2`) must be written. The short tags of the other three actions (`v7`, `v6`) exist.

### Test layers

| Layer | What it tests | Input | Where it runs |
| --- | --- | --- | --- |
| Unit | EAR, angle, distance; the alert manager's rules | Small hand-written point sets | CI and everyone |
| Scenario | State machine and alert order | `shared/fixtures/scenarios/*.json` (synthetic measurement series) | CI; Python and Kotlin use the same files |
| Safety | "One more drop" never appears in an uncertain situation | Scenarios and edge cases | CI |
| Data | MediaPipe and the pipeline on real video | `/srv/isabet-data` | Only on this machine: `make test-data` |
| Live | Camera, audio, window | Human | With a checklist |

The expected outputs in scenario files are "golden outputs": when behaviour changes on purpose, they are regenerated and the diff is reviewed by eye in the PR. Only programmatically generated synthetic point and measurement series enter the repo. Point series derived from real people also count as data and stay in `/srv/isabet-data`.

Every output file (`meta.json`, `result.json`) carries the app version, `rules_version`, model versions and the git commit. That way it is always traceable which result came from which software.

## 11. Calculations step by step

Where the numbers in the plan come from is shown here step by step. Values tagged \[Estimate\] are measured and updated with the first recording.

### Frame time budget

One second is 1000 ms; dividing by the frame rate gives the time available per frame.

- 60 fps: 1000 / 60 = 16.7 ms
- 30 fps: 1000 / 30 = 33.3 ms
- 15 fps (the PDF's lower bound for the phone): 1000 / 15 = 66.7 ms

In live use, MediaPipe, measures, model and alerts must fit into this time. 16.7 ms at 60 fps can be hard on the CPU; then recording stays at 60 fps and live processing takes every second frame.

The PDF's "at 30 fps a drop is visible in about 2 frames, at 60 fps in 4 frames" describes the same duration: 2 × 33.3 = 66.7 ms and 4 × 16.7 = 66.7 ms. So a drop stays in the image for about 67 ms.

### USB bandwidth: why 1080p60 needs MJPG

In uncompressed YUYV format each pixel takes 2 bytes.

1. Pixels in a frame: 1920 × 1080 = 2,073,600
2. Size of a frame: 2,073,600 × 2 bytes = 4,147,200 bytes ≈ 4.15 MB
3. 60 frames per second: 4.15 MB × 60 ≈ 248.8 MB/s, i.e. about 1.99 Gbit/s
4. USB 2.0's theoretical limit is 480 Mbit/s = 480 / 8 = 60 MB/s

248.8 MB/s is more than four times 60 MB/s; even 1080p30 is 124.4 MB/s. That is why USB 2.0 webcams deliver 1080p at high fps only as compressed MJPG. Hence the recording tool asks for MJPG.

### Disk needs

The size of an MJPG frame depends on scene and quality; 150–300 KB at 1080p is assumed \[Estimate\]. After the first recording the real value is measured with `du -h`.

1. Per second: 60 × 0.15–0.3 MB = 9–18 MB
2. One 10-second trial: 90–180 MB
3. The PDF's first round: about 10 people × 10–20 drops = 100–200 trials
4. Lower bound: 100 × 90 MB = 9 GB; upper bound: 200 × 180 MB = 36 GB

Together with T1 and T3 recordings and processed outputs, reserve at least 50 GB of free space under `/srv` \[Estimate\].

### Iris scale and distance to the camera

A camera sees distant objects smaller; a single camera-specific number defines this relationship: the focal length in pixels (f). f is measured once. An object of width W is held at distance D from the camera, and its width in the image is read as w pixels:

```latex
f = \frac{w \times D}{W}
```

Example: the short side of an A4 sheet is W = 210 mm (A4 is 210 × 297 mm). The sheet is held at D = 500 mm and appears as w = 576 pixels in the image. f = 576 × 500 / 210 = 288,000 / 210 ≈ 1371 pixels.

Then the iris diameter is measured in pixels in every frame and compared with the real diameter (11.7 mm, PDF):

```latex
d = \frac{f \times 11.7}{\text{iris}_{px}}
```

- Distance: with a 40-pixel iris, d = 1371 × 11.7 / 40 = 16,040.7 / 40 ≈ 401 mm, i.e. about 40 cm.
- Scale: 11.7 / 40 ≈ 0.29 mm/pixel. At this scale, 30 pixels between the tip and the eye centre are 30 × 0.29 ≈ 8.8 mm. This is an approximation that assumes the tip is at roughly the same depth as the eye.
- f depends on the resolution the image is processed at. If the image is downscaled from 1920 to 960 pixels wide, f halves too: 1371 × 960 / 1920 ≈ 686 pixels. Because the iris also halves, the distance does not change, as long as both are measured at the same resolution.
- Iris diameter varies a little between people; the distance is therefore approximate. f is measured separately for each camera and each phone.

### Phone tilt and real head angle

Android's gravity sensor gives acceleration on three axes (m/s²). A phone lying screen-up on a table reads about +9.81 on z. When an upright phone tilts back by θ, the values become y = 9.81 × cos θ and z = 9.81 × sin θ; the tilt is computed back from them:

```latex
\theta = \operatorname{atan2}(z,\; y)
```

Example: if y = 9.48 and z = 2.54 are read, z / y = 0.268 and θ = atan(0.268) ≈ 15.0°. If the camera measures the head as tilted back 30° relative to itself, by the PDF's formula the real head angle = 30° + 15° = 45°. The direction of the signs (which tilt is plus, which minus) is pinned down in code with a unit test.

### Alert latency budget

The PDF's target is less than half a second (500 ms) between an event and the spoken alert \[Estimate\]. This time consists of four parts; approximate values for 30 fps:

| Part | Urgent alert | Normal alert | Source |
| --- | --- | --- | --- |
| Camera delivering the frame | 67 ms | 67 ms | 2 frames × 33.3 ms \[Estimate\] |
| Processing | 33 ms | 33 ms | 30 fps frame budget |
| Persistence wait (`min_persist_ms`) | 100 ms | 300 ms | `alerts.json` and `rules.json` (§6) |
| Sound coming out of the speaker | 100 ms | 100 ms | Audio system latency \[Estimate\] |
| **Total** | **300 ms** | **500 ms** | Sum |

The urgent alert stays comfortably under the target; the normal alert is right at the limit. That is why event alerts such as tip contact are kept in the urgent class. The real latency is measured from `frames.jsonl`: the difference between the time of the event frame and the time of the audio command.

## 12. Risks, common mistakes and items to confirm

Team A's risks come mostly from hardware and version compatibility; the early sign and fallback plan for each are below. The common mistakes list collects the traps agents fall into most often too.

### Risks and fallback plans

| Risk | Early sign | Fallback plan |
| --- | --- | --- |
| Webcam does not deliver 1080p60, or fps drops in the dark | `v4l2-ctl` listing; actual fps in the recording report | Better light (PDF: ring light), 720p60, ffmpeg copy recording |
| The face is lost when the head tilts back | Rate under 95% in T1 | The camera or phone is tilted back too (PDF); the target angle range is narrowed |
| The frame budget is exceeded in live use | Live fps under 25 \[Estimate\] | Process a downscaled image; process every second frame |
| MindSpore Lite's Python package does not support Python 3.12 | MindSpore download page | ONNX Runtime on the PC; MindSpore Lite stays on Android |
| B's models are late | No model card yet | Flow and alerts are finished with fake models; the demo for the jury still needs a real model |
| Agents conflict on the same files | Frequent merge conflicts in PRs | The ownership table is tightened; contract changes are collected in a single PR |
| The app does not run on the Huawei phone | T5 | Continue with another Android phone; a separate app for HarmonyOS NEXT in a second stage (PDF) |

### Common mistakes

1. **`pip install` fails with "externally-managed-environment".** The system Python is protected; packages are added with `uv add`.
2. **`opencv-python` is added separately.** MediaPipe already brings `opencv-contrib-python`; the two overwrite the same `cv2` folder and odd errors appear.
3. **Old sample code written with `mp.solutions`.** According to the MediaPipe team this API was removed as of 0.10.30; use the Tasks API.
4. **BGR and RGB get mixed up.** OpenCV gives frames in BGR order, MediaPipe wants RGB: `cv2.cvtColor(frame, cv2.COLOR_BGR2RGB)`, then `mp.Image(image_format=mp.ImageFormat.SRGB, data=rgb)`.
5. **Timestamps go backwards in VIDEO mode.** The timestamp must always increase; use the frame time for recorded video and the read time for live.
6. **The webcam stays at a low fps.** First set the MJPG format, then resolution and fps; if the order is wrong the camera may stay in a slow format.
7. **"Device busy" error.** The camera opens for one program at a time; a second program cannot get it.
8. **No window or audio over SSH.** This is expected; Person 2's agent uses `--out-video` and `--audio log`.
9. **The OpenCV window does not open.** Ubuntu 24.04's desktop session is mostly Wayland; if a Qt error appears, try `QT_QPA_PLATFORM=xcb`.
10. **The browser does not play the annotated video.** OpenCV from pip may not be able to write H.264. The video is written as MJPG and converted for viewing: `ffmpeg -i input.avi -c:v libx264 -pix_fmt yuv420p output.mp4`.
11. **The model does not load on the phone.** B's MindSpore Lite converter and the AAR on Android must be the same version; the model card carries this version.
12. **Cannot write to `/srv/isabet-data`.** Group membership takes effect in a new session; log out and back in.
13. **"OBS" confusion.** Huawei Cloud OBS is a storage service; OBS Studio is a screen recording program.
14. **The phone connection drops by itself.** Two users' `adb` servers clash on the same port; Person 2 needs `ANDROID_ADB_SERVER_PORT=5038` (§4).

### To confirm (part A)

- [ ] Does the webcam really deliver 1080p60 MJPG (`v4l2-ctl`)?
- [ ] Does MindSpore Lite's Python package (MindSpore download page) support Python 3.12? If not, ONNX Runtime is used on the PC.
- [ ] Is the MindSpore Lite AAR version on Android the same as B's converter version?
- [ ] The version number of the MediaPipe Android library to pin (Maven).
- [ ] The relationship between T1's "at least 5 people" requirement and ethics approval (team decision).
- [ ] Does the Huawei phone to be tested run Android apps, given its model and operating system (PDF: HarmonyOS NEXT does not \[Likely\])?
- [ ] Do the competition rules allow non-Huawei ready-made models such as MediaPipe? Critical for A: the face model on PC and Android is MediaPipe.
- [ ] Turkish audio: human voice or TTS; the license of the TTS voice.
- [ ] Does the repo owner have GitHub Pro (student pack)? If so, turn on `main` protection.

### Sources

Version information was verified on 13 December 2026: Python dependencies were locked with `uv` for Python 3.12, MediaPipe 1.4.0's Tasks API was installed and inspected, the tags of the GitHub actions and pre-commit hooks were read directly from their repos, and the Makefile and pre-commit configuration were tried out. Source document: Isabet — Project Plan (PDF).

- [MediaPipe Face Landmarker: model download address, 478 points, blendshapes and transformation matrix](https://developers.google.com/edge/mediapipe/solutions/vision/face_landmarker)
- [MediaPipe issue #6192: removal of the Solutions API](https://github.com/google-ai-edge/mediapipe/issues/6192)
- [MediaPipe issue #5588: misleading version number on Maven](https://github.com/google-ai-edge/mediapipe/issues/5588)
- [PyPI: mediapipe](https://pypi.org/project/mediapipe) · [PyPI: mindspore-lite (old 2.0.0)](https://pypi.org/project/mindspore-lite) · [PyPI: piper-tts](https://pypi.org/project/piper-tts)
- [Ubuntu bug 2069041: SSH socket activation and port changes on 24.04](https://bugs.launchpad.net/bugs/2069041)
- [GitHub: which plans include protected branches](https://docs.github.com/en/repositories/configuring-branches-and-merges-in-your-repository/managing-protected-branches/about-protected-branches)
- [GitHub plans: Actions minutes](https://docs.github.com/en/get-started/learning-about-github/githubs-plans)
- [Android Gradle plugin 9.0 release notes: at least JDK 17 and Gradle 9.1](https://developer.android.com/build/releases/agp-9-0-0-release-notes)
- [Claude Code docs: CLAUDE.md, AGENTS.md and @ imports](https://code.claude.com/docs/en/memory)
- [Open source Turkish TTS models and their licenses (Piper tr\_TR-dfki)](https://www.ssdnodes.com/learn/open-source-turkish-tts-models-compared)
- Soukupová, T. and Čech, J. (2016). Real-Time Eye Blink Detection using Facial Landmarks. Source of the EAR formula.
