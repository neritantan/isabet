"""Publish a model folder to OBS. Run ON THE SERVER: the OBS keys stay there.

    ( set -a; . /etc/isabet/obs.env; set +a
      /opt/isabet/venv/bin/python /opt/isabet/src/cloud/api/tools/upload_model.py \
      /root/models/<name> --dry-run )

The folder holds model_card.json and the files it names; how it gets to the
server: docs/cloud.md, Publishing a model.
Exit codes: 0 done, 1 refused (bad card, sha256 mismatch, version exists), 2 setup.
"""

from __future__ import annotations

import argparse
import os
import sys
from pathlib import Path

from isabet_cloud_api import config
from isabet_cloud_api.models import LatestError
from isabet_cloud_api.storage import ObsStorage, StorageError
from isabet_cloud_api.upload import UploadError, upload


def main(argv: list[str] | None = None) -> int:
    ap = argparse.ArgumentParser(description=__doc__.split("\n")[0])
    ap.add_argument(
        "folder", type=Path, help="folder with model_card.json and the model files"
    )
    ap.add_argument(
        "--dry-run", action="store_true", help="check and print, write nothing"
    )
    ap.add_argument(
        "--allow-downgrade",
        action="store_true",
        help="let latest.json point at a version not newer than the current one",
    )
    args = ap.parse_args(argv)

    missing = [v for v in config.OBS_VARS if not os.environ.get(v)]
    if missing:
        print(
            f"not set: {', '.join(missing)} (load /etc/isabet/obs.env)", file=sys.stderr
        )
        return 2
    storage = ObsStorage({v: os.environ[v] for v in config.OBS_VARS})
    try:
        upload(
            args.folder,
            storage,
            dry_run=args.dry_run,
            allow_downgrade=args.allow_downgrade,
        )
    except (UploadError, LatestError) as e:
        print(f"refused: {e}", file=sys.stderr)
        return 1
    except StorageError as e:
        print(f"storage: {e}", file=sys.stderr)
        return 2
    return 0


if __name__ == "__main__":
    sys.exit(main())
