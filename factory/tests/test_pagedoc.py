import json
import tempfile
import unittest
from pathlib import Path

from cycletime_factory.pagedoc import LIMIT, files_document, run_document


class PageDocumentTest(unittest.TestCase):
    def test_large_run_is_shortened_to_fit(self):
        state = {"contracts": [{"path": f"c{i}", "text": "é" * 60_000} for i in range(9)],
                 "tests": {"total": 1, "passed": 1, "cases": [{"name": "a", "status": "pass", "detail": None}]},
                 "events": [{"text": str(i)} for i in range(100)]}
        doc = run_document(state)
        self.assertLessEqual(len(json.dumps(doc, ensure_ascii=False).encode()), LIMIT)
        self.assertEqual(doc["events"][-1]["text"], "99")
        self.assertEqual(len(state["contracts"][0]["text"]), 60_000)

    def test_files_skip_binaries_and_stop_at_the_limit(self):
        with tempfile.TemporaryDirectory() as d:
            root = Path(d)
            (root / "a.txt").write_text("hello")
            (root / "bin").write_bytes(b"\xff\xfe\x00")
            (root / "big.txt").write_text("x" * (LIMIT + 1))
            self.assertEqual(files_document(root), {"files": [{"path": "a.txt", "text": "hello"}]})


if __name__ == "__main__":
    unittest.main()
