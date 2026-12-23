"""The PII service's HTTP side, apart from its models, so that it can be tested
without them (pii/tests).

POST /analyze {"text": "..."} -> {"version": "...", "ms": 123.4,
                                   "results": [{"type", "start", "end", "score"}]}
    start/end are code-point offsets into the text, end exclusive.
POST /injection {"text": "..."} -> {"version": "...", "ms": 12.3, "score": 0.01, "attack": false}
    the injection classifier: the highest attack score of any chunk.
GET  /health -> {"ready": true, "version": "...", "queued": 0, ...} at once, also while a model works

Every request gets a thread of its own; the models do not. They run one call at a time, on one
thread, in the order the calls came (ModelQueue). So /health never waits for an analysis, and the
memory stays what one call needs. The first call after a quiet time also waits for the models to
load (models.py); /health says "loaded": false until then, and is as ready as ever.
"""

import logging
import threading
import time
from concurrent.futures import ThreadPoolExecutor

from flask import Flask, jsonify, request
from werkzeug.serving import BaseWSGIServer, make_server

from models import ModelsUnavailable, NoClassifier

log = logging.getLogger("chiro-pii")

# What a caller gets when the queue is full; the count behind it goes to the log only.
BUSY = "The PII service is busy. Try again in a moment."
DOWN = "The PII service's models are not running. Try again in a moment."


class Busy(Exception):
    """More calls wait for the models than the queue takes."""


class ModelQueue:
    """Runs every model call on one thread of its own, one at a time, first come first served.

    One thread, not a lock shared by the request threads: torch, its OpenMP pool and the allocator
    see the one thread they saw when the server had no other, so memory does not grow with the
    callers. A call waits at most for the ones before it; chiro sends one at a time per worker.
   More than `limit` calls running or waiting are refused with Busy.
    """

    def __init__(self, limit: int = 8):
        self.limit = limit
        self._pool = ThreadPoolExecutor(max_workers=1, thread_name_prefix="chiro-pii-model")
        self._count = threading.Lock()
        self._queued = 0

    @property
    def queued(self) -> int:
        """Calls running or waiting."""
        return self._queued

    def run(self, fn, *args):
        """fn(*args) on the models' thread; returns its result and the milliseconds it ran."""
        with self._count:
            if self._queued >= self.limit:
                raise Busy(f"busy: {self._queued} calls already running or waiting")
            self._queued += 1
            future = self._pool.submit(_timed, fn, *args)
        try:
            return future.result()
        finally:
            with self._count:
                self._queued -= 1


def _timed(fn, *args):
    start = time.perf_counter()
    result = fn(*args)
    return result, round((time.perf_counter() - start) * 1000, 1)


def create_app(info: dict, models, queue: ModelQueue, max_chars: int) -> Flask:
    """[models] has analyze(text), which gives Presidio's results, injection_score(text), and
    loaded (models.Models). Without a classifier in [info], /injection answers 503 and chiro relies on
    its patterns alone."""
    app = Flask(__name__)

    def text_or_error():
        body = request.get_json(silent=True) or {}
        text = body.get("text")
        if not isinstance(text, str):
            return None, (jsonify({"error": "text missing"}), 400)
        if len(text) > max_chars:
            return None, (jsonify({"error": f"text longer than {max_chars} characters"}), 413)
        return text, None

    def busy(e: Busy):
        log.warning("%s refused: %s", request.path, e)
        return jsonify({"error": BUSY}), 503

    def down(e: ModelsUnavailable):
        log.warning("%s failed: %s", request.path, e)
        return jsonify({"error": DOWN}), 503

    @app.post("/analyze")
    def analyze_route():
        text, error = text_or_error()
        if error:
            return error
        try:
            results, ms = queue.run(models.analyze, text)
        except Busy as e:
            return busy(e)
        except ModelsUnavailable as e:
            return down(e)
        return jsonify({
            "version": info["version"],
            "ms": ms,
            "results": [{"type": r.entity_type, "start": r.start, "end": r.end,
                         "score": round(r.score, 4)} for r in results],
        })

    def no_classifier():
        return jsonify({"error": "no injection classifier"}), 503

    @app.post("/injection")
    def injection_route():
        classifier = info["injection"]
        if "version" not in classifier:
            return no_classifier()
        text, error = text_or_error()
        if error:
            return error
        try:
            score, ms = queue.run(models.injection_score, text)
        except Busy as e:
            return busy(e)
        except ModelsUnavailable as e:
            return down(e)
        except NoClassifier:
            return no_classifier()
        return jsonify({
            "version": classifier["version"],
            "ms": ms,
            "score": round(score, 4),
            "attack": score >= classifier["threshold"],
        })

    @app.get("/health")
    def health():
        return jsonify({**info, "loaded": models.loaded, "queued": queue.queued})

    return app


def server(app: Flask, host: str, port: int) -> BaseWSGIServer:
    """Werkzeug's server with a thread per request; serve_forever() runs it."""
    return make_server(host, port, app, threaded=True)
