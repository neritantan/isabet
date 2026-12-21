"""model_card.json for a model trained with isabet-train.

Usage: make model-card NAME=<name> [VERSION=0.1.0] [MSLITE=<version>] [FORCE=1]
       (e.g. make model-card NAME=uc VERSION=0.1.0 MSLITE=2.11.0)
       uv run --project app python tools/card_from_info.py <model folder>
           [--version 0.1.0] [--score-min 0.25] [--nms-iou 0.5]
           [--mindspore-lite-version V] [--force]

<model folder> is $ISABET_DATA/models/<name>/ (or just <name>) with
<name>.onnx and model_info.json. Writes <model folder>/model_card.json
(isabet.infer.card_from_info), then loads it as `--tip-model onnx:` does:
schema, sha256, input checks, and an ONNX Runtime session whose input shape
must match the card. Refused when model_info.json says
output.runner_compatible false, or the card would not match the schema.
"""

from __future__ import annotations

import argparse
import json
import sys
from pathlib import Path

from isabet.infer.card_from_info import (
    DEFAULT_NMS_IOU,
    DEFAULT_SCORE_MIN,
    DEFAULT_VERSION,
    card_from_info,
    has_tip_class,
    write_card,
)
from isabet.infer.onnx_runner import ModelCardError, OnnxTipDetector, _session
from isabet.paths import data_dir


def main(argv=None) -> int:
    p = argparse.ArgumentParser(description=__doc__.splitlines()[0])
    p.add_argument("model", help="model folder, or a name under $ISABET_DATA/models")
    p.add_argument("--version", default=DEFAULT_VERSION)
    p.add_argument("--score-min", type=float, default=DEFAULT_SCORE_MIN)
    p.add_argument("--nms-iou", type=float, default=DEFAULT_NMS_IOU)
    p.add_argument("--mindspore-lite-version")
    p.add_argument("--force", action="store_true", help="replace model_card.json")
    args = p.parse_args(argv)

    folder = Path(args.model)
    if not folder.is_dir() and "/" not in args.model:
        folder = data_dir() / "models" / args.model
    info_path = folder / "model_info.json"
    try:
        info = json.loads(info_path.read_text(encoding="utf-8"))
        card = card_from_info(
            info,
            folder,
            version=args.version,
            score_min=args.score_min,
            nms_iou=args.nms_iou,
            mindspore_lite_version=args.mindspore_lite_version,
            warn=lambda s: print(s, file=sys.stderr),
        )
        loaded = write_card(card, folder, force=args.force)
    except (OSError, ValueError) as exc:  # CardInfoError, ModelCardError, JSON
        kind = "model card" if isinstance(exc, ModelCardError) else "card-from-info"
        print(f"{kind}: {exc}", file=sys.stderr)
        return 1
    try:
        if has_tip_class(card):
            OnnxTipDetector(loaded)  # format, tip class, session, input shape
        else:
            _session(loaded)
            print(
                f"NOTE: classes {card['output']['classes']} have no tip class; "
                "this model cannot be a --tip-model or go through tip-eval",
                file=sys.stderr,
            )
    except Exception as exc:  # noqa: BLE001 - ModelCardError or an ONNX Runtime error
        print(
            f"model card: {loaded.path} written, but the model does not load: {exc}",
            file=sys.stderr,
        )
        return 1
    print(f"{loaded.path}: {card['model']} {card['version']}, sha256 checked, loads")
    return 0


if __name__ == "__main__":
    sys.exit(main())
