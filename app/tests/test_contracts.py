"""shared/ altındaki sözleşme dosyalarının şemalara uyduğunu sınar."""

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


def test_alti_sema_var():
    names = {p.name.removesuffix(".schema.json") for p in SCHEMAS}
    assert names == {
        "rules",
        "alerts",
        "model_card",
        "frame_log",
        "session_result",
        "scenario",
    }


@pytest.mark.parametrize("path", SCHEMAS, ids=lambda p: p.name)
def test_sema_gecerli_ve_schema_version_zorunlu(path):
    schema = load(path)
    assert schema["$schema"] == "https://json-schema.org/draft/2020-12/schema"
    Draft202012Validator.check_schema(schema)
    assert "schema_version" in schema["required"]


def test_rules_json_semaya_uyar():
    assert errors("rules", load(SHARED / "rules/rules.json")) == []


def test_alerts_json_semaya_uyar():
    assert errors("alerts", load(SHARED / "alerts/alerts.json")) == []


def test_alerts_kimlikleri_benzersiz():
    ids = [a["id"] for a in load(SHARED / "alerts/alerts.json")["alerts"]]
    assert len(ids) == len(set(ids))


def test_bir_damla_daha_uyarisi_yok():
    for a in load(SHARED / "alerts/alerts.json")["alerts"]:
        assert "damla daha" not in a["text"].casefold(), a["id"]


def test_sema_bir_damla_daha_metnini_reddeder():
    bad = {
        "schema_version": 1,
        "alerts": [
            {
                "id": "X",
                "phase": "damla_sonrasi",
                "text": "Bir DAMLA DAHA damlat.",
                "audio": "tr/x.wav",
                "priority": 30,
                "cooldown_s": 4,
                "min_persist_ms": 300,
            }
        ],
    }
    assert errors("alerts", bad)


def test_redrop_kapali():
    assert load(SHARED / "rules/rules.json")["safety"]["redrop_prompt_enabled"] is False


# §6'daki örnek kayıtlar (schema_version eklenmiş hâliyle) şemalara uymalı.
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
    "state": "NISAN",
    "alerts": ["UC_GOZUN_USTUNDE_DEGIL"],
}


def test_frame_log_ornegi():
    assert errors("frame_log", FRAME) == []


def test_session_result_ornegi():
    result = {
        "schema_version": 1,
        "started_at": "2026-12-13T14:05:00+03:00",
        "eye": "sol",
        "entered_eye": {"p": 0.82, "decision": "evet"},
        "tip_contact": False,
        "drop_count": 1,
        "eye_closed_s": 118,
        "app_version": "0.1.0",
        "rules_version": "0.1.0",
        "models": {"tip_detector": "fake-marker"},
    }
    assert errors("session_result", result) == []


def test_model_card_ornegi():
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
            "classes": ["sise", "uc"],
            "coords": "input_pixels",
        },
        "postprocess": {"score_min": 0.25, "nms_iou": 0.5},
    }
    assert errors("model_card", card) == []


def test_scenario_ornegi():
    scenario = {
        "schema_version": 1,
        "name": "yuz_yok",
        "frames": [
            {"t_ms": 0, "i": 0, "face": False},
            {"t_ms": 400, "i": 12, "face": False},
        ],
        "expected": {"alerts": [{"t_ms": 300, "id": "YUZ_GORUNMUYOR"}]},
    }
    assert errors("scenario", scenario) == []


def test_frame_measures_alanlari_semada():
    props = load(CONTRACTS / "frame_log.schema.json")["properties"]
    for f in dataclasses.fields(FrameMeasures):
        assert f.name in props, f.name
    event_props = load(CONTRACTS / "frame_log.schema.json")["$defs"]["event"][
        "properties"
    ]
    assert {f.name for f in dataclasses.fields(Event)} == set(event_props)


def test_frame_measures_satira_donusur():
    m = FrameMeasures(
        **{k: FRAME[k] for k in (f.name for f in dataclasses.fields(FrameMeasures))}
    )
    line = {
        **FRAME,
        **dataclasses.asdict(m),
        "events": [dataclasses.asdict(Event("DAMLA", 1533, 0.9))],
    }
    assert errors("frame_log", line) == []
