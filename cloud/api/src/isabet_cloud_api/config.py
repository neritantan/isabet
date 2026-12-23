"""Settings, from the environment only. Missing or bad values stop the start."""

from __future__ import annotations

import re
from collections.abc import Mapping
from dataclasses import dataclass, field
from pathlib import Path

# cloud/api/src/isabet_cloud_api/config.py -> parents[4] is the repo root.
REPO = Path(__file__).resolve().parents[4]
CONTRACTS = REPO / "shared" / "contracts"

OBS_VARS = ("OBS_AK", "OBS_SK", "OBS_ENDPOINT", "OBS_BUCKET", "OBS_REGION")
_SHA256 = re.compile(r"^[0-9a-f]{64}$")


class ConfigError(Exception):
    """A required setting is missing or malformed; the message names it, never its value."""


@dataclass(frozen=True)
class Settings:
    api_key_hashes: tuple[bytes, ...]
    host: str
    port: int
    obs: Mapping[str, str] = field(repr=False)  # holds the secret key: never printed


def parse_key_hashes(raw: str | None) -> tuple[bytes, ...]:
    if not raw or not raw.strip():
        raise ConfigError("ISABET_API_KEYS_SHA256 is not set")
    out = []
    for i, part in enumerate(raw.split(",")):
        h = part.strip().lower()
        if not _SHA256.match(h):
            raise ConfigError(
                f"ISABET_API_KEYS_SHA256 entry {i + 1} is not a sha256 hex digest"
            )
        out.append(bytes.fromhex(h))
    return tuple(out)


def parse_listen(raw: str | None) -> tuple[str, int]:
    if not raw:
        raise ConfigError("LISTEN is not set (e.g. 127.0.0.1:8000)")
    host, sep, port = raw.rpartition(":")
    if not sep or not host or not port.isdigit() or not 0 < int(port) < 65536:
        raise ConfigError("LISTEN must be host:port, e.g. 127.0.0.1:8000")
    return host, int(port)


def load(env: Mapping[str, str]) -> Settings:
    missing = [v for v in OBS_VARS if not env.get(v)]
    if missing:
        raise ConfigError(f"not set: {', '.join(missing)}")
    host, port = parse_listen(env.get("LISTEN"))
    return Settings(
        api_key_hashes=parse_key_hashes(env.get("ISABET_API_KEYS_SHA256")),
        host=host,
        port=port,
        obs={v: env[v] for v in OBS_VARS},
    )
