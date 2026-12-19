"""Run report: a short summary of one `isabet run` folder.

Usage: make run-report RUN_DIR=<run folder>
       uv run --project app python tools/run_report.py <run folder>

Reads frames.jsonl, run.json and result.json (isabet.analysis.run_report) and
prints a markdown report: the state timeline, the alerts played, alert
latency (channel free and busy apart, against rules alerts.max_latency_ms),
face and tip detection rates, the calibration baselines, the tip-to-eye
distance at the aiming alerts, and why the run stopped. The same text goes to
<run folder>/report.md (data stays under $ISABET_DATA, never in the repo).
"""

from __future__ import annotations

import sys
from pathlib import Path

from isabet.analysis.run_report import analyse, markdown, read_run
from isabet.paths import load_rules


def main(argv=None) -> int:
    argv = sys.argv[1:] if argv is None else argv
    if len(argv) != 1:
        print("usage: run_report.py <run folder>", file=sys.stderr)
        return 2
    run_dir = Path(argv[0])
    if not (run_dir / "frames.jsonl").is_file():
        print(f"run-report: no frames.jsonl in {run_dir}", file=sys.stderr)
        return 1
    lines, run, result = read_run(run_dir)
    current = load_rules()["rules_version"]
    if run.get("rules_version") not in (None, current):
        print(
            f"WARNING: the run used rules {run['rules_version']}, rules.json is "
            f"now {current}; the re-run uses today's rules",
            file=sys.stderr,
        )
    text = markdown(analyse(lines, run, result), title=f"Run report: {run_dir.name}")
    print(text, end="")
    (run_dir / "report.md").write_text(text, encoding="utf-8")
    return 0


if __name__ == "__main__":
    sys.exit(main())
