"""The models, in a process of their own (worker.py) that runs only while it is needed: the
first call starts it, and after a while without calls it ends and gives its memory back.
What is left is this process, which answers /health all the time.
"""

import json
import logging
import os
import subprocess
import sys
import threading
import time
from pathlib import Path
from typing import NamedTuple

log = logging.getLogger("chiro-pii")

WORKER = [sys.executable, str(Path(__file__).resolve().parent / "worker.py")]


class ModelsUnavailable(Exception):
    """The models' process did not start, or it ended during a call."""


class NoClassifier(Exception):
    """The injection classifier did not load; the analyzer did."""


class Result(NamedTuple):
    entity_type: str
    start: int
    end: int
    score: float


class Models:
    def __init__(self, idle_seconds: float, command: list[str] | None = None):
        """Ends the process after [idle_seconds] without a call; 0 keeps it running."""
        self.idle_seconds = idle_seconds
        self._command = command or WORKER
        self._process: subprocess.Popen | None = None
        self._last = 0.0
        # Held during a start, a call and a stop, so the process never ends under a call.
        self._lock = threading.Lock()
        self._loaded_once = False
        self.recognizers: list[str] = []
        self.injection_error: str | None = None
        self.load_seconds: float | None = None
        if idle_seconds > 0:
            threading.Thread(target=self._watch, name="chiro-pii-idle", daemon=True).start()

    @property
    def loaded(self) -> bool:
        p = self._process
        return p is not None and p.poll() is None

    def load(self):
        """Starts the process if it does not run, and waits until its models are loaded."""
        with self._lock:
            self._start()
            self._last = time.monotonic()

    def analyze(self, text: str) -> list[Result]:
        return [Result(*r) for r in self._call("analyze", text)["results"]]

    def injection_score(self, text: str) -> float:
        if self.injection_error:
            raise NoClassifier(self.injection_error)
        return self._call("injection", text)["score"]

    def stop(self):
        with self._lock:
            self._stop()

    def _call(self, do: str, text: str) -> dict:
        with self._lock:
            self._start()
            if do == "injection" and self.injection_error:
                raise NoClassifier(self.injection_error)
            try:
                answer = self._exchange({"do": do, "text": text})
            finally:
                self._last = time.monotonic()
        if "error" in answer:
            raise RuntimeError(f"{do} failed: {answer['error']}")
        return answer

    def _start(self):
        if self.loaded:
            return
        if self._process is not None:
            log.warning("the models' process had ended by itself (exit %s)", self._process.returncode)
            self._stop()
        env = dict(os.environ)
        if self._loaded_once:
            env["HF_HUB_OFFLINE"] = "1"  # the models are there: a restart needs no network
        self._process = subprocess.Popen(self._command, stdin=subprocess.PIPE, stdout=subprocess.PIPE,
                                         text=True, encoding="utf-8", env=env)
        ready = self._exchange()
        self.recognizers = ready["recognizers"]
        self.injection_error = ready["injection_error"]
        self.load_seconds = ready["load_seconds"]
        self._loaded_once = True
        log.info("models loaded in %s s", self.load_seconds)

    def _exchange(self, call: dict | None = None) -> dict:
        """Sends [call], if any, and reads the next answer."""
        p = self._process
        try:
            if call is not None:
                p.stdin.write(json.dumps(call) + "\n")
                p.stdin.flush()
            line = p.stdout.readline()
        except OSError:
            line = ""
        if not line:
            self._stop()
            raise ModelsUnavailable(f"the models' process ended (exit {p.returncode})")
        return json.loads(line)

    def _stop(self):
        p, self._process = self._process, None
        if p is None:
            return
        try:
            p.stdin.close()
        except OSError:
            pass
        try:
            p.wait(10)
        except subprocess.TimeoutExpired:
            p.kill()
            p.wait()
        p.stdout.close()

    def _watch(self):
        while True:
            time.sleep(min(self.idle_seconds / 4, 15))
            with self._lock:
                if self.loaded and time.monotonic() - self._last >= self.idle_seconds:
                    self._stop()
                    log.info("no text for %g s: models unloaded", self.idle_seconds)
