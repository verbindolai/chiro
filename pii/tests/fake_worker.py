"""Speaks worker.py's side of the pipe without models. In a text, "die" ends the process at
once, "fail" is an error; any other text comes back as one PERSON. The score is the process's id."""

import json
import os
import sys

NO_CLASSIFIER = "no-classifier" in sys.argv
if "broken" in sys.argv:
    sys.exit(3)


def answer(o):
    print(json.dumps(o), flush=True)


answer({"recognizers": ["Fake"], "injection_error": "OSError" if NO_CLASSIFIER else None, "load_seconds": 0.1})
for line in sys.stdin:
    call = json.loads(line)
    if call["text"] == "die":
        os._exit(9)
    if call["text"] == "fail":
        answer({"error": "ValueError"})
    elif call["do"] == "analyze":
        answer({"results": [["PERSON", 0, len(call["text"]), 0.9]]})
    else:
        answer({"score": os.getpid()})
