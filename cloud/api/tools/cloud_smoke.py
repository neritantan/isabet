"""End-to-end check of a running results API: POST, GET, DELETE, GET empty.

    ISABET_API_URL=https://101.44.38.147 ISABET_API_KEY=... \
      /opt/isabet/venv/bin/python /opt/isabet/src/cloud/api/tools/cloud_smoke.py

Standard library only, and Python 3.10 compatible (no datetime.UTC), so the
server's system python3 also runs it. Uses a fresh random device id and erases what it
posted. Prints only the steps and their status codes, never the key or ids.
Exit code 0 when every step answered as expected.
"""

from __future__ import annotations

import json
import os
import ssl
import sys
import urllib.error
import urllib.request
import uuid
from collections.abc import Callable
from datetime import datetime, timezone

# (method, path, json body or None) -> (status, parsed JSON or None)
Request = Callable[[str, str, dict | None], tuple[int, object]]

SAMPLE_RESULT = {
    "schema_version": 1,
    "started_at": "2026-12-20T12:00:00Z",
    "eye": "unknown",
    "entered_eye": {"p": None, "decision": "unsure"},
    "tip_contact": None,
    "drop_count": 0,
    "eye_closed_s": None,
    "second_drug_enabled": False,
    "calibration_verified": False,
    "app_version": "0.0.0",
    "rules_version": "0.0.0",
    "models": {"smoke": "cloud_smoke"},
}


def http_request(base: str, key: str) -> Request:
    ctx = ssl.create_default_context()

    def request(method: str, path: str, body: dict | None):
        data = None if body is None else json.dumps(body).encode()
        req = urllib.request.Request(base.rstrip("/") + path, data=data, method=method)
        req.add_header("Authorization", f"Bearer {key}")
        if data is not None:
            req.add_header("Content-Type", "application/json")
        try:
            with urllib.request.urlopen(req, timeout=15, context=ctx) as r:
                status, raw = r.status, r.read()
        except urllib.error.HTTPError as e:
            status, raw = e.code, e.read()
        try:
            return status, json.loads(raw) if raw else None
        except ValueError:
            return status, None

    return request


def run(request: Request, out: Callable[[str], None] = print) -> bool:
    device = str(uuid.uuid4())
    result = {
        **SAMPLE_RESULT,
        # timezone.utc, not datetime.UTC (3.11+): the server's system python3 is 3.10.
        "started_at": datetime.now(timezone.utc).strftime(  # noqa: UP017
            "%Y-%m-%dT%H:%M:%SZ"
        ),
    }
    q = f"/v1/results?device_id={device}"
    ok = True

    def step(name: str, status: int, want: int, extra: bool = True) -> None:
        nonlocal ok
        good = status == want and extra
        ok &= good
        out(f"{name}: {status} {'ok' if good else 'FAIL'}")

    s, _ = request("GET", "/v1/healthz", None)
    step("healthz", s, 200)
    s, body = request("POST", "/v1/results", {"device_id": device, "result": result})
    step("post", s, 201)
    rid = body.get("id") if isinstance(body, dict) else None
    s, body = request("GET", q, None)
    ids = [i.get("id") for i in body.get("items", [])] if isinstance(body, dict) else []
    step("list", s, 200, rid is not None and ids == [rid])
    s, _ = request("DELETE", q, None)
    step("delete", s, 204)
    s, body = request("GET", q, None)
    step(
        "list after delete", s, 200, isinstance(body, dict) and body.get("items") == []
    )
    return ok


def main() -> int:
    base, key = os.environ.get("ISABET_API_URL"), os.environ.get("ISABET_API_KEY")
    if not base or not key:
        print("set ISABET_API_URL and ISABET_API_KEY", file=sys.stderr)
        return 2
    try:
        return 0 if run(http_request(base, key)) else 1
    except (urllib.error.URLError, TimeoutError, OSError) as e:
        print(f"connection failed: {type(e).__name__}", file=sys.stderr)
        return 1


if __name__ == "__main__":
    sys.exit(main())
