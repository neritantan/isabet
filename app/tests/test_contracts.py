"""Checks that the contract files under shared/ match their schemas."""

import dataclasses
import json
from pathlib import Path

import pytest
from isabet.contracts import Event, FrameMeasures
from jsonschema import Draft202012Validator

SHARED = Path(__file__).resolve().parents[2] / "shared"
CONTRACTS = SHARED / "contracts"
SCHEMAS = sorted(CONTRACTS.glob("*.schema.json"))


def load(path: Path):
    return json.loads(path.read_text(encoding="utf-8"))


def validator(name: str) -> Draft202012Validator:
    return Draft202012Validator(
        load(CONTRACTS / f"{name}.schema.json"),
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
    "tip": {"x": 812, "y": 455, "score": 0.81},
    "p_drop": None,
    "events": [],
    "state": "AIMING",
    "alerts": ["TIP_NOT_OVER_EYE"],
}


def test_frame_log_sample():
    assert errors("frame_log", FRAME) == []


def test_session_result_sample():
    result = {
        "schema_version": 1,
        "started_at": "2026-12-13T14:05:00+03:00",
        "eye": "left",
        "entered_eye": {"p": 0.82, "decision": "yes"},
        "tip_contact": False,
        "drop_count": 1,
        "eye_closed_s": 118,
        "app_version": "0.1.0",
        "rules_version": "0.1.0",
        "models": {"tip_detector": "fake-marker"},
    }
    assert errors("session_result", result) == []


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
    m = FrameMeasures(
        **{k: FRAME[k] for k in (f.name for f in dataclasses.fields(FrameMeasures))}
    )
    line = {
        **FRAME,
        **dataclasses.asdict(m),
        "events": [dataclasses.asdict(Event("DROP", 1533, 0.9))],
    }
    assert errors("frame_log", line) == []
