"""Print a run's f_px from its run.json, or nothing if it has none.

Usage: python tools/run_f_px.py <run.json>   (make demo-replay)
"""

import json
import sys

if __name__ == "__main__":
    with open(sys.argv[1], encoding="utf-8") as f:
        print(json.load(f).get("f_px") or "")
