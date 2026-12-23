"""chiro's PII service: one analyzer, reachable only on the Docker network chiro shares
with it. It keeps nothing: no text, no results, no logs of either. Its routes are in api.py: the
models answer one call at a time, /health at once. The models run in a process of their own, only
while there are texts (models.py); this one loads none of their libraries.
"""

import logging
import os
import signal
import sys

from api import ModelQueue, create_app, server
from models import Models
from versions import describe, describe_injection


def main():
    logging.basicConfig(level=logging.INFO, format="%(message)s")
    # Werkzeug logs every request line; that is all it logs, never a body.
    logging.getLogger("werkzeug").setLevel(logging.WARNING)
    signal.signal(signal.SIGTERM, lambda *_: sys.exit(0))  # the container's first process has no default

    models = Models(idle_seconds=60 * float(os.environ.get("PII_IDLE_MINUTES", "5")))
    # Loaded once before the service answers: the first start downloads the models, and a service
    # whose models do not load must not say it is ready.
    models.load()
    info = {
        **describe(),
        "recognizers": models.recognizers,
        "injection": {"error": models.injection_error} if models.injection_error else describe_injection(),
        "load_seconds": models.load_seconds,
        "ready": True,
    }
    # Each chiro instance sends one call at a time per worker, PII and injection.
    app = create_app(info, models, ModelQueue(limit=8), int(os.environ.get("PII_MAX_CHARS", "200000")))
    print(f"chiro-pii {info['version']} ready in {info['load_seconds']} s", flush=True)
    server(app, "0.0.0.0", 3000).serve_forever()


if __name__ == "__main__":
    main()
