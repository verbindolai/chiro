"""What the service is made of, read from its configuration alone: the process that answers
/health knows it without loading a model (models.py)."""

import hashlib
import os
from pathlib import Path

import yaml

CONF = Path(os.environ.get("PII_CONF_DIR", "/conf"))
SPACY_MODEL = "de_core_news_md"


def config_version() -> str:
    """Identifies what this analyzer finds: the configuration files and the pinned versions.
    chiro analyses a text again when it changes."""
    h = hashlib.sha256()
    for name in ("gliner.yaml", "recognizers-de.yaml", "allow-list-de.txt"):
        h.update(name.encode())
        h.update((CONF / name).read_bytes())
    h.update(Path("/app/requirements.txt").read_bytes() if Path("/app/requirements.txt").exists() else b"")
    return "l-" + h.hexdigest()[:12]


def describe() -> dict:
    """The analyzer, as /health names it."""
    g = yaml.safe_load((CONF / "gliner.yaml").read_text(encoding="utf-8"))
    return {
        "version": config_version(),
        "spacy": SPACY_MODEL,
        "gliner": {"model": g["model"], "threshold": g["threshold"]},
    }


def describe_injection() -> dict:
    """The injection classifier, as /health names it."""
    raw = (CONF / "injection.yaml").read_bytes()
    c = yaml.safe_load(raw)
    return {
        "model": c["model"],
        "threshold": float(c["threshold"]),
        "version": "inj-" + hashlib.sha256(raw).hexdigest()[:12],
    }
