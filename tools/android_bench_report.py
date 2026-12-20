"""Summarise Android bench runs (BenchActivity CSVs pulled by tools/android_bench.sh).

Every figure comes from the frame timestamps and timings the app logged; the
first --warmup seconds (from the first frame) are left out. One row per run:

    uv run --project app python tools/android_bench_report.py $ISABET_DATA/derived/android_bench/<session>/*
"""

from __future__ import annotations

import argparse
import csv
import json
import sys
from pathlib import Path

import numpy as np


def load(path: Path) -> dict[str, np.ndarray]:
    with path.open() as f:
        rows = list(csv.DictReader(f))
    if not rows:
        return {}
    return {
        k: np.array([float(r[k]) if r[k] != "" else np.nan for r in rows])
        for k in rows[0]
    }


def q(a: np.ndarray, p: float) -> float:
    a = a[~np.isnan(a)]
    return float(np.percentile(a, p)) if a.size else float("nan")


def summarise(run: Path, warmup_s: float) -> dict:
    meta = json.loads((run / "meta.json").read_text())
    out: dict = {
        "run": run.name,
        "backend": meta.get("backend"),
        "requested_fps": meta.get("requested_fps"),
        "frame": meta.get("frame"),
        "stream": meta.get("stream"),
        "delegate": meta.get("delegate"),
        "error": meta.get("error"),
        "detail": meta.get("detail"),
        "extras": meta.get("extras"),
        "thermal": f"{meta.get('thermal_start')}->{meta.get('thermal_end')}",
    }
    fr = load(run / "frames.csv")
    if not fr:
        out["delivered_fps"] = 0.0
        return out
    t0 = fr["t_ns"].min()
    cut = t0 + warmup_s * 1e9
    keep = fr["t_ns"] >= cut
    t = np.unique(fr["t_ns"][keep])
    span = (t[-1] - t[0]) / 1e9 if t.size > 1 else float("nan")
    dt = np.diff(t) / 1e6
    out |= {
        "seconds": round(span, 1),
        "delivered_fps": round((t.size - 1) / span, 1) if t.size > 1 else 0.0,
        "dt_med_ms": round(q(dt, 50), 2),
        "dt_p95_ms": round(q(dt, 95), 2),
        "gaps": int((dt > 1.5 * q(dt, 50)).sum()) if dt.size else 0,
        "fetch_med_ms": round(q(fr["fetch_ms"][keep], 50), 2),
        "fetch_p95_ms": round(q(fr["fetch_ms"][keep], 95), 2),
        "arrive_med_ms": round(
            q((fr["ready_ns"][keep] - fr["t_ns"][keep]) / 1e6, 50), 1
        ),
    }
    cap = load(run / "captures.csv")
    if cap:
        ct = np.unique(cap["t_ns"][cap["t_ns"] >= cut])
        out["camera_fps"] = (
            round((ct.size - 1) / ((ct[-1] - ct[0]) / 1e9), 1) if ct.size > 1 else 0.0
        )
        m = cap["t_ns"] >= cut
        out["exposure_ms"] = round(q(cap["exposure_ns"][m] / 1e6, 50), 2)
        out["iso"] = (
            int(q(cap["iso"][m], 50)) if np.any(~np.isnan(cap["iso"][m])) else None
        )
        out["frame_dur_ms"] = round(q(cap["frame_duration_ns"][m] / 1e6, 50), 2)
    dr = load(run / "drops.csv")
    out["source_drops"] = int((dr["t_ns"] >= cut).sum()) if dr else 0
    lost = (
        (out.get("camera_fps", 0) - out["delivered_fps"]) * span
        if "camera_fps" in out
        else float("nan")
    )
    out["frames_lost_vs_camera"] = round(float(lost)) if np.isfinite(lost) else None
    mp = load(run / "mp.csv")
    if mp:
        m = mp["t_ns"] >= cut
        out |= {
            "mp_hz": round(m.sum() / span, 1),
            "mp_med_ms": round(q(mp["mp_ms"][m], 50), 2),
            "mp_p95_ms": round(q(mp["mp_ms"][m], 95), 2),
            "mp_e2e_med_ms": round(q((mp["done_ns"][m] - mp["t_ns"][m]) / 1e6, 50), 1),
            "mp_e2e_p95_ms": round(q((mp["done_ns"][m] - mp["t_ns"][m]) / 1e6, 95), 1),
            "face_pct": round(100 * np.nanmean(mp["face"][m]), 1),
            "luma": round(q(mp["luma"][m], 50), 1),
            "noise": round(q(mp["noise"][m], 50), 2),
            "mp_busy_skips": int(fr["mp_busy"][keep].sum()),
        }
    cr = load(run / "crop.csv")
    if cr:
        m = cr["t_ns"] >= cut
        n_frames = int(keep.sum())
        out |= {
            "crop_frac": round(m.sum() / n_frames, 3) if n_frames else 0.0,
            "crop_prep_med_ms": round(q(cr["prep_ms"][m], 50), 2),
            "crop_med_ms": round(q(cr["run_ms"][m], 50), 2),
            "crop_p95_ms": round(q(cr["run_ms"][m], 95), 2),
            "crop_e2e_med_ms": round(
                q((cr["done_ns"][m] - cr["t_ns"][m]) / 1e6, 50), 1
            ),
            "crop_e2e_p95_ms": round(
                q((cr["done_ns"][m] - cr["t_ns"][m]) / 1e6, 95), 1
            ),
            "crop_busy_skips": int(fr["crop_busy"][keep].sum()),
        }
    kept = True
    if "mp_hz" in out:
        kept &= out["mp_hz"] >= 0.9 * min(30.0, out["delivered_fps"])
    if "crop_frac" in out:
        kept &= out["crop_frac"] >= 0.97
    out["kept_up"] = bool(kept) if ("mp_hz" in out or "crop_frac" in out) else None
    return out


def main() -> None:
    ap = argparse.ArgumentParser(description=__doc__.splitlines()[0])
    ap.add_argument("runs", nargs="+", type=Path)
    ap.add_argument(
        "--warmup", type=float, default=5.0, help="seconds left out at the start"
    )
    ap.add_argument("--json", action="store_true", help="one JSON object per run")
    a = ap.parse_args()
    for r in a.runs:
        if not (r / "meta.json").exists():
            print(f"{r}: no meta.json", file=sys.stderr)
            continue
        s = summarise(r, a.warmup)
        if a.json:
            print(json.dumps(s))
        else:
            print(s["run"])
            for k, v in s.items():
                if k != "run":
                    print(f"  {k}: {v}")


if __name__ == "__main__":
    main()
