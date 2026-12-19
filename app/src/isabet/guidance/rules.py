"""The rules.json values the guidance logic uses, read once and checked early."""

from __future__ import annotations

from collections.abc import Mapping
from dataclasses import dataclass


@dataclass(frozen=True)
class GuidanceRules:
    calibration_ms: int
    ear_window_ms: int
    straight_pitch_deg: float
    straight_pitch_tolerance_deg: float
    calibration_reset_after_ms: int
    calibration_timeout_ms: int
    closed_ratio: float
    face_lost_tolerance_ms: int
    min_luma: float
    dist_min_mm: float
    dist_max_mm: float
    pitch_min_deg: float
    pitch_max_deg: float
    tip_over_eye_tolerance_mm: float
    tip_too_close_mm: float
    squint_score_min: float
    squeeze_margin: float
    squeeze_max_threshold: float
    drop_window_ms: int
    p_yes_min: float
    p_no_max: float
    close_eye_ms: int
    second_drug_wait_ms: int

    @classmethod
    def from_rules(cls, r: Mapping) -> GuidanceRules:
        """From a rules.json dict; a missing key raises KeyError at start-up."""
        return cls(
            calibration_ms=round(r["calibration"]["duration_s"] * 1000),
            ear_window_ms=round(r["calibration"]["ear_window_s"] * 1000),
            straight_pitch_deg=r["calibration"]["straight_pitch_deg"],
            straight_pitch_tolerance_deg=r["calibration"][
                "straight_pitch_tolerance_deg"
            ],
            calibration_reset_after_ms=r["calibration"]["reset_after_ms"],
            calibration_timeout_ms=round(r["calibration"]["timeout_s"] * 1000),
            closed_ratio=r["ear"]["closed_ratio"],
            face_lost_tolerance_ms=r["face_lost"]["tolerance_ms"],
            min_luma=r["light"]["min_luma"],
            dist_min_mm=r["distance_mm"]["min"],
            dist_max_mm=r["distance_mm"]["max"],
            pitch_min_deg=r["head_pitch_deg"]["min"],
            pitch_max_deg=r["head_pitch_deg"]["max"],
            tip_over_eye_tolerance_mm=r["aim"]["tip_over_eye_tolerance_mm"],
            tip_too_close_mm=r["aim"]["tip_too_close_mm"],
            squint_score_min=r["squeeze"]["squint_score_min"],
            squeeze_margin=r["squeeze"]["margin"],
            squeeze_max_threshold=r["squeeze"]["max_threshold"],
            drop_window_ms=r["drop"]["window_ms"],
            p_yes_min=r["drop"]["p_yes_min"],
            p_no_max=r["drop"]["p_no_max"],
            close_eye_ms=round(r["timers_s"]["close_eye"] * 1000),
            second_drug_wait_ms=round(r["timers_s"]["second_drug_wait"] * 1000),
        )


def merge_overrides(base: Mapping, overrides: Mapping | None) -> dict:
    """rules.json with a scenario's rules_overrides (same nested structure) applied."""
    out = {k: (dict(v) if isinstance(v, Mapping) else v) for k, v in base.items()}
    for key, value in (overrides or {}).items():
        if isinstance(value, Mapping) and isinstance(out.get(key), Mapping):
            out[key] = merge_overrides(out[key], value)
        else:
            out[key] = value
    return out


# ---- --rules-override (isabet run, file and live) ----

FIXED_KEYS = ("schema_version", "rules_version")  # identify rules.json itself


def rules_errors(rules: Mapping) -> list[str]:
    """rules.schema.json errors, as "path: message"."""
    from jsonschema import Draft202012Validator

    from isabet.paths import SHARED, load_json

    v = Draft202012Validator(load_json(SHARED / "contracts" / "rules.schema.json"))
    return sorted(
        f"{'.'.join(str(p) for p in e.absolute_path) or '(top)'}: {e.message}"
        for e in v.iter_errors(rules)
    )


def with_override(base: Mapping, values: Mapping) -> dict:
    """rules.json with an override (same nested structure) applied and
    checked against rules.schema.json; ValueError if the result is not valid
    (unknown keys, wrong types or ranges, the safety flag, ...)."""
    if not isinstance(values, Mapping):
        raise TypeError("a rules override must be a JSON object")
    fixed = [k for k in FIXED_KEYS if k in values]
    if fixed:
        raise ValueError(f"cannot be overridden: {', '.join(fixed)}")
    rules = merge_overrides(base, values)
    errors = rules_errors(rules)
    if errors:
        raise ValueError("; ".join(errors))
    return rules


def load_rules_override(path: str | None) -> tuple[dict, dict | None]:
    """(rules, run.json rules_override) for `isabet run --rules-override`.
    Without a path: rules.json as it is and None."""
    from pathlib import Path

    from isabet.paths import load_json, load_rules

    if path is None:
        return load_rules(), None
    values = load_json(Path(path))
    rules = with_override(load_rules(), values)
    return rules, {"path": str(path), "values": values}
