"""Shared test helpers."""

import json
from pathlib import Path

import pytest
from jsonschema import Draft202012Validator
from referencing import Registry, Resource

CONTRACTS = Path(__file__).resolve().parents[2] / "shared" / "contracts"


def _load(p: Path):
    return json.loads(p.read_text(encoding="utf-8"))


_SCHEMAS = {
    p.name.removesuffix(".schema.json"): _load(p)
    for p in CONTRACTS.glob("*.schema.json")
}
_REGISTRY = Registry().with_resources(
    (s["$id"], Resource.from_contents(s)) for s in _SCHEMAS.values()
)


@pytest.fixture
def schema_errors():
    """schema_errors(name, instance) -> list of error messages."""

    def errors(name: str, instance) -> list[str]:
        v = Draft202012Validator(
            _SCHEMAS[name],
            registry=_REGISTRY,
            format_checker=Draft202012Validator.FORMAT_CHECKER,
        )
        return [e.message for e in v.iter_errors(instance)]

    return errors
