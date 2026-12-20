"""Publish a model folder to the bucket (used by tools/upload_model.py, on the server).

A folder holds model_card.json and the files it names. Steps:
1. check the card against shared/contracts/model_card.schema.json;
2. check each file's sha256 against the card;
3. upload the files, then the card, to models/<name>/<version>/;
4. read models/latest.json, set <name> to this version, write it back.
"""

from __future__ import annotations

import hashlib
import json
from collections.abc import Callable
from datetime import UTC, datetime
from pathlib import Path

from jsonschema import Draft202012Validator

from . import config
from .models import LATEST_KEY, empty_latest, latest_errors, model_prefix, parse_latest
from .storage import Storage


class UploadError(Exception):
    pass


def _sha256(path: Path) -> str:
    h = hashlib.sha256()
    with path.open("rb") as f:
        for block in iter(lambda: f.read(1 << 20), b""):
            h.update(block)
    return h.hexdigest()


def _version_key(v: str) -> tuple[int, ...]:
    return tuple(int(p) for p in v.split("."))


def load_card(folder: Path) -> dict:
    card_path = folder / "model_card.json"
    if not card_path.is_file():
        if (folder / "model_info.json").is_file():
            raise UploadError(
                f"{folder} has model_info.json (from isabet-train) but no model_card.json. "
                "Make the card first with the card tool: make model-card NAME=<name> "
                "(tools/card_from_info.py), then run this again."
            )
        raise UploadError(f"no model_card.json in {folder}")
    try:
        card = json.loads(card_path.read_text(encoding="utf-8"))
    except ValueError as e:
        raise UploadError(f"model_card.json is not JSON: {e}") from None
    schema = json.loads((config.CONTRACTS / "model_card.schema.json").read_text())
    errs = sorted(Draft202012Validator(schema).iter_errors(card), key=str)
    if errs:
        where = "/".join(map(str, errs[0].absolute_path)) or "(card)"
        raise UploadError(f"model_card.json invalid at {where}: {errs[0].message}")
    if set(card["files"]) != set(card["sha256"]):
        raise UploadError("model_card.json: files and sha256 name different formats")
    return card


def plan(folder: Path) -> tuple[dict, dict[str, Path]]:
    """The checked card and the local file of each format."""
    card = load_card(folder)
    files: dict[str, Path] = {}
    for fmt, name in card["files"].items():
        if Path(name).name != name:
            raise UploadError(f"files.{fmt}: {name!r} must be a bare file name")
        path = folder / name
        if not path.is_file():
            raise UploadError(f"files.{fmt}: {path} not found")
        got = _sha256(path)
        if got != card["sha256"][fmt]:
            raise UploadError(
                f"sha256 mismatch for {name}: card {card['sha256'][fmt]}, file {got}"
            )
        files[fmt] = path
    return card, files


def upload(
    folder: Path,
    storage: Storage,
    *,
    dry_run: bool = False,
    allow_downgrade: bool = False,
    now: Callable[[], datetime] = lambda: datetime.now(UTC),
    out: Callable[[str], None] = print,
) -> dict:
    """Returns the new latest.json (also on a dry run, where nothing is written)."""
    card, files = plan(folder)
    name, version = card["model"], card["version"]
    prefix = model_prefix(name, version)

    existing = storage.list(prefix)
    if existing:
        raise UploadError(
            f"{prefix} already holds {len(existing)} object(s); a published version is "
            "never overwritten. Raise the version in the card."
        )
    latest = (
        parse_latest(raw)
        if (raw := storage.get(LATEST_KEY)) is not None
        else empty_latest()
    )
    current = latest["models"].get(name)
    newer = not current or _version_key(version) > _version_key(current["version"])
    if not newer and not allow_downgrade:
        raise UploadError(
            f"{name} {version} is not newer than the published {current['version']}; "
            "use --allow-downgrade to roll back on purpose"
        )

    keys = {fmt: prefix + p.name for fmt, p in files.items()}
    entry = {
        "version": version,
        "card": prefix + "model_card.json",
        "files": keys,
        "sha256": dict(card["sha256"]),
        "uploaded_at": now().strftime("%Y-%m-%dT%H:%M:%SZ"),
    }
    new_latest = {**latest, "models": {**latest["models"], name: entry}}
    errs = latest_errors(new_latest)
    if errs:
        raise UploadError(f"new latest.json would be invalid: {errs[0]}")

    tag = "[dry run] " if dry_run else ""
    for fmt, p in files.items():
        out(f"{tag}upload {p.name} ({p.stat().st_size} B) -> {keys[fmt]}")
    out(f"{tag}upload model_card.json -> {entry['card']}")
    was = current["version"] if current else "none"
    out(f"{tag}update {LATEST_KEY}: {name} {was} -> {version}")
    if dry_run:
        return new_latest

    # Files and card first: latest.json only ever points at complete versions.
    for fmt, p in files.items():
        storage.put(keys[fmt], p.read_bytes())
    storage.put(entry["card"], (folder / "model_card.json").read_bytes())
    # Read again just before writing, so a model of another name published
    # meanwhile is kept.
    raw = storage.get(LATEST_KEY)
    latest = parse_latest(raw) if raw is not None else empty_latest()
    new_latest = {**latest, "models": {**latest["models"], name: entry}}
    storage.put(LATEST_KEY, (json.dumps(new_latest, indent=2) + "\n").encode())
    out("done")
    return new_latest
