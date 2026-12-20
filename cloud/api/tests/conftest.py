import hashlib
import json
from datetime import UTC, datetime, timedelta

import pytest
from fastapi.testclient import TestClient
from isabet_cloud_api.app import create_app
from isabet_cloud_api.ratelimit import RateLimiter
from isabet_cloud_api.storage import MemoryStorage

KEY = "test-key-not-a-secret"
OTHER_KEY = "second-test-key"
DEVICE = "3f2b8c1e-9a4d-4c6e-8b1f-0a2d3e4f5a6b"
DEVICE2 = "7d1e0b2a-5c3f-4a9e-9d2c-1b0a9f8e7d6c"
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


def sha(key: str) -> bytes:
    return hashlib.sha256(key.encode()).digest()


class Clock:
    def __init__(self):
        self.t = datetime(2026, 12, 20, 14, 30, 5, tzinfo=UTC)
        self.mono = 0.0

    def __call__(self):
        return self.t

    def advance(self, s: float):
        self.t += timedelta(seconds=s)
        self.mono += s


@pytest.fixture
def clock():
    return Clock()


@pytest.fixture
def storage():
    return MemoryStorage()


@pytest.fixture
def limiter(clock):
    return RateLimiter(burst=1000, per_s=1000, clock=lambda: clock.mono)


@pytest.fixture
def client(storage, limiter, clock):
    app = create_app((sha(KEY), sha(OTHER_KEY)), storage, limiter=limiter, now=clock)
    with TestClient(app) as c:
        yield c


AUTH = {"Authorization": f"Bearer {KEY}"}


def post(client, result=None, device=DEVICE, headers=AUTH):
    return client.post(
        "/v1/results",
        content=json.dumps({"device_id": device, "result": result or RESULT}),
        headers={**headers, "Content-Type": "application/json"},
    )
