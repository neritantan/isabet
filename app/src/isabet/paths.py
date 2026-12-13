"""Where the repo, the shared contracts and the data folder are."""

from __future__ import annotations

import json
import os
from pathlib import Path

DEFAULT_DATA = "/srv/isabet-data"

# app/src/isabet/paths.py -> parents[3] is the repo root.
REPO = Path(__file__).resolve().parents[3]
SHARED = REPO / "shared"
CONTRACTS = SHARED / "contracts"


def data_dir() -> Path:
    """$ISABET_DATA, or the default data folder."""
    return Path(os.environ.get("ISABET_DATA", DEFAULT_DATA))


def load_json(path: Path):
    return json.loads(path.read_text(encoding="utf-8"))


def load_rules() -> dict:
    return load_json(SHARED / "rules" / "rules.json")


def load_alerts() -> list[dict]:
    return load_json(SHARED / "alerts" / "alerts.json")["alerts"]
