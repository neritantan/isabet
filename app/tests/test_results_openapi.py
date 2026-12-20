"""shared/contracts/results.openapi.yaml: parses, is valid OpenAPI 3.1, and its
result body is the session_result schema in shared/contracts."""

import json
from pathlib import Path

import pytest
import yaml
from jsonschema import Draft202012Validator
from openapi_spec_validator import validate
from openapi_spec_validator.validation import OpenAPIV31SpecValidator
from referencing import Registry, Resource
from referencing.jsonschema import DRAFT202012
from test_contracts import RESULT

CONTRACTS = Path(__file__).resolve().parents[2] / "shared" / "contracts"
SPEC_PATH = CONTRACTS / "results.openapi.yaml"
SPEC = yaml.safe_load(SPEC_PATH.read_text(encoding="utf-8"))
RESULT_SCHEMA = json.loads((CONTRACTS / "session_result.schema.json").read_text())
# The spec's own id, next to the result schema's $id, so "./session_result..."
# resolves to that schema.
SPEC_ID = RESULT_SCHEMA["$id"].rsplit("/", 1)[0] + "/results.openapi.yaml"
REGISTRY = Registry().with_resources(
    [
        (SPEC_ID, DRAFT202012.create_resource(SPEC)),
        (RESULT_SCHEMA["$id"], Resource.from_contents(RESULT_SCHEMA)),
    ]
)
DEVICE = "3f2b8c1e-9a4d-4c6e-8b1f-0a2d3e4f5a6b"


def body_errors(name: str, instance) -> list[str]:
    schema = {"$ref": f"{SPEC_ID}#/components/schemas/{name}"}
    v = Draft202012Validator(
        schema, registry=REGISTRY, format_checker=Draft202012Validator.FORMAT_CHECKER
    )
    return [e.message for e in v.iter_errors(instance)]


def external_refs(node):
    if isinstance(node, dict):
        ref = node.get("$ref")
        if isinstance(ref, str) and not ref.startswith("#"):
            yield ref
        for v in node.values():
            yield from external_refs(v)
    elif isinstance(node, list):
        for v in node:
            yield from external_refs(v)


def test_valid_openapi_31():
    assert SPEC["openapi"].startswith("3.1.")
    # base_uri lets the validator follow the relative $ref to the result schema.
    validate(SPEC, base_uri=SPEC_PATH.as_uri(), cls=OpenAPIV31SpecValidator)


def test_result_ref_is_the_shared_schema():
    upload = SPEC["components"]["schemas"]["ResultUpload"]
    assert upload["properties"]["result"] == {"$ref": "./session_result.schema.json"}
    for ref in external_refs(SPEC):
        target = (SPEC_PATH.parent / ref.split("#")[0]).resolve()
        assert target.parent == CONTRACTS, ref
        assert target.is_file(), ref


def test_base_path_and_routes():
    assert SPEC["servers"][0]["url"].endswith("/v1")
    assert set(SPEC["paths"]) == {"/healthz", "/results", "/models/latest"}
    assert set(SPEC["paths"]["/results"]) == {"post", "get", "delete"}


def test_auth_everywhere_but_healthz():
    assert SPEC["security"] == [{"apiKey": []}]
    assert SPEC["components"]["securitySchemes"]["apiKey"]["scheme"] == "bearer"
    for path, item in SPEC["paths"].items():
        for method, op in item.items():
            if path == "/healthz":
                assert op["security"] == []
            else:
                assert "security" not in op, (path, method)
                assert "401" in op["responses"], (path, method)


def test_post_responses():
    codes = set(SPEC["paths"]["/results"]["post"]["responses"])
    assert {"201", "400", "401", "413", "429"} <= codes


def test_upload_body():
    assert body_errors("ResultUpload", {"device_id": DEVICE, "result": RESULT}) == []


@pytest.mark.parametrize(
    "body",
    [
        {"device_id": DEVICE, "result": {**RESULT, "drop_count": -1}},
        {"device_id": DEVICE, "result": {**RESULT, "name": "x"}},
        {"device_id": DEVICE.upper(), "result": RESULT},
        {"device_id": "3f2b8c1e-9a4d-1c6e-8b1f-0a2d3e4f5a6b", "result": RESULT},  # v1
        {"device_id": DEVICE, "result": RESULT, "note": "free text"},
        {"result": RESULT},
    ],
)
def test_upload_body_rejects(body):
    assert body_errors("ResultUpload", body)


def test_list_item():
    item = {
        "id": "20261220T143005Z-3f9a0c1d",
        "received_at": "2026-12-20T14:30:05Z",
        "started_at": RESULT["started_at"],
        "eye": "left",
        "drop_count": 1,
        "eye_closed_s": None,
        "calibration_verified": True,
    }
    assert body_errors("ResultList", {"items": [item]}) == []
    assert body_errors("ResultList", {"items": [{**item, "id": "x"}]})


def test_models_latest():
    sha = "0" * 64
    entry = {
        "version": "0.1.0",
        "sha256": {"onnx": sha},
        "card_url": "https://obs.example/models/uc/0.1.0/model_card.json?sig",
        "file_urls": {"onnx": "https://obs.example/models/uc/0.1.0/uc.onnx?sig"},
        "expires_at": "2026-12-20T14:45:05Z",
    }
    assert body_errors("ModelsLatest", {"models": {"uc": entry}}) == []
    assert body_errors("ModelsLatest", {"models": {"uc": {**entry, "sha256": {}}}})
    assert body_errors(
        "ModelsLatest", {"models": {"uc": {**entry, "sha256": {"tflite": sha}}}}
    )


def test_no_free_text_in_request_bodies():
    """Only device_id and result are sent; personal fields cannot be added."""
    upload = SPEC["components"]["schemas"]["ResultUpload"]
    assert upload["additionalProperties"] is False
    assert set(upload["properties"]) == {"device_id", "result"}
    assert RESULT_SCHEMA["additionalProperties"] is False
