"""tools/cloud_smoke.py against the app in memory."""

import importlib.util
import json
from pathlib import Path

from conftest import AUTH

spec = importlib.util.spec_from_file_location(
    "cloud_smoke", Path(__file__).parents[1] / "tools" / "cloud_smoke.py"
)
smoke = importlib.util.module_from_spec(spec)
spec.loader.exec_module(smoke)


def adapter(client):
    def request(method, path, body):
        r = client.request(
            method,
            path,
            content=None if body is None else json.dumps(body),
            headers={**AUTH, "Content-Type": "application/json"},
        )
        return r.status_code, (r.json() if r.content else None)

    return request


def test_smoke_passes_and_cleans_up(client, storage):
    lines = []
    assert smoke.run(adapter(client), out=lines.append)
    assert storage.objects == {}
    assert lines == [
        "healthz: 200 ok",
        "post: 201 ok",
        "list: 200 ok",
        "delete: 204 ok",
        "list after delete: 200 ok",
    ]


def test_smoke_sample_is_valid(client):
    # The sample must pass the real schema, or the smoke test would only show 400.
    r = client.post(
        "/v1/results",
        json={
            "device_id": "3f2b8c1e-9a4d-4c6e-8b1f-0a2d3e4f5a6b",
            "result": smoke.SAMPLE_RESULT,
        },
        headers=AUTH,
    )
    assert r.status_code == 201


def test_smoke_reports_failure(client):
    def bad(method, path, body):
        return 401, {"error": "unknown API key"}

    lines = []
    assert not smoke.run(bad, out=lines.append)
    assert "FAIL" in lines[0]


def test_smoke_tool_runs_on_python_310():
    """The server's system python3 is 3.10: no datetime.UTC or other 3.11+ names."""
    src = (Path(__file__).parents[1] / "tools" / "cloud_smoke.py").read_text()
    assert "datetime import UTC" not in src
    assert "UTC," not in src.split("from datetime import")[1].split("\n")[0]
