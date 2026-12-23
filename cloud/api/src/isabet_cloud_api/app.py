"""The results API (shared/contracts/results.openapi.yaml)."""

from __future__ import annotations

import hashlib
import hmac
import json
import logging
import re
import secrets
import time
from collections.abc import Callable
from datetime import UTC, datetime, timedelta
from typing import Any

from fastapi import FastAPI, Request, Response
from fastapi.responses import JSONResponse
from jsonschema import Draft202012Validator
from starlette.exceptions import HTTPException as StarletteHTTPException

from . import config
from .models import LATEST_KEY, LatestError, parse_latest
from .ratelimit import RateLimiter
from .storage import Storage, StorageError

log = logging.getLogger("isabet_cloud_api")

MAX_BODY = 64 * 1024
PRESIGN_S = 900  # 15 min
LIST_DEFAULT, LIST_MAX = 50, 100
DEVICE_ID = re.compile(
    r"^[0-9a-f]{8}-[0-9a-f]{4}-4[0-9a-f]{3}-[89ab][0-9a-f]{3}-[0-9a-f]{12}$"
)
RESULT_ID = re.compile(r"^[0-9]{8}T[0-9]{6}Z-[0-9a-f]{8}$")
SUMMARY_FIELDS = (
    "started_at",
    "eye",
    "drop_count",
    "eye_closed_s",
    "calibration_verified",
)
TRUSTED_PROXY = "127.0.0.1"
NO_RATE_LIMIT = {"/v1/healthz"}


class ApiError(Exception):
    def __init__(self, status: int, reason: str, headers: dict[str, str] | None = None):
        self.status, self.reason, self.headers = status, reason, headers


def short_hash(value: str) -> str:
    """For logs: enough to tell values apart, not enough to recover them."""
    return hashlib.sha256(value.encode()).hexdigest()[:8]


def client_ip(request: Request) -> str:
    """The peer, or the last X-Forwarded-For hop when the peer is the local proxy."""
    peer = request.client.host if request.client else "unknown"
    if peer == TRUSTED_PROXY:
        xff = request.headers.get("x-forwarded-for", "")
        hops = [h.strip() for h in xff.split(",") if h.strip()]
        if hops:
            return hops[-1]
    return peer


def utc_now() -> datetime:
    return datetime.now(UTC)


def iso(t: datetime) -> str:
    return t.astimezone(UTC).strftime("%Y-%m-%dT%H:%M:%SZ")


def load_result_validator() -> Draft202012Validator:
    path = config.CONTRACTS / "session_result.schema.json"
    if not path.is_file():
        raise config.ConfigError(f"result schema not found: {path}")
    schema = json.loads(path.read_text(encoding="utf-8"))
    return Draft202012Validator(
        schema, format_checker=Draft202012Validator.FORMAT_CHECKER
    )


def _reject_constant(name: str):
    raise ValueError(f"{name} is not allowed")


def create_app(
    key_hashes: tuple[bytes, ...],
    storage: Storage,
    *,
    limiter: RateLimiter | None = None,
    now: Callable[[], datetime] = utc_now,
) -> FastAPI:
    if not key_hashes:
        raise config.ConfigError("no API key hashes")
    result_validator = load_result_validator()
    limiter = limiter or RateLimiter()
    app = FastAPI(
        title="Isabet results API", docs_url=None, redoc_url=None, openapi_url=None
    )

    def error(status: int, reason: str, headers: dict[str, str] | None = None):
        return JSONResponse({"error": reason}, status_code=status, headers=headers)

    @app.exception_handler(ApiError)
    async def _api_error(request: Request, exc: ApiError):
        return error(exc.status, exc.reason, exc.headers)

    @app.exception_handler(StorageError)
    async def _storage_error(request: Request, exc: StorageError):
        log.warning("storage error: %s", exc)
        return error(503, "storage unavailable")

    @app.exception_handler(StarletteHTTPException)
    async def _http_error(request: Request, exc: StarletteHTTPException):
        return error(exc.status_code, str(exc.detail)[:200])

    @app.middleware("http")
    async def _guard(request: Request, call_next):
        start = time.monotonic()
        client = client_ip(request)
        path = request.url.path
        if path not in NO_RATE_LIMIT:
            wait = limiter.check(client)
            if wait:
                response = error(429, "rate limited", {"Retry-After": str(wait)})
                _log(request, path, response.status_code, start, client)
                return response
        response = await call_next(request)
        _log(request, path, response.status_code, start, client)
        return response

    def _log(request: Request, path: str, status: int, start: float, client: str):
        # Path only: the query holds the device id. No headers, no body.
        ms = (time.monotonic() - start) * 1000
        log.info(
            "%s %s %d %.0fms client=%s",
            request.method,
            path,
            status,
            ms,
            short_hash(client),
        )

    def authorize(request: Request) -> None:
        scheme, _, key = request.headers.get("authorization", "").partition(" ")
        key = key.strip()
        if scheme.lower() != "bearer" or not key:
            raise ApiError(401, "missing API key", {"WWW-Authenticate": "Bearer"})
        digest = hashlib.sha256(key.encode()).digest()
        ok = False
        for h in key_hashes:  # every hash is compared, in constant time
            ok |= hmac.compare_digest(digest, h)
        if not ok:
            raise ApiError(401, "unknown API key", {"WWW-Authenticate": "Bearer"})

    def device_param(request: Request) -> str:
        values = request.query_params.getlist("device_id")
        if len(values) != 1 or not DEVICE_ID.match(values[0]):
            raise ApiError(400, "device_id must be one lower-case UUIDv4")
        return values[0]

    def prefix(device_id: str) -> str:
        return f"results/{device_id}/"

    async def read_body(request: Request) -> bytes:
        length = request.headers.get("content-length")
        if length is not None:
            if not length.isdigit():
                raise ApiError(400, "bad Content-Length")
            if int(length) > MAX_BODY:
                raise ApiError(413, "body over 64 KiB")
        body = bytearray()
        async for chunk in request.stream():
            body += chunk
            if len(body) > MAX_BODY:
                raise ApiError(413, "body over 64 KiB")
        return bytes(body)

    @app.get("/v1/healthz")
    async def healthz():
        return {"ok": True}

    @app.post("/v1/results", status_code=201)
    async def post_result(request: Request):
        authorize(request)
        raw = await read_body(request)
        try:
            body = json.loads(raw, parse_constant=_reject_constant)
        except ValueError:
            raise ApiError(400, "body is not valid JSON") from None
        if not isinstance(body, dict):
            raise ApiError(400, "body must be an object")
        extra = sorted(set(body) - {"device_id", "result"})
        if extra:
            raise ApiError(400, f"unknown field: {extra[0]}"[:200])
        device_id = body.get("device_id")
        if not isinstance(device_id, str) or not DEVICE_ID.match(device_id):
            raise ApiError(400, "device_id must be a lower-case UUIDv4")
        result = body.get("result")
        if not isinstance(result, dict):
            raise ApiError(400, "result must be an object")
        err = next(iter(sorted(result_validator.iter_errors(result), key=str)), None)
        if err is not None:
            where = "/".join(map(str, err.absolute_path)) or "result"
            # The path and the kind of check only: never the posted value.
            raise ApiError(400, f"result invalid at {where} ({err.validator})"[:200])
        received = now()
        rid = f"{received:%Y%m%dT%H%M%SZ}-{secrets.token_hex(4)}"
        doc = {"received_at": iso(received), "result": result}
        storage.put(f"{prefix(device_id)}{rid}.json", json.dumps(doc).encode())
        log.info("stored result dev=%s id=%s", short_hash(device_id), rid)
        return {"id": rid, "received_at": doc["received_at"]}

    @app.get("/v1/results")
    async def list_results(request: Request):
        authorize(request)
        device_id = device_param(request)
        raw_limit = request.query_params.get("limit", str(LIST_DEFAULT))
        if not raw_limit.isdigit() or not 1 <= int(raw_limit) <= LIST_MAX:
            raise ApiError(400, f"limit must be 1..{LIST_MAX}")
        limit = int(raw_limit)
        p = prefix(device_id)
        ids = sorted(
            (k[len(p) : -len(".json")] for k in storage.list(p) if k.endswith(".json")),
            reverse=True,
        )
        items: list[dict[str, Any]] = []
        for rid in ids:
            if len(items) == limit:
                break
            if not RESULT_ID.match(rid):
                continue
            raw = storage.get(f"{p}{rid}.json")
            if raw is None:  # deleted meanwhile
                continue
            doc = json.loads(raw)
            r = doc["result"]
            items.append(
                {"id": rid, "received_at": doc["received_at"]}
                | {f: r[f] for f in SUMMARY_FIELDS}
            )
        return {"items": items}

    @app.delete("/v1/results", status_code=204)
    async def delete_results(request: Request):
        authorize(request)
        device_id = device_param(request)
        keys = storage.list(prefix(device_id))
        for k in keys:
            storage.delete(k)
        log.info("deleted %d results dev=%s", len(keys), short_hash(device_id))
        return Response(status_code=204)

    @app.get("/v1/models/latest")
    async def latest_models(request: Request):
        authorize(request)
        try:
            latest = parse_latest(storage.get(LATEST_KEY))
        except LatestError as e:
            log.warning("%s", e)
            raise ApiError(503, "no models published") from None
        expires = now() + timedelta(seconds=PRESIGN_S)
        models = {}
        for name, m in latest["models"].items():
            models[name] = {
                "version": m["version"],
                "sha256": dict(m["sha256"]),
                "card_url": storage.sign_get(m["card"], PRESIGN_S),
                "file_urls": {
                    f: storage.sign_get(k, PRESIGN_S) for f, k in m["files"].items()
                },
                "expires_at": iso(expires),
            }
        return {"models": models}

    return app
