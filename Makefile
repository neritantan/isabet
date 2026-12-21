.RECIPEPREFIX = >
SHELL := /bin/bash
ISABET_DATA ?= /srv/isabet-data
export ISABET_DATA
RUN := uv run --project app
# The cloud results API is its own uv project (docs/cloud.md).
CLOUD := uv run --project cloud/api --locked
# Shared by make demo (live) and make demo-replay (recorded video).
DEMO_ARGS := --tip-model fake-marker:green --rules-override shared/rules/demo.json
MODEL := $(ISABET_DATA)/models/face_landmarker.task
MODEL_URL := https://huggingface.co/litert-community/MediaPipe-FaceLandmarker/resolve/main/face_landmarker.task
MODEL_SHA256 := 64184e229b263107bc2b804c6625db1341ff2bb731874b0bcc2fe6544e0bc9ff

.PHONY: setup model doctor fmt lint test check scenarios check-scenarios measures-fixture check-measures run-file t1-report run-report marker-diag model-card tip-eval test-data audio android record live demo demo-replay install-phone phone-cam

setup:
> uv sync --project app --locked
> uv sync --project cloud/api --locked
> $(RUN) pre-commit install
> $(MAKE) model

# Downloads face_landmarker.task if missing and verifies its sha256 (also used by CI).
model:
> mkdir -p $(dir $(MODEL))
> test -f $(MODEL) || curl -fL -o $(MODEL) $(MODEL_URL)
> echo "$(MODEL_SHA256)  $(MODEL)" | sha256sum -c -

doctor:
> $(RUN) isabet doctor

fmt:
> $(RUN) ruff format app tools cloud

lint:
> $(RUN) ruff check app tools cloud
> $(RUN) ruff format --check app tools cloud
> $(RUN) pre-commit run check-jsonschema --all-files

test:
> $(RUN) pytest app/tests -m "not data and not live"
> $(CLOUD) pytest -q cloud/api/tests

check: lint check-scenarios check-measures test
> $(RUN) isabet check-audio

# Golden scenario outputs (shared/fixtures/scenarios): regenerate after a rule or
# behaviour change, then review the diff. check-scenarios fails if they are stale.
scenarios:
> $(RUN) python tools/make_scenarios.py

check-scenarios:
> $(RUN) python tools/make_scenarios.py --check

# The Python measures on synthetic frames, which the Kotlin port must match
# (mobile/core MeasuresTest): regenerate after a measure change. check-measures
# fails if the fixture is stale.
measures-fixture:
> $(RUN) python tools/make_measure_fixture.py

check-measures:
> $(RUN) python tools/make_measure_fixture.py --check

run-file:
> $(RUN) isabet run --source file --video $(VIDEO) --audio log --out-dir $(ISABET_DATA)/derived/$(basename $(notdir $(VIDEO))) $(if $(FOCAL_PX),--focal-px $(FOCAL_PX)) $(if $(ASSUME_FOCAL_PX),--assume-focal-px $(ASSUME_FOCAL_PX)) $(if $(MIRRORED),--mirrored $(MIRRORED))

t1-report:
> $(RUN) python tools/t1_report.py $(DIR)

# Summary of one run folder (file or live): stdout and $(RUN_DIR)/report.md.
run-report:
> $(RUN) python tools/run_report.py $(RUN_DIR)

# Fake-marker diagnostics on a live run (raw video saved): RUN_DIR/check/.
# NEGATIVES=40-320,680-730: frames with no bottle (checked by eye); TUNE=1.
MARKER ?= red
marker-diag:
> $(RUN) python tools/marker_diag.py $(RUN_DIR) --marker $(MARKER) --save 8 \
>   $(if $(NEGATIVES),--negatives $(NEGATIVES)) $(if $(TUNE),--tune)

# model_card.json for $(ISABET_DATA)/models/$(NAME)/ from its model_info.json
# (isabet-train): VERSION (default 0.1.0); FORCE=1 replaces an existing card;
# MSLITE: the MindSpore Lite version for the card (Android must match it), e.g.
# make model-card NAME=uc VERSION=0.1.0 MSLITE=2.11.0
VERSION ?= 0.1.0
model-card:
> $(RUN) python tools/card_from_info.py $(ISABET_DATA)/models/$(NAME) --version $(VERSION) \
>   $(if $(MSLITE),--mindspore-lite-version $(MSLITE)) $(if $(FORCE),--force)

# Tip model against green-ring live runs (fake-marker:green): each REF's raw video
# is run again with --tip-model onnx:$(CARD), output in
# $(ISABET_DATA)/derived/eval/<model>_<version>/ (eval.json, report.md).
# NO_RUN=1 compares the candidate runs already there. OFFSET_MM_MAX: gate limit
# on the median ring-to-tip offset (tool default 10 mm), e.g.
# make tip-eval CARD=$(ISABET_DATA)/models/uc/model_card.json \
#   REFS="$(ISABET_DATA)/derived/rehearsal_01" OFFSET_MM_MAX=7
tip-eval:
> $(RUN) python tools/tip_eval.py --card $(CARD) $(REFS) $(if $(NO_RUN),--no-run) \
>   $(if $(OFFSET_MM_MAX),--offset-mm-max $(OFFSET_MM_MAX))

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

# The demo (docs/demo.md): red-stripe tip preset and the demo rules. Live-only
# flags (--no-save-video) stay out of DEMO_ARGS so make demo-replay can reuse it.
demo:
> $(RUN) isabet run --source camera --show --audio speaker $(DEMO_ARGS) \
>     --no-save-video

# Demo backup: replay a live run (RUN_DIR: its raw video, frames.jsonl and
# run.json) with its key-press DROPs, its mirroring and f_px, the overlay and the
# sounds; d or space adds a DROP, q stops. Output in $(RUN_DIR)/replay. Refused
# if the raw video dropped frames (tools/replay_args.py). The tips are the ones
# the live run logged (TIP=log): the H.264 raw video fades a small marker, so
# searching it again loses tips. TIP=search searches the video with the
# DEMO_ARGS fake-marker instead (a later --tip-model wins).
TIP ?= log
demo-replay:
> args=$$($(RUN) python tools/replay_args.py $(RUN_DIR)) && \
> $(RUN) isabet run --source file $$args \
>     --out-dir $(RUN_DIR)/replay --events-from $(RUN_DIR)/frames.jsonl \
>     $(DEMO_ARGS) $(if $(filter log,$(TIP)),--tip-model log:$(RUN_DIR)/frames.jsonl) \
>     --audio speaker --show

# Phone front camera into /dev/video10 via scrcpy: MODE=normal (30 fps, upright) or
# MODE=fast (up to 120 fps, sideways: record with --rotate 270). Run it at the machine.
phone-cam:
> tools/phone_cam.sh $(MODE)

install-phone:
> adb install -r mobile/app/build/outputs/apk/debug/app-debug.apk
