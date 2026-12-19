"""Checks that the contract files under shared/ match their schemas."""

import dataclasses
import json
from pathlib import Path

import pytest
from isabet.contracts import Event, FrameMeasures, Point
from jsonschema import Draft202012Validator
from referencing import Registry, Resource

SHARED = Path(__file__).resolve().parents[2] / "shared"
CONTRACTS = SHARED / "contracts"
SCHEMAS = sorted(CONTRACTS.glob("*.schema.json"))


def load(path: Path):
    return json.loads(path.read_text(encoding="utf-8"))


# Schemas refer to each other by relative $ref (scenario -> frame_log).
REGISTRY = Registry().with_resources(
    (load(p)["$id"], Resource.from_contents(load(p))) for p in SCHEMAS
)


def validator(name: str) -> Draft202012Validator:
    return Draft202012Validator(
        load(CONTRACTS / f"{name}.schema.json"),
        registry=REGISTRY,
        format_checker=Draft202012Validator.FORMAT_CHECKER,
    )


def errors(name: str, instance) -> list[str]:
    return [e.message for e in validator(name).iter_errors(instance)]


def test_all_schemas_exist():
    names = {p.name.removesuffix(".schema.json") for p in SCHEMAS}
    assert names == {
        "rules",
        "alerts",
        "model_card",
        "frame_log",
        "session_result",
        "scenario",
        "recording_meta",
        "run",
    }


@pytest.mark.parametrize("path", SCHEMAS, ids=lambda p: p.name)
def test_schema_valid_and_schema_version_required(path):
    schema = load(path)
    assert schema["$schema"] == "https://json-schema.org/draft/2020-12/schema"
    Draft202012Validator.check_schema(schema)
    assert "schema_version" in schema["required"]


def test_rules_json_matches_schema():
    assert errors("rules", load(SHARED / "rules/rules.json")) == []


def test_alerts_json_matches_schema():
    assert errors("alerts", load(SHARED / "alerts/alerts.json")) == []


def test_alert_ids_unique():
    ids = [a["id"] for a in load(SHARED / "alerts/alerts.json")["alerts"]]
    assert len(ids) == len(set(ids))


ALERTS = load(SHARED / "alerts/alerts.json")["alerts"]
RULES = load(SHARED / "rules/rules.json")
# "One more drop" in every language the alert texts carry.
ONE_MORE_DROP = {"tr": "damla daha", "en": "one more drop"}


def test_no_one_more_drop_alert():
    for a in ALERTS:
        for lang, text in a["text"].items():
            for phrase in ONE_MORE_DROP.values():
                assert phrase not in text.casefold(), (a["id"], lang)


def test_every_alert_has_text_in_default_language():
    for a in ALERTS:
        assert RULES["language"] in a["text"], a["id"]


def test_audio_file_name_follows_id():
    for a in ALERTS:
        assert a["audio"] == a["id"].lower() + ".wav", a["id"]


def _alert_with_text(text):
    return {
        "schema_version": 1,
        "alerts": [
            {
                "id": "X",
                "phase": "after_drop",
                "text": text,
                "audio": "x.wav",
                "priority": 30,
                "cooldown_s": 4,
                "min_persist_ms": 300,
            }
        ],
    }


@pytest.mark.parametrize(
    "text",
    [
        {"tr": "Bir DAMLA DAHA damlat.", "en": "Fine."},
        {"tr": "Tamam.", "en": "Put in One More Drop."},
    ],
    ids=["tr", "en"],
)
def test_schema_rejects_one_more_drop_text(text):
    assert errors("alerts", _alert_with_text(text))


def test_schema_requires_tr_and_en():
    assert errors("alerts", _alert_with_text({"tr": "Tamam."}))
    assert errors("alerts", _alert_with_text("Tamam."))


def test_redrop_disabled():
    assert RULES["safety"]["redrop_prompt_enabled"] is False


# The sample records from §6 must match the schemas.
FRAME = {
    "schema_version": 1,
    "t_ms": 1533,
    "i": 92,
    "face": True,
    "ear_l": 0.29,
    "ear_r": 0.31,
    "blink": False,
    "pitch_deg": 34.2,
    "yaw_deg": -3.1,
    "roll_deg": 1.0,
    "iris_px": 41.0,
    "mm_per_px": 0.285,
    "dist_mm": 391,
    "eye_l": {"x": 1012.5, "y": 498.0},
    "eye_r": {"x": 868.0, "y": 501.25},
    "blink_score_l": 0.04,
    "blink_score_r": 0.05,
    "squint_score_l": 0.1,
    "squint_score_r": 0.12,
    "face_luma": 118.5,
    "face_width_px": 390.0,
    "tip": {"x": 812, "y": 455, "score": 0.81},
    "p_drop": None,
    "events": [],
    "state": "AIMING",
    "alerts": ["TIP_NOT_OVER_EYE"],
}


def test_frame_log_sample():
    assert errors("frame_log", FRAME) == []


RESULT = {
    "schema_version": 1,
    "started_at": "2026-12-13T14:05:00+03:00",
    "eye": "left",
    "entered_eye": {"p": 0.82, "decision": "yes"},
    "tip_contact": False,
    "drop_count": 1,
    "eye_closed_s": 118,
    "second_drug_enabled": False,
    "calibration_verified": True,
    "app_version": "0.1.0",
    "rules_version": "0.1.0",
    "models": {"tip_detector": "fake-marker"},
}


def test_session_result_sample():
    assert errors("session_result", RESULT) == []


@pytest.mark.parametrize("eye", ["left", "right", "unknown"])
def test_session_result_eye(eye):
    assert errors("session_result", {**RESULT, "eye": eye}) == []


@pytest.mark.parametrize(
    "change",
    [{"eye": "both"}, {"eye": None}, {"second_drug_enabled": "yes"}],
    ids=lambda c: f"{next(iter(c))}={next(iter(c.values()))}",
)
def test_session_result_rejects(change):
    assert errors("session_result", {**RESULT, **change})


def test_session_result_requires_second_drug_enabled():
    result = {k: v for k, v in RESULT.items() if k != "second_drug_enabled"}
    assert errors("session_result", result)


def test_model_card_sample():
    card = {
        "schema_version": 1,
        "model": "tip_detector",
        "model_no": 2,
        "version": "0.1.0",
        "files": {"ms": "tip_detector-0.1.0.ms", "onnx": "tip_detector-0.1.0.onnx"},
        "sha256": {"ms": "0" * 64, "onnx": "f" * 64},
        "mindspore_lite_version": "2.7.0",
        "input": {
            "shape": [1, 3, 320, 320],
            "dtype": "float32",
            "layout": "NCHW",
            "color": "RGB",
            "range": [0, 1],
            "resize": "letterbox",
        },
        "output": {
            "format": "xyxy_score_class",
            "classes": ["bottle", "tip"],
            "coords": "input_pixels",
        },
        "postprocess": {"score_min": 0.25, "nms_iou": 0.5},
    }
    assert errors("model_card", card) == []
    # The letterbox fill may be given; without coords the boxes cannot be
    # mapped back to the frame, so it is required.
    assert errors("model_card", {**card, "input": {**card["input"], "pad": 0}}) == []
    assert errors("model_card", {**card, "input": {**card["input"], "pad": 256}})
    no_coords = {k: v for k, v in card["output"].items() if k != "coords"}
    assert errors("model_card", {**card, "output": no_coords})


def test_scenario_sample():
    scenario = {
        "schema_version": 1,
        "name": "no_face",
        "frames": [
            {"t_ms": 0, "i": 0, "face": False},
            {"t_ms": 400, "i": 12, "face": False},
        ],
        "expected": {"alerts": [{"t_ms": 300, "id": "FACE_NOT_VISIBLE"}]},
    }
    assert errors("scenario", scenario) == []


def test_frame_measures_fields_in_schema():
    props = load(CONTRACTS / "frame_log.schema.json")["properties"]
    for f in dataclasses.fields(FrameMeasures):
        assert f.name in props, f.name
    event_props = load(CONTRACTS / "frame_log.schema.json")["$defs"]["event"][
        "properties"
    ]
    assert {f.name for f in dataclasses.fields(Event)} == set(event_props)


def test_frame_measures_to_line():
    values = {k: FRAME[k] for k in (f.name for f in dataclasses.fields(FrameMeasures))}
    values["eye_l"] = Point(**FRAME["eye_l"])
    values["eye_r"] = Point(**FRAME["eye_r"])
    m = FrameMeasures(**values)
    line = {
        **FRAME,
        **dataclasses.asdict(m),
        "events": [dataclasses.asdict(Event("DROP", 1533, 0.9))],
    }
    assert errors("frame_log", line) == []


# Measures that depend on a face; with face: false all of them must be null.
FACE_MEASURES = [
    f.name
    for f in dataclasses.fields(FrameMeasures)
    if f.name not in {"t_ms", "i", "face"}
]


def _no_face_line(**over):
    line = {
        **FRAME,
        **{m: None for m in FACE_MEASURES},
        "face": False,
        "tip": None,
        "state": None,
        "alerts": [],
    }
    return {**line, **over}


def test_frame_log_line_without_face():
    assert errors("frame_log", _no_face_line()) == []


def test_frame_log_perception_only_line():
    """A line from a run without a state machine or tip model."""
    line = {**FRAME, "tip": None, "state": None, "alerts": [], "dist_mm": None}
    assert errors("frame_log", line) == []


def test_face_measures_cover_schema():
    props = load(CONTRACTS / "frame_log.schema.json")["properties"]
    not_measures = {"schema_version", "t_ms", "i", "face", "tip", "p_drop", "events"}
    assert set(FACE_MEASURES) == set(props) - not_measures - {"state", "alerts"}


@pytest.mark.parametrize("field", FACE_MEASURES)
def test_no_face_requires_null_measures(field):
    assert errors("frame_log", _no_face_line(**{field: FRAME[field]}))


def test_no_face_frame_measures_are_null():
    m = FrameMeasures(t_ms=0, i=0, face=False)
    assert all(getattr(m, f) is None for f in FACE_MEASURES)
    line = {**_no_face_line(), **dataclasses.asdict(m)}
    assert errors("frame_log", line) == []


@pytest.mark.parametrize(
    "point", [{"x": 1.0}, {"x": 1.0, "y": 2.0, "z": 0.0}, [1.0, 2.0]]
)
def test_eye_centre_must_be_xy(point):
    assert errors("frame_log", {**FRAME, "eye_l": point})


@pytest.mark.parametrize("score", [-0.01, 1.01])
def test_blink_score_range(score):
    assert errors("frame_log", {**FRAME, "blink_score_r": score})


def test_state_rejects_unknown():
    assert errors("frame_log", {**FRAME, "state": "WAITING"})


def test_scenario_frames_share_frame_log_fields():
    scenario = {
        "schema_version": 1,
        "name": "eye_centres",
        "frames": [
            {"t_ms": 0, "i": 0, "face": True, "eye_l": {"x": 1.0, "y": 2.0}},
            {"t_ms": 33, "i": 1, "face": True, "blink_score_l": 0.9},
            {"t_ms": 66, "i": 2, "face": False},
        ],
        "expected": {"alerts": []},
    }
    assert errors("scenario", scenario) == []
    scenario["frames"][0]["eye_l"] = {"x": 1.0}
    assert errors("scenario", scenario)


def test_scenario_no_face_requires_null_measures():
    scenario = {
        "schema_version": 1,
        "name": "bad",
        "frames": [{"t_ms": 0, "i": 0, "face": False, "ear_l": 0.3}],
        "expected": {"alerts": []},
    }
    assert errors("scenario", scenario)


RUN = {
    "schema_version": 1,
    "app_version": "0.1.0",
    "git_commit": "dc2b37a",
    "rules_version": "0.2.0",
    "started_at": "2026-12-13T20:30:00.123+03:00",
    "model": {"name": "face_landmarker.task", "sha256": "6" * 64},
    "video": {
        "path": "/data/raw/dev/x.mp4",
        "width": 1080,
        "height": 1920,
        "fps": 29.97,
        "frames_total": 900,
        "rotation_applied": 90,
        "mirrored": True,
        "mirror_source": "cli",
    },
    "processing": {"width": 540, "height": 960},
    "f_px": 1371.0,
    "f_source": "cli",
    "timestamps": {"source": "container", "fixes": 0},
    "frames_processed": 900,
    "faces_found": 871,
}


def test_run_sample():
    assert errors("run", RUN) == []


def test_run_without_focal_length():
    run = {**RUN, "f_px": None, "f_source": "none", "git_commit": None}
    run["video"] = {
        **RUN["video"],
        "fps": None,
        "rotation_applied": 0,
        "mirrored": None,
        "mirror_source": "unknown",
    }
    run["timestamps"] = {"source": "frames_csv", "fixes": 3}
    assert errors("run", run) == []


@pytest.mark.parametrize("f_source", ["meta", "cli", "assumed"])
def test_run_focal_sources(f_source):
    assert errors("run", {**RUN, "f_source": f_source}) == []


@pytest.mark.parametrize("field", ["mirrored", "mirror_source"])
def test_run_video_requires_mirror_fields(field):
    video = {k: v for k, v in RUN["video"].items() if k != field}
    assert errors("run", {**RUN, "video": video})


@pytest.mark.parametrize("field", sorted(RUN))
def test_run_requires_field(field):
    run = {k: v for k, v in RUN.items() if k != field}
    assert errors("run", run)


@pytest.mark.parametrize(
    "change",
    [
        {"extra": 1},
        {"f_source": "guess"},
        {"f_px": 0},
        {"git_commit": "not-a-sha"},
        {"started_at": "2026-12-13T20:30:00"},
        {"timestamps": {"source": "wallclock", "fixes": 0}},
        {"timestamps": {"source": "fps", "fixes": -1}},
        {"model": {"name": "face_landmarker.task", "sha256": "xyz"}},
        {"video": {**RUN["video"], "rotation_applied": 45}},
        {"video": {**RUN["video"], "codec": "h264"}},
        {"video": {**RUN["video"], "mirror_source": "guess"}},
        {"video": {**RUN["video"], "mirrored": "yes"}},
        {"processing": {"width": 0, "height": 960}},
    ],
    ids=lambda c: next(iter(c)),
)
def test_run_rejects(change):
    assert errors("run", {**RUN, **change})


# --- Guidance contract (alerts timing, new rules, new frame fields) ---


def _alert(**over):
    alert = {
        "id": "X",
        "phase": "after_drop",
        "trigger": "On entering EYE_CLOSED.",
        "text": {"tr": "Tamam.", "en": "Fine."},
        "audio": "x.wav",
        "priority": 30,
    }
    return {"schema_version": 1, "alerts": [{**alert, **over}]}


def test_alert_without_timing_fields():
    assert errors("alerts", _alert()) == []
    assert errors("alerts", _alert(cooldown_s=0, min_persist_ms=100)) == []


def test_alert_requires_trigger():
    alerts = _alert()
    del alerts["alerts"][0]["trigger"]
    assert errors("alerts", alerts)
    assert errors("alerts", _alert(trigger=""))


def test_every_alert_has_trigger():
    for a in ALERTS:
        assert a.get("trigger"), a["id"]


def _ranges(node, path=""):
    """Every {"min": .., "max": ..} object in rules.json, with its path."""
    if isinstance(node, dict):
        if "min" in node and "max" in node:
            yield path, node["min"], node["max"]
        for key, value in node.items():
            yield from _ranges(value, f"{path}.{key}" if path else key)


def test_rules_have_ranges():
    assert {p for p, _, _ in _ranges(RULES)} >= {"head_pitch_deg", "distance_mm"}


@pytest.mark.parametrize("path,lo,hi", list(_ranges(RULES)), ids=lambda v: str(v))
def test_rules_range_min_le_max(path, lo, hi):
    assert lo <= hi, path


def test_drop_decision_thresholds_ordered():
    drop = RULES["drop"]
    assert drop["p_no_max"] <= drop["p_yes_min"]


def test_preempt_priority_in_alert_range():
    assert 0 <= RULES["alerts"]["preempt_min_priority"] <= 100


def test_frame_line_without_new_optional_fields():
    """frames.jsonl lines written before squint_score/face_luma/face_width_px
    existed stay valid."""
    line = {
        k: v
        for k, v in FRAME.items()
        if k not in {"squint_score_l", "squint_score_r", "face_luma", "face_width_px"}
    }
    assert errors("frame_log", line) == []


@pytest.mark.parametrize(
    "change",
    [
        {"face_luma": 256},
        {"face_luma": -1},
        {"squint_score_l": 1.5},
        {"face_width_px": 0},
    ],
    ids=lambda c: next(iter(c)),
)
def test_new_frame_fields_ranges(change):
    assert errors("frame_log", {**FRAME, **change})


def test_scenario_session_settings():
    scenario = {
        "schema_version": 1,
        "name": "mirrored_null",
        "eye": "left",
        "second_drug_enabled": True,
        "mirrored": None,
        "frames": [
            {"t_ms": 0, "i": 0, "face": True, "face_luma": 90.0, "face_width_px": 380.0}
        ],
        "expected": {"alerts": [], "result": {"eye": "unknown"}},
    }
    assert errors("scenario", scenario) == []
    scenario["expected"]["result"]["eye"] = "both"
    assert errors("scenario", scenario)
