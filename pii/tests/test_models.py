"""The models' process with a stand-in for it (fake_worker.py): it starts with the first
call, ends after a quiet time, and one that dies is an error, never an empty answer."""

import sys
import time
import unittest
from pathlib import Path

HERE = Path(__file__).resolve().parent
sys.path.insert(0, str(HERE.parent / "app"))

from models import Models, ModelsUnavailable, NoClassifier  # noqa: E402


class ModelsTest(unittest.TestCase):
    def models(self, idle: float = 0, *args: str) -> Models:
        m = Models(idle, [sys.executable, str(HERE / "fake_worker.py"), *args])
        self.addCleanup(m.stop)
        return m

    def wait_unloaded(self, m: Models):
        deadline = time.monotonic() + 5
        while m.loaded:
            self.assertLess(time.monotonic(), deadline, "never unloaded")
            time.sleep(0.01)

    def test_the_first_call_starts_it_and_the_next_uses_it(self):
        m = self.models()
        self.assertFalse(m.loaded)
        first = m.injection_score("a")
        self.assertTrue(m.loaded)
        self.assertEqual(first, m.injection_score("b"))

    def test_results_keep_offsets_and_every_kind_of_character(self):
        text = "Zeile eins\r\nZeile \u2028 zwei \U0001f600 „Erika“\n"
        self.assertEqual([("PERSON", 0, len(text), 0.9)], self.models().analyze(text))

    def test_it_ends_after_a_quiet_time_and_a_call_starts_it_again(self):
        m = self.models(0.3)
        first = m.injection_score("a")
        self.wait_unloaded(m)
        self.assertNotEqual(first, m.injection_score("b"))
        self.assertTrue(m.loaded)

    def test_a_process_that_dies_in_a_call_is_an_error_and_the_next_call_works(self):
        m = self.models()
        with self.assertRaises(ModelsUnavailable):
            m.analyze("die")
        self.assertFalse(m.loaded)
        self.assertEqual(1, len(m.analyze("a")))

    def test_a_process_that_died_between_calls_is_started_again(self):
        m = self.models()
        m.load()
        m._process.kill()
        m._process.wait()
        with self.assertLogs("chiro-pii", "WARNING"):
            self.assertEqual(1, len(m.analyze("a")))

    def test_a_process_that_does_not_start_is_an_error(self):
        with self.assertRaises(ModelsUnavailable):
            self.models(0, "broken").load()

    def test_a_failed_analysis_is_an_error_that_does_not_quote_the_text(self):
        m = self.models()
        with self.assertRaisesRegex(RuntimeError, "^analyze failed: ValueError$"):
            m.analyze("fail")
        self.assertTrue(m.loaded)

    def test_without_the_classifier_the_analyzer_still_works(self):
        m = self.models(0, "no-classifier")
        self.assertEqual(1, len(m.analyze("a")))
        with self.assertRaises(NoClassifier):
            m.injection_score("a")


if __name__ == "__main__":
    unittest.main()
