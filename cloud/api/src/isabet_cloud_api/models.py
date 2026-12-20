"""models/latest.json in the bucket: which model version of each name is current.

Format (schema_version 1), written only by tools/upload_model.py:

    {
      "schema_version": 1,
      "models": {
        "uc": {
          "version": "0.1.0",
          "card": "models/uc/0.1.0/model_card.json",
          "files": {"onnx": "models/uc/0.1.0/uc.onnx"},
          "sha256": {"onnx": "<64 hex>"},
          "uploaded_at": "2026-12-20T14:30:05Z"
        }
      }
    }

`files` and `sha256` have the same keys (`ms`, `onnx`), copied from the model
card. Every key lies under `models/<name>/<version>/`, so the API never signs a
link to anything else in the bucket (results above all).
"""

from __future__ import annotations

import json
from collections.abc import Mapping
from typing import Any

from jsonschema import Draft202012Validator

LATEST_KEY = "models/latest.json"
FORMATS = ("ms", "onnx")

_SHA = {"type": "string", "pattern": "^[0-9a-f]{64}$"}
_KEY = {"type": "string", "pattern": "^models/[a-z][a-z0-9_]*/[0-9.]+/[^/]+$"}
LATEST_SCHEMA = {
    "type": "object",
    "properties": {
        "schema_version": {"const": 1},
        "models": {
            "type": "object",
            "propertyNames": {"pattern": "^[a-z][a-z0-9_]*$"},
            "additionalProperties": {
                "type": "object",
                "properties": {
                    "version": {"type": "string", "pattern": r"^\d+\.\d+\.\d+$"},
                    "card": _KEY,
                    "files": {
                        "type": "object",
                        "properties": {f: _KEY for f in FORMATS},
                        "additionalProperties": False,
                        "minProperties": 1,
                    },
                    "sha256": {
                        "type": "object",
                        "properties": {f: _SHA for f in FORMATS},
                        "additionalProperties": False,
                        "minProperties": 1,
                    },
                    "uploaded_at": {"type": "string"},
                },
                "required": ["version", "card", "files", "sha256", "uploaded_at"],
                "additionalProperties": False,
            },
        },
    },
    "required": ["schema_version", "models"],
    "additionalProperties": False,
}
_VALIDATOR = Draft202012Validator(LATEST_SCHEMA)


class LatestError(Exception):
    """latest.json is missing or malformed."""


def model_prefix(name: str, version: str) -> str:
    return f"models/{name}/{version}/"


def latest_errors(doc: Any) -> list[str]:
    errs = [
        f"{'/'.join(map(str, e.absolute_path)) or '(root)'}: {e.message}"
        for e in _VALIDATOR.iter_errors(doc)
    ]
    if errs:
        return errs
    for name, m in doc["models"].items():
        prefix = model_prefix(name, m["version"])
        for key in [m["card"], *m["files"].values()]:
            if not key.startswith(prefix):
                errs.append(f"models/{name}: {key} is not under {prefix}")
        if set(m["files"]) != set(m["sha256"]):
            errs.append(f"models/{name}: files and sha256 have different formats")
    return errs


def parse_latest(raw: bytes | None) -> Mapping[str, Any]:
    if raw is None:
        raise LatestError("models/latest.json not found")
    try:
        doc = json.loads(raw)
    except ValueError:
        raise LatestError("models/latest.json is not JSON") from None
    errs = latest_errors(doc)
    if errs:
        raise LatestError("models/latest.json is invalid: " + errs[0])
    return doc


def empty_latest() -> dict:
    return {"schema_version": 1, "models": {}}
