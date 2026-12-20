import json
import logging

import pytest
from conftest import AUTH, DEVICE, DEVICE2, OTHER_KEY, RESULT, post, sha
from fastapi.testclient import TestClient
from isabet_cloud_api.app import MAX_BODY, create_app
from isabet_cloud_api.ratelimit import RateLimiter
from isabet_cloud_api.storage import StorageError


def test_healthz_without_auth(client):
    r = client.get("/v1/healthz")
    assert r.status_code == 200
    assert r.json() == {"ok": True}


@pytest.mark.parametrize(
    "method,path",
    [
        ("post", "/v1/results"),
        ("get", f"/v1/results?device_id={DEVICE}"),
        ("delete", f"/v1/results?device_id={DEVICE}"),
        ("get", "/v1/models/latest"),
    ],
)
@pytest.mark.parametrize(
    "headers",
    [
        {},
        {"Authorization": "Bearer wrong"},
        {"Authorization": "Bearer "},
        {"Authorization": "Basic dGVzdA=="},
        {"Authorization": "test-key-not-a-secret"},
    ],
)
def test_auth_required(client, storage, method, path, headers):
    r = getattr(client, method)(path, headers=headers)
    assert r.status_code == 401
    assert set(r.json()) == {"error"}
    assert storage.objects == {}


def test_second_key_accepted(client):
    r = post(client, headers={"Authorization": f"Bearer {OTHER_KEY}"})
    assert r.status_code == 201


def test_post_stores_result(client, storage):
    r = post(client)
    assert r.status_code == 201
    body = r.json()
    assert body["received_at"] == "2026-12-20T14:30:05Z"
    assert body["id"].startswith("20261220T143005Z-")
    key = f"results/{DEVICE}/{body['id']}.json"
    assert list(storage.objects) == [key]
    assert json.loads(storage.objects[key]) == {
        "received_at": "2026-12-20T14:30:05Z",
        "result": RESULT,
    }


@pytest.mark.parametrize(
    "body",
    [
        "not json",
        "[]",
        json.dumps({"device_id": DEVICE}),
        json.dumps({"device_id": DEVICE, "result": []}),
        json.dumps({"device_id": "not-a-uuid", "result": RESULT}),
        json.dumps({"device_id": DEVICE.upper(), "result": RESULT}),
        json.dumps({"device_id": DEVICE, "result": RESULT, "name": "Ayse"}),
        json.dumps({"device_id": DEVICE, "result": {**RESULT, "drop_count": -1}}),
        json.dumps({"device_id": DEVICE, "result": {**RESULT, "phone": "555"}}),
        json.dumps(
            {"device_id": DEVICE, "result": {**RESULT, "started_at": "yesterday"}}
        ),
        json.dumps(
            {
                "device_id": DEVICE,
                "result": {k: v for k, v in RESULT.items() if k != "eye"},
            }
        ),
        json.dumps({"device_id": DEVICE, "result": RESULT}).replace("118", "NaN"),
    ],
)
def test_post_rejects_invalid(client, storage, body):
    r = client.post("/v1/results", content=body, headers=AUTH)
    assert r.status_code == 400
    assert set(r.json()) == {"error"}
    assert storage.objects == {}


def test_reject_reason_does_not_echo_values(client):
    secret = "Ayse Yilmaz 0555"
    r = post(client, result={**RESULT, "eye": secret})
    assert r.status_code == 400
    assert secret not in r.text


def test_size_limit(client, storage):
    pad = "x" * MAX_BODY
    r = post(client, result={**RESULT, "models": {"m": pad}})
    assert r.status_code == 413
    assert storage.objects == {}


def test_size_limit_without_content_length(client, storage):
    def chunks():
        for _ in range(5):
            yield b"x" * (MAX_BODY // 4)

    r = client.post("/v1/results", content=chunks(), headers=AUTH)
    assert r.status_code == 413
    assert storage.objects == {}


def test_body_just_under_limit_reaches_validation(client):
    body = json.dumps({"device_id": DEVICE, "result": RESULT})
    body += " " * (MAX_BODY - len(body))
    r = client.post("/v1/results", content=body, headers=AUTH)
    assert r.status_code == 201


def test_list_newest_first_and_limit(client, clock):
    ids = []
    for n in range(3):
        ids.append(post(client, result={**RESULT, "drop_count": n}).json()["id"])
        clock.advance(61)
    post(client, device=DEVICE2)
    r = client.get(f"/v1/results?device_id={DEVICE}", headers=AUTH)
    assert r.status_code == 200
    items = r.json()["items"]
    assert [i["id"] for i in items] == ids[::-1]
    assert [i["drop_count"] for i in items] == [2, 1, 0]
    assert set(items[0]) == {
        "id",
        "received_at",
        "started_at",
        "eye",
        "drop_count",
        "eye_closed_s",
        "calibration_verified",
    }
    r = client.get(f"/v1/results?device_id={DEVICE}&limit=2", headers=AUTH)
    assert [i["id"] for i in r.json()["items"]] == ids[:0:-1]


def test_list_reads_only_device_prefix(client, storage):
    post(client, device=DEVICE2)
    seen = []
    orig = storage.list
    storage.list = lambda p: seen.append(p) or orig(p)
    r = client.get(f"/v1/results?device_id={DEVICE}", headers=AUTH)
    assert r.json() == {"items": []}
    assert seen == [f"results/{DEVICE}/"]


@pytest.mark.parametrize(
    "q", ["", "device_id=abc", f"device_id={DEVICE}&device_id={DEVICE2}"]
)
def test_list_bad_device(client, q):
    assert client.get(f"/v1/results?{q}", headers=AUTH).status_code == 400


@pytest.mark.parametrize("limit", ["0", "101", "-1", "x", "1.5"])
def test_list_bad_limit(client, limit):
    r = client.get(f"/v1/results?device_id={DEVICE}&limit={limit}", headers=AUTH)
    assert r.status_code == 400


def test_delete_then_list(client, storage):
    post(client)
    post(client)
    post(client, device=DEVICE2)
    r = client.delete(f"/v1/results?device_id={DEVICE}", headers=AUTH)
    assert r.status_code == 204
    assert r.content == b""
    r = client.get(f"/v1/results?device_id={DEVICE}", headers=AUTH)
    assert r.json() == {"items": []}
    assert all(k.startswith(f"results/{DEVICE2}/") for k in storage.objects)
    assert len(storage.objects) == 1


def test_delete_nothing_is_204(client):
    assert (
        client.delete(f"/v1/results?device_id={DEVICE}", headers=AUTH).status_code
        == 204
    )


def test_rate_limit(storage, clock):
    limiter = RateLimiter(burst=3, per_s=0.5, clock=lambda: clock.mono)
    app = create_app((sha("k"),), storage, limiter=limiter, now=clock)
    with TestClient(app) as c:
        h = {"Authorization": "Bearer k"}
        codes = [
            c.get(f"/v1/results?device_id={DEVICE}", headers=h).status_code
            for _ in range(4)
        ]
        assert codes == [200, 200, 200, 429]
        r = c.get("/v1/models/latest", headers=h)
        assert r.status_code == 429
        assert int(r.headers["Retry-After"]) >= 1
        assert c.get("/v1/healthz").status_code == 200  # never limited
        clock.advance(2)
        assert c.get(f"/v1/results?device_id={DEVICE}", headers=h).status_code == 200


def test_rate_limit_counts_failed_auth(storage, clock):
    limiter = RateLimiter(burst=2, per_s=0.01, clock=lambda: clock.mono)
    app = create_app((sha("k"),), storage, limiter=limiter, now=clock)
    with TestClient(app) as c:
        bad = {"Authorization": "Bearer guess"}
        codes = [c.get("/v1/models/latest", headers=bad).status_code for _ in range(3)]
        assert codes == [401, 401, 429]


def test_rate_limit_per_forwarded_client(storage, clock):
    """Behind the local proxy each X-Forwarded-For client has its own bucket."""
    limiter = RateLimiter(burst=1, per_s=0.01, clock=lambda: clock.mono)
    app = create_app((sha("k"),), storage, limiter=limiter, now=clock)
    h = {"Authorization": "Bearer k"}
    url = f"/v1/results?device_id={DEVICE}"
    with TestClient(app, client=("127.0.0.1", 5000)) as c:
        assert (
            c.get(url, headers={**h, "X-Forwarded-For": "203.0.113.1"}).status_code
            == 200
        )
        assert (
            c.get(url, headers={**h, "X-Forwarded-For": "203.0.113.2"}).status_code
            == 200
        )
        assert (
            c.get(url, headers={**h, "X-Forwarded-For": "203.0.113.1"}).status_code
            == 429
        )


def test_forwarded_for_ignored_from_other_peers(storage, clock):
    limiter = RateLimiter(burst=1, per_s=0.01, clock=lambda: clock.mono)
    app = create_app((sha("k"),), storage, limiter=limiter, now=clock)
    h = {"Authorization": "Bearer k"}
    url = f"/v1/results?device_id={DEVICE}"
    with TestClient(app, client=("198.51.100.7", 5000)) as c:
        assert (
            c.get(url, headers={**h, "X-Forwarded-For": "203.0.113.1"}).status_code
            == 200
        )
        assert (
            c.get(url, headers={**h, "X-Forwarded-For": "203.0.113.2"}).status_code
            == 429
        )


def test_limiter_bounded():
    t = [0.0]
    lim = RateLimiter(burst=1, per_s=1, max_clients=3, clock=lambda: t[0])
    for i in range(10):
        lim.check(f"c{i}")
    assert len(lim._buckets) == 3


def test_storage_error_is_503(client, storage):
    def boom(*a, **k):
        raise StorageError("OBS put: HTTP 500")

    storage.put = boom
    r = post(client)
    assert r.status_code == 503
    assert r.json() == {"error": "storage unavailable"}


def test_unknown_route_has_error_body(client):
    r = client.get("/v1/nope", headers=AUTH)
    assert r.status_code == 404
    assert set(r.json()) == {"error"}
    assert client.get("/docs").status_code == 404
    assert client.get("/openapi.json").status_code == 404


def test_logs_have_no_body_key_or_device_id(client, caplog):
    caplog.set_level(logging.DEBUG)
    post(client, result={**RESULT, "app_version": "9.8.7"})
    client.get(f"/v1/results?device_id={DEVICE}", headers=AUTH)
    client.delete(f"/v1/results?device_id={DEVICE}", headers=AUTH)
    client.get("/v1/models/latest", headers={"Authorization": "Bearer wrong-key-xyz"})
    text = "\n".join(
        r.getMessage() for r in caplog.records if r.name.startswith("isabet_cloud_api")
    )
    assert "stored result dev=" in text
    for secret in [
        DEVICE,
        "9.8.7",
        "test-key-not-a-secret",
        "wrong-key-xyz",
        "testclient",
    ]:
        assert secret not in text
