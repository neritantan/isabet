"""isabet run --rules-override: applied over rules.json, checked against
rules.schema.json, recorded in run.json (file and live mode)."""

import json

import pytest
from isabet.cli import main
from isabet.guidance.rules import load_rules_override, rules_errors, with_override
from isabet.paths import SHARED, load_rules
from test_pipeline import FakeTracker, needs_ffmpeg, write_video

RULES = load_rules()
DEMO = SHARED / "rules" / "demo.json"


def write(tmp_path, values, name="o.json"):
    p = tmp_path / name
    p.write_text(json.dumps(values))
    return p


def test_rules_json_itself_is_valid():
    assert rules_errors(RULES) == []


def test_demo_override_is_applied():
    rules, info = load_rules_override(str(DEMO))
    assert rules["timers_s"]["close_eye"] == 10
    # The demo's aim tolerance (phone measurements, docs/notes/android-real-tip.md).
    assert rules["aim"]["tip_over_eye_tolerance_mm"] == 8
    # Only those values change; the rest, rules_version included, is rules.json's.
    assert (
        rules["timers_s"]["second_drug_wait"] == RULES["timers_s"]["second_drug_wait"]
    )
    assert rules["aim"]["tip_too_close_mm"] == RULES["aim"]["tip_too_close_mm"]
    assert rules["language"] == "en"
    changed = ("language", "timers_s", "aim")
    rest = {k: v for k, v in rules.items() if k not in changed}
    assert rest == {k: v for k, v in RULES.items() if k not in changed}
    assert info == {
        "path": str(DEMO),
        "values": {
            "language": "en",
            "timers_s": {"close_eye": 10},
            "aim": {"tip_over_eye_tolerance_mm": 8},
        },
    }
    # rules.json itself unchanged
    assert RULES["language"] == "tr"
    assert RULES["timers_s"]["close_eye"] != 10
    assert RULES["aim"]["tip_over_eye_tolerance_mm"] == 5


def test_no_override():
    rules, info = load_rules_override(None)
    assert rules == RULES and info is None


@pytest.mark.parametrize(
    ("values", "match"),
    [
        ({"timers_s": {"close_eye": "ten"}}, "close_eye"),
        ({"timers_s": {"clos_eye": 10}}, "clos_eye"),  # typo: unknown key
        ({"timer_s": {"close_eye": 10}}, "timer_s"),
        ({"calibration": {"duration_s": -1}}, "duration_s"),
        ({"safety": {"redrop_prompt_enabled": True}}, "redrop_prompt_enabled"),
        ({"timers_s": 10}, "timers_s"),
        ({"rules_version": "9.9.9"}, "rules_version"),
        ({"schema_version": 2}, "schema_version"),
        ([1, 2], "JSON object"),
    ],
)
def test_invalid_override_is_refused(values, match):
    with pytest.raises((ValueError, TypeError), match=match):
        with_override(RULES, values)


def test_cli_file_mode_refuses_a_bad_override(tmp_path, capsys):
    bad = write(tmp_path, {"timers_s": {"close_eye": -5}})
    assert (
        main(
            [
                "run",
                "--source",
                "file",
                "--video",
                "x",
                "--out-dir",
                str(tmp_path),
                "--rules-override",
                str(write(tmp_path, [1], "list.json")),
            ]
        )
        == 2
    )
    argv = ["run", "--source", "file", "--video", "x", "--out-dir", str(tmp_path)]
    assert main([*argv, "--rules-override", str(bad)]) == 2
    assert main([*argv, "--rules-override", str(tmp_path / "none.json")]) == 2
    err = capsys.readouterr().err
    assert "--rules-override" in err and "close_eye" in err


def test_cli_live_mode_refuses_a_bad_override_before_the_camera(tmp_path, capsys):
    bad = write(tmp_path, {"aim": {"tip_too_close_mm": "near"}})
    assert main(["run", "--source", "camera", "--rules-override", str(bad)]) == 2
    assert "tip_too_close_mm" in capsys.readouterr().err


@needs_ffmpeg
def test_run_file_uses_and_records_the_override(tmp_path, schema_errors, monkeypatch):
    from isabet import pipeline

    seen = {}
    real = pipeline.Session

    def spy(**kw):
        seen["rules"] = kw["rules"]
        return real(**kw)

    monkeypatch.setattr(pipeline, "Session", spy)
    rules, info = load_rules_override(str(DEMO))
    video = write_video(tmp_path / "in.avi", n=4, size=(320, 240))
    model = tmp_path / "m.task"
    model.write_bytes(b"x")
    run = pipeline.run_file(
        video,
        tmp_path / "out",
        tracker=FakeTracker(),
        model=model,
        focal_px=1000,
        rules=rules,
        rules_override=info,
        log=lambda _: None,
    )
    assert seen["rules"]["timers_s"]["close_eye"] == 10
    assert schema_errors("run", run) == []
    written = json.loads((tmp_path / "out" / "run.json").read_text())
    assert written["rules_override"] == info
    assert written["rules_version"] == RULES["rules_version"]


def test_run_live_records_the_override(tmp_path, schema_errors):
    from test_live import _run

    rules, info = load_rules_override(str(DEMO))
    model = tmp_path / "m.task"
    model.write_bytes(b"x")
    _, out, _ = _run(tmp_path, model, rules=rules, rules_override=info)
    run = json.loads((out / "run.json").read_text())
    assert schema_errors("run", run) == []
    assert run["rules_override"] == info
    _, out, _ = _run(tmp_path / "plain", model)
    assert json.loads((out / "run.json").read_text())["rules_override"] is None
