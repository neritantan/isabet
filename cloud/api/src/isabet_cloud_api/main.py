"""Entry point: `isabet-cloud-api`, configured from the environment only."""

from __future__ import annotations

import logging
import os
import sys

from . import config


def main() -> int:
    logging.basicConfig(level=logging.INFO, format="%(levelname)s %(name)s %(message)s")
    try:
        settings = config.load(os.environ)
        from .app import create_app
        from .storage import ObsStorage

        app = create_app(settings.api_key_hashes, ObsStorage(settings.obs))
    except config.ConfigError as e:
        print(f"isabet-cloud-api: {e}", file=sys.stderr)
        return 2

    import uvicorn

    uvicorn.run(
        app,
        host=settings.host,
        port=settings.port,
        workers=1,
        access_log=False,  # its lines carry the query string, i.e. the device id
        proxy_headers=False,  # app.client_ip decides when X-Forwarded-For is trusted
        server_header=False,
        log_config=None,
    )
    return 0


if __name__ == "__main__":
    sys.exit(main())
