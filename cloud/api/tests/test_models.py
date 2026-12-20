import json

import pytest
from conftest import AUTH
from isabet_cloud_api.models import LATEST_KEY, latest_errors

SHA_A, SHA_B = "a" * 64, "b" * 64
LATEST = {
    "schema_version": 1,
    "models": {
        "uc": {
            "version": "0.2.0",
            "card": "models/uc/0.2.0/model_card.json",
            "files": {"onnx": "models/uc/0.2.0/uc.onnx", "ms": "models/uc/0.2.0/uc.ms"},
            "sha256": {"onnx": SHA_A, "ms": SHA_B},
            "uploaded_at": "2026-12-20T10:00:00Z",
        }
    },
}


def test_latest_missing_is_503(client, storage):
    r = client.get("/v1/models/latest", headers=AUTH)
    assert r.status_code == 503
    assert set(r.json()) == {"error"}
    assert storage.sign_calls == []


@pytest.mark.parametrize(
    "raw", [b"not json", b"{}", json.dumps({**LATEST, "x": 1}).encode()]
)
def test_latest_malformed_is_503(client, storage, raw):
    storage.put(LATEST_KEY, raw)
    assert client.get("/v1/models/latest", headers=AUTH).status_code == 503


def test_latest_presigned_900s(client, storage):
    storage.put(LATEST_KEY, json.dumps(LATEST).encode())
    r = client.get("/v1/models/latest", headers=AUTH)
    assert r.status_code == 200
    uc = r.json()["models"]["uc"]
    assert uc["version"] == "0.2.0"
    assert uc["sha256"] == {"onnx": SHA_A, "ms": SHA_B}
    assert uc["expires_at"] == "2026-12-20T14:45:05Z"
    assert sorted(storage.sign_calls) == sorted(
        [
            ("models/uc/0.2.0/model_card.json", 900),
            ("models/uc/0.2.0/uc.onnx", 900),
            ("models/uc/0.2.0/uc.ms", 900),
        ]
    )
    assert uc["card_url"].startswith(
        "https://storage.invalid/models/uc/0.2.0/model_card.json"
    )
    assert set(uc["file_urls"]) == {"onnx", "ms"}


def test_latest_refuses_keys_outside_model_prefix(client, storage):
    bad = json.loads(json.dumps(LATEST))
    bad["models"]["uc"]["files"]["onnx"] = "models/other/0.2.0/uc.onnx"
    assert latest_errors(bad)
    storage.put(LATEST_KEY, json.dumps(bad).encode())
    assert client.get("/v1/models/latest", headers=AUTH).status_code == 503
    assert storage.sign_calls == []


def test_latest_refuses_results_key():
    bad = json.loads(json.dumps(LATEST))
    bad["models"]["uc"]["card"] = "results/x/y.json"
    assert latest_errors(bad)


def test_latest_files_and_sha_match():
    bad = json.loads(json.dumps(LATEST))
    del bad["models"]["uc"]["sha256"]["ms"]
    assert any("different formats" in e for e in latest_errors(bad))


def test_latest_empty_models(client, storage):
    storage.put(LATEST_KEY, json.dumps({"schema_version": 1, "models": {}}).encode())
    r = client.get("/v1/models/latest", headers=AUTH)
    assert r.json() == {"models": {}}
