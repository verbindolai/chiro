"""chiro's PII analyzer: Presidio with spaCy de_core_news_md NER, GLiNER
urchade/gliner_multi_pii-v1, its weights mapped from their file and prompted with chiro's labels
only, and Presidio's German recognizers enabled plus chiro's additions
(conf/recognizers-de.yaml). Letter-spaced runs are collapsed before analysis; PERSON hits made
only of pronouns and role words (conf/allow-list-de.txt) are dropped afterwards.

The answer names detector entities (PERSON, IBAN_CODE, DE_TAX_ID, ...); chiro maps them to its
placeholder types and decides which to redact (core: chiro.core.pii.PresidioDetector).
"""

import functools
from contextlib import contextmanager

import torch
import yaml
from presidio_analyzer import AnalyzerEngine, RecognizerRegistry
from presidio_analyzer.chunkers import CharacterBasedTextChunker
from presidio_analyzer.nlp_engine import NerModelConfiguration, NlpEngineProvider
from presidio_analyzer.predefined_recognizers import GLiNERRecognizer

from recognizers_de import allowed_person, despace, german_recognizers, load_allow_list
from versions import CONF, SPACY_MODEL


@contextmanager
def mapped_checkpoints():
    """GLiNER reads its weights with torch.load, which copies them into memory. In here it maps the
    file instead: a page is read when the model first uses it, and the system may drop it again when
    memory is short. Of the embedding table (a 250k-token vocabulary, about 70 % of the weights) only
    the rows of words that occur are ever read. The numbers, and so the results, are the same."""
    load = torch.load
    torch.load = functools.partial(load, mmap=True)
    try:
        yield
    finally:
        torch.load = load


class ChiroGLiNERRecognizer(GLiNERRecognizer):
    """Prompts GLiNER with the configured labels only. Presidio's GLiNERRecognizer appends
    every entity name any recognizer supports to the label list, which roughly doubles the
    labels: slower, and noisier."""

    def _GLiNERRecognizer__create_input_labels(self, entities):  # overrides the private method
        return list(self.gliner_labels)


def build() -> tuple[AnalyzerEngine, list[str]]:
    """The analyzer and the names of its recognizers."""
    ner = NerModelConfiguration(
        model_to_presidio_entity_mapping={"PER": "PERSON", "LOC": "LOCATION",
                                          "ORG": "ORGANIZATION"},
        labels_to_ignore=["MISC"],
    )
    nlp_engine = NlpEngineProvider(nlp_configuration={
        "nlp_engine_name": "spacy",
        "models": [{"lang_code": "de", "model_name": SPACY_MODEL}],
        "ner_model_configuration": ner.to_dict(),
    }).create_engine()

    registry = RecognizerRegistry(supported_languages=["de"])
    registry.load_predefined_recognizers(languages=["de"], nlp_engine=nlp_engine)

    g = yaml.safe_load((CONF / "gliner.yaml").read_text(encoding="utf-8"))
    with mapped_checkpoints():
        rec = ChiroGLiNERRecognizer(
            supported_language="de",
            entity_mapping=g["labels"],
            model_name=g["model"],
            threshold=float(g["threshold"]),
            map_location="cpu",
            text_chunker=CharacterBasedTextChunker(chunk_size=int(g["chunk_chars"]),
                                                   chunk_overlap=int(g["chunk_overlap"])),
            # Without it GLiNER first fills a whole second model with random weights.
            low_cpu_mem_usage=True,
        )
    registry.add_recognizer(rec)
    # The German phone recognizer (context words, DE/AT/CH) replaces the default one.
    registry.remove_recognizer("PhoneRecognizer", language="de")
    for r in german_recognizers(CONF / "recognizers-de.yaml"):
        registry.add_recognizer(r)

    engine = AnalyzerEngine(registry=registry, nlp_engine=nlp_engine, supported_languages=["de"])
    return engine, sorted(r.name for r in registry.get_recognizers("de", all_fields=True))


_ALLOW: set[str] | None = None


def analyze(engine: AnalyzerEngine, text: str) -> list:
    """Presidio's analysis of the despaced text, offsets mapped back to [text], without
    PERSON hits that are only pronouns and role words."""
    global _ALLOW
    if _ALLOW is None:
        _ALLOW = load_allow_list(CONF / "allow-list-de.txt")
    norm, index = despace(text)
    out = []
    for r in engine.analyze(text=norm, language="de"):
        if r.end <= r.start:
            continue
        if r.entity_type == "PERSON" and allowed_person(norm[r.start:r.end], _ALLOW):
            continue
        r.start, r.end = index[r.start], index[r.end - 1] + 1
        out.append(r)
    return out
