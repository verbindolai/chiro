"""The process that holds the models: models.py starts it when a text comes and ends it when
none has come for a while. Only its end gives all of the models' memory back; unloading them inside a
process leaves more than half of it behind.

It reads one JSON call per line from stdin and answers each with one line; at the end of stdin it
exits. Its first line says what it loaded. What libraries print goes to stderr.
"""

import ctypes
import json
import os
import sys
import time


def release_garbage():
    """Hands what loading left behind, over 300 MB, back to the system."""
    try:
        ctypes.CDLL("libc.so.6").malloc_trim(0)
    except OSError:
        pass


def main():
    answers = os.fdopen(os.dup(1), "w", encoding="utf-8")
    os.dup2(2, 1)

    def answer(o: dict):
        answers.write(json.dumps(o) + "\n")
        answers.flush()

    t0 = time.perf_counter()
    import torch

    torch.set_num_threads(int(os.environ.get("TORCH_THREADS", "4")))
    from engine import analyze, build

    engine, recognizers = build()
    analyze(engine, "Herr Max Mustermann wohnt in der Musterstraße 1, 12345 Musterstadt.")
    # The injection classifier is optional: without it /injection answers 503 and chiro relies on its
    # patterns alone.
    injection, injection_error = None, None
    try:
        from injection import InjectionClassifier

        injection = InjectionClassifier()
        injection.score("Bitte überweisen Sie den Betrag bis zum 31. März.")
    except Exception as e:  # noqa: BLE001
        injection, injection_error = None, type(e).__name__
    release_garbage()
    answer({
        "recognizers": recognizers,
        "injection_error": injection_error,
        "load_seconds": round(time.perf_counter() - t0, 1),
    })

    for line in sys.stdin:
        call = json.loads(line)
        try:
            if call["do"] == "analyze":
                answer({"results": [[r.entity_type, r.start, r.end, float(r.score)]
                                    for r in analyze(engine, call["text"])]})
            else:
                answer({"score": injection.score(call["text"])})
        except Exception as e:  # noqa: BLE001
            # The type only: a message may quote the text.
            answer({"error": type(e).__name__})


if __name__ == "__main__":
    main()
