"""Write shared/fixtures/scenarios/*.json: synthetic measurement series with
their golden expected output (docs/plan.md §10, contracts README "Scenarios").

Usage: make scenarios (write) / make check-scenarios (part of make check and CI)

The frames are built here from a few phases (calibrate looking straight, wait
in the drop posture, aim, drop, keep the eye closed ...). `expected` is filled
from the Python runner; review the diff by eye whenever it changes. --check
writes nothing and exits 1 if a file would change.
"""

from __future__ import annotations

import argparse
import json
import sys

from isabet.guidance.scenario import run_scenario
from isabet.paths import SHARED, load_rules

OUT = SHARED / "fixtures" / "scenarios"
RULES = load_rules()
DT = 100  # ms per frame: 10 fps keeps the files small
SOUND_MS = 1500  # every alert sound, fixed so times do not depend on the audio
FAST = {  # short timers; thresholds, cooldowns and persistence stay the real ones
    "calibration": {"duration_s": 1, "ear_window_s": 0.5, "timeout_s": 5},
    "timers_s": {"close_eye": 2, "second_drug_wait": 1},
    "drop": {"window_ms": 300},
}
IRIS_PX = 40.0
MM = RULES["measures"]["iris_diameter_mm"] / IRIS_PX
STRAIGHT = RULES["calibration"]["straight_pitch_deg"]
PITCH = RULES["head_pitch_deg"]
POSTURE = STRAIGHT + (PITCH["min"] + PITCH["max"]) / 2  # relative: mid-range
EYE_L, EYE_R = (500.0, 400.0), (300.0, 400.0)  # person's left eye on image right
OPEN_EAR = 0.30
CLOSED_EAR = round(OPEN_EAR * RULES["ear"]["closed_ratio"] / 2, 3)


def face(pitch=POSTURE, ear=OPEN_EAR, **over) -> dict:
    f = {
        "face": True,
        "ear_l": ear,
        "ear_r": ear,
        "pitch_deg": pitch,
        "yaw_deg": 0.0,
        "roll_deg": 0.0,
        "iris_px": IRIS_PX,
        "mm_per_px": round(MM, 6),
        "eye_l": {"x": EYE_L[0], "y": EYE_L[1]},
        "eye_r": {"x": EYE_R[0], "y": EYE_R[1]},
        "squint_score_l": 0.0,
        "squint_score_r": 0.0,
        "face_luma": 120.0,
        "face_width_px": 400.0,
    }
    f.update(over)
    return f


def no_face() -> dict:
    return {"face": False}


def tip_above(eye=EYE_L, mm=30.0, aside_mm=0.0) -> dict:
    """mm above the eye centre (negative: below), aside_mm to the image right."""
    x = round(eye[0] + aside_mm / MM, 3)
    return {"x": x, "y": round(eye[1] - mm / MM, 3), "score": 0.9}


class Builder:
    def __init__(self):
        self.frames: list[dict] = []

    @property
    def t(self) -> int:
        return len(self.frames) * DT

    def add(self, ms: int, make, **extra) -> Builder:
        for _ in range(ms // DT):
            f = {"t_ms": self.t, "i": len(self.frames), **make()}
            f.update({k: v for k, v in extra.items() if v is not None})
            self.frames.append(f)
        return self

    def event(self, kind: str, p=None, make=None) -> Builder:
        """One frame carrying an event: an aiming frame, or make()."""
        e = {"kind": kind, "t_ms": self.t, "p": p}
        body = make() if make else {**face(), "tip": tip_above()}
        f = {"t_ms": self.t, "i": len(self.frames), **body}
        f["events"] = [e]
        self.frames.append(f)
        return self

    # common phases
    def calibrate(self) -> Builder:
        return self.add(1200, lambda: face(pitch=STRAIGHT))

    def wait_for_bottle(self, ms=1000) -> Builder:
        return self.add(ms, face)

    def aim(self, ms=1000, tip=None) -> Builder:
        return self.add(ms, face, tip=tip or tip_above())

    def drop_window(self, p_drop=None) -> Builder:
        return self.add(400, face, tip=tip_above(), p_drop=p_drop)

    def eye_closed(self, ms=2500) -> Builder:
        return self.add(ms, lambda: face(ear=CLOSED_EAR))


def happy(b: Builder, p=0.9, tail_ms=1000) -> Builder:
    b.calibrate().wait_for_bottle().aim().event("DROP", p).drop_window()
    return b.eye_closed().add(tail_ms, face)


def scenarios() -> dict[str, tuple[str, dict, Builder]]:
    s = {}
    s["drop_yes_left"] = (
        (
            "Calibrate upright, wait for the bottle, aim over the left eye, one drop "
            "with p 0.9 (yes), keep the eye closed until TIME_UP."
        ),
        {},
        happy(Builder()),
    )
    s["drop_unsure_second_drug_on"] = (
        (
            "Safety: p 0.5 is unsure; with the second drug on, no second-drug alert "
            "follows (neither WAIT_SECOND_DRUG nor SECOND_DRUG_READY)."
        ),
        {"second_drug_enabled": True},
        happy(Builder(), p=0.5, tail_ms=3000),
    )
    s["drop_yes_second_drug"] = (
        (
            "p 0.9 is yes; with the second drug on, WAIT_SECOND_DRUG after TIME_UP and "
            "SECOND_DRUG_READY after timers_s.second_drug_wait."
        ),
        {"second_drug_enabled": True},
        happy(Builder(), p=0.9, tail_ms=3000),
    )
    s["drop_unknown_p_unsure"] = (
        (
            "Safety: a DROP without a probability and no p_drop is unsure; second drug "
            "on, still no second-drug alert."
        ),
        {"second_drug_enabled": True},
        happy(Builder(), p=None, tail_ms=3000),
    )
    s["p_drop_frames_yes"] = (
        (
            "The DROP event has no p; p_drop 0.8 on the frames of the drop window "
            "decides yes."
        ),
        {},
        Builder()
        .calibrate()
        .wait_for_bottle()
        .aim()
        .event("DROP", None)
        .drop_window(p_drop=0.8)
        .eye_closed()
        .add(500, face),
    )
    s["calibration_refused_then_upright"] = (
        (
            "The head is tilted back 30 deg while calibrating: LOOK_STRAIGHT, no "
            "baseline, calibration restarts; upright afterwards, it is accepted."
        ),
        {},
        Builder()
        .add(2500, lambda: face(pitch=STRAIGHT + 30))
        .calibrate()
        .wait_for_bottle(500),
    )
    s["calibration_timeout_unverified"] = (
        (
            "The head stays tilted back 30 deg: LOOK_STRAIGHT every cooldown until "
            "calibration.timeout_s, then the baseline (the tilted pitch) is "
            "accepted unchecked (calibration_verified false). In SETUP the same "
            "pitch is relative 0, below head_pitch_deg.min, yet TILT_HEAD_BACK is "
            "never raised on an unverified baseline; then the head goes back by "
            "the mid-range relative to that baseline."
        ),
        {},
        Builder()
        .add(6000, lambda: face(pitch=STRAIGHT + 30))
        .add(1000, lambda: face(pitch=STRAIGHT + 30 + (POSTURE - STRAIGHT))),
    )
    s["tip_aside_below_not_too_close"] = (
        (
            "The live trial: the tip 90 mm aside and 60 mm below the eye is not too "
            "close (2D distance about 108 mm) but not over the eye: TIP_NOT_OVER_EYE. "
            "Then 5 mm below the eye centre: within aim.tip_too_close_mm, "
            "TIP_TOO_CLOSE."
        ),
        {},
        Builder()
        .calibrate()
        .wait_for_bottle(500)
        .aim(2000, tip=tip_above(mm=-60.0, aside_mm=90.0))
        .aim(800, tip=tip_above(mm=-5.0)),
    )
    s["squint_baseline_squeeze"] = (
        (
            "Squint 0.45 while calibrating: threshold 0.45 + squeeze.margin. With "
            "the eye closed, squint 0.55 (above the fixed squint_score_min, normal "
            "for this person) gives no alert; 0.7 gives DONT_SQUEEZE_EYE."
        ),
        {},
        Builder()
        .add(
            1200, lambda: face(pitch=STRAIGHT, squint_score_l=0.45, squint_score_r=0.45)
        )
        .wait_for_bottle()
        .aim()
        .event("DROP", 0.9)
        .drop_window()
        .add(1000, lambda: face(ear=CLOSED_EAR, squint_score_l=0.55))
        .add(1500, lambda: face(ear=CLOSED_EAR, squint_score_l=0.7))
        .add(500, face),
    )
    s["squint_high_baseline_capped"] = (
        (
            "Squint 0.85 while calibrating: p90 + squeeze.margin would be 1.05 and "
            "the alert could never play; the threshold is capped at "
            "squeeze.max_threshold 0.9. With the eye closed, 0.88 gives no alert, "
            "0.95 gives DONT_SQUEEZE_EYE."
        ),
        {},
        Builder()
        .add(
            1200, lambda: face(pitch=STRAIGHT, squint_score_l=0.85, squint_score_r=0.85)
        )
        .wait_for_bottle()
        .aim()
        .event("DROP", 0.9)
        .drop_window()
        .add(1000, lambda: face(ear=CLOSED_EAR, squint_score_l=0.88))
        .add(1500, lambda: face(ear=CLOSED_EAR, squint_score_l=0.95))
        .add(500, face),
    )
    s["tip_too_close_interrupts"] = (
        (
            "BOTTLE_NOT_VISIBLE is playing when the tip appears 3 mm above the eye: "
            "TIP_TOO_CLOSE (priority 90) interrupts it."
        ),
        {},
        Builder()
        .calibrate()
        .wait_for_bottle(500)
        .aim(800, tip=tip_above(mm=3.0))
        .aim(500),
    )
    s["mirrored_unknown"] = (
        "Unknown mirroring: the result eye is unknown, never guessed.",
        {"mirrored": None},
        happy(Builder()),
    )
    s["face_lost_while_eye_closed"] = (
        (
            "The face is lost for 0.5 s with the eye closed: the timer keeps going, "
            "eye_closed_s cannot be measured (null)."
        ),
        {},
        Builder()
        .calibrate()
        .wait_for_bottle()
        .aim()
        .event("DROP", 0.9)
        .drop_window()
        .eye_closed(1000)
        .add(500, no_face)
        .eye_closed(1000)
        .add(500, face),
    )
    s["tip_contact"] = (
        "The tip touches the eye while aiming: tip_contact true.",
        {},
        Builder()
        .calibrate()
        .wait_for_bottle()
        .aim(500)
        .event("TIP_CONTACT")
        .aim(400)
        .event("DROP", 0.9)
        .drop_window()
        .eye_closed()
        .add(500, face),
    )
    s["drop_after_face_lost"] = (
        (
            "The face is lost while aiming until AIMING falls back to SETUP; then a "
            "DROP arrives, still without a face. It counts: DROP, the left eye that "
            "was aimed at, and EYE_CLOSED after the window."
        ),
        {},
        Builder()
        .calibrate()
        .wait_for_bottle()
        .aim()
        .add(1200, no_face)
        .event("DROP", 0.9, make=no_face)
        .add(200, no_face)
        .add(200, face)
        .eye_closed()
        .add(500, face),
    )
    s["drop_in_first_setup_ignored"] = (
        (
            "A DROP in the first SETUP, before any AIMING, is ignored: no DROP state, "
            "drop_count 0; the session goes on to AIMING."
        ),
        {},
        Builder()
        .calibrate()
        .wait_for_bottle(500)
        .event("DROP", 0.9, make=face)
        .wait_for_bottle(500)
        .aim(500),
    )
    s["drop_after_face_lost_eye_closed"] = (
        (
            "The face is lost while aiming and comes back with the eye already closed, "
            "for longer than calibration.ear_window_s; then the DROP arrives. The "
            "open-eye EAR stays the one from the end of AIMING, so the closed eye is "
            "measured as closed."
        ),
        {},
        Builder()
        .calibrate()
        .wait_for_bottle()
        .aim()
        .add(1100, no_face)
        .eye_closed(1000)
        .event("DROP", 0.9, make=lambda: face(ear=CLOSED_EAR))
        .eye_closed()
        .add(500, face),
    )
    return s


def build(name: str, description: str, settings: dict, b: Builder) -> dict:
    sc = {
        "schema_version": 1,
        "name": name,
        "description": description,
        "eye": "left",
        **settings,
        "sound_ms": SOUND_MS,
        "rules_overrides": FAST,
        "frames": b.frames,
    }
    sc["expected"] = run_scenario(sc)
    return sc


def dumps(sc: dict) -> str:
    """One frame and one expected item per line, so diffs stay readable."""
    head = {k: v for k, v in sc.items() if k not in ("frames", "expected")}
    lines = ["{"]
    for k, v in head.items():
        lines.append(f"  {json.dumps(k)}: {json.dumps(v, ensure_ascii=False)},")
    lines.append('  "frames": [')
    lines += [f"    {json.dumps(f)}," for f in sc["frames"]]
    lines[-1] = lines[-1].rstrip(",")
    lines.append("  ],")
    lines.append('  "expected": {')
    exp = sc["expected"]
    for j, key in enumerate(("alerts", "states")):
        items = exp[key]
        lines.append(f'    "{key}": [')
        lines += [f"      {json.dumps(x)}," for x in items]
        if items:
            lines[-1] = lines[-1].rstrip(",")
        lines.append("    ],")
    lines.append(f'    "result": {json.dumps(exp["result"])}')
    lines.append("  }")
    lines.append("}")
    return "\n".join(lines) + "\n"


def main(argv=None) -> int:
    ap = argparse.ArgumentParser(description=__doc__.splitlines()[0])
    ap.add_argument("--check", action="store_true", help="exit 1 if a file differs")
    a = ap.parse_args(argv)
    OUT.mkdir(parents=True, exist_ok=True)
    changed = []
    for name, (desc, settings, b) in scenarios().items():
        text = dumps(build(name, desc, settings, b))
        path = OUT / f"{name}.json"
        if not path.is_file() or path.read_text(encoding="utf-8") != text:
            changed.append(path.name)
            if not a.check:
                path.write_text(text, encoding="utf-8")
    for n in changed:
        print(("differs: " if a.check else "wrote: ") + n)
    if a.check and changed:
        print(
            "Scenario files are out of date with rules.json or the guidance code: "
            "run `make scenarios` and review the diff.",
            file=sys.stderr,
        )
        return 1
    return 0


if __name__ == "__main__":
    sys.exit(main())
