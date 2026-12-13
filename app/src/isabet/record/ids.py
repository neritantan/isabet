"""Recording IDs and where each kind of recording is stored."""

from __future__ import annotations

import re
from pathlib import Path

from isabet.paths import REPO, data_dir

# Data recording: person, session, trial.       e.g. P07_S2_T05
# T1 feasibility: test, person, head angle.      e.g. T1_P01_A30
# T3 feasibility: test, person, location, repeat. e.g. T3_P01_L2_R03
# Development: test clips for building and debugging the pipeline. e.g. dev01
# The same alternatives are in shared/contracts/recording_meta.schema.json (id).
PATTERNS: dict[str, re.Pattern[str]] = {
    "data": re.compile(r"P\d{2}_S\d_T\d{2}"),
    "T1": re.compile(r"T1_P\d{2}_A\d{2}"),
    "T3": re.compile(r"T3_P\d{2}_L\d_R\d{2}"),
    "dev": re.compile(r"dev\d{2}"),
}


class InvalidIdError(ValueError):
    pass


def id_kind(rec_id: str) -> str:
    """'data', 'T1', 'T3' or 'dev'; raises InvalidIdError for anything else."""
    for kind, pattern in PATTERNS.items():
        if pattern.fullmatch(rec_id):
            return kind
    raise InvalidIdError(
        f"invalid recording ID {rec_id!r}; expected P07_S2_T05, T1_P01_A30, "
        "T3_P01_L2_R03 or dev01"
    )


def output_dir(rec_id: str, data: Path | None = None) -> Path:
    """$ISABET_DATA/raw for data recordings, raw/dev for dev recordings,
    $ISABET_DATA/feasibility/<test> for T1 and T3."""
    kind = id_kind(rec_id)
    root = (data or data_dir()).resolve()
    if kind == "data":
        out = root / "raw"
    elif kind == "dev":
        out = root / "raw" / "dev"
    else:
        out = root / "feasibility" / kind
    if out.is_relative_to(REPO):
        raise ValueError(f"refusing to write recordings inside the repo: {out}")
    return out
