"""`factory(job)`: change an existing tree in place, as the benchmarks call it."""
import tempfile
import unittest
from pathlib import Path

from cycletime_factory.bench.common import FactoryJob
from cycletime_factory.factory import factory
from cycletime_factory.images import BOX_IMAGE, image_exists
from cycletime_factory.plan import MemoryPlan
from cycletime_factory.runner import FakeRunner
from cycletime_factory.types import AgentResult

BLUEPRINT = {
    "title": "fix", "image": BOX_IMAGE, "buildCommand": "./compile.sh", "runCommand": 'python3 "$ROOT/app.py"',
    "contracts": [{"path": "contracts/app.md", "text": "app prints 2\n"}],
    "scaffold": [{"path": "compile.sh", "text": "#!/bin/sh\ntrue\n"}],
    "parts": [{"id": "app", "title": "Fix", "description": "print 2", "owns": ["app.py"], "deps": []}],
}
TESTS = 'from ct_harness import case, run\n@case("two")\ndef _():\n    r = run(); assert r.stdout == "2\\n", r\n'


@unittest.skipUnless(image_exists(BOX_IMAGE), "the box image is not built")
class Job(unittest.TestCase):
    def run_job(self, handler, budget=1.0, brief="print 2"):
        tmp = tempfile.TemporaryDirectory()
        self.addCleanup(tmp.cleanup)
        work = Path(tmp.name) / "work"
        (work / ".git").mkdir(parents=True)
        (work / ".git" / "HEAD").write_text("ref: refs/heads/main\n")
        (work / "app.py").write_text("print(1)\n")
        (work / "README.md").write_text("docs\n")
        (work / "old.bin").write_bytes(b"\x00\x01binary")
        runner = FakeRunner(handler)
        result = factory(FactoryJob(brief, work, BOX_IMAGE, "haiku", budget, 600), runner=runner, plan=MemoryPlan())
        return result, work, runner

    def test_existing_tree_is_changed_in_place_without_factory_files(self):
        def handler(task):
            if task.role == "architect":
                assert (task.workdir / "README.md").exists()
                return AgentResult(ok=True, data=BLUEPRINT, cost_usd=0.01)
            if task.role == "tester":
                return AgentResult(ok=True, data={"files": [{"path": "test_a.py", "text": TESTS}]}, cost_usd=0.01)
            assert (task.workdir / "app.py").read_text() == "print(1)\n"
            (task.workdir / "app.py").write_text("print(2)\n")
            return AgentResult(ok=True, cost_usd=0.01)

        result, work, _ = self.run_job(handler)
        self.assertTrue(result.ok, result.error)
        self.assertAlmostEqual(result.cost_usd, 0.03)
        self.assertEqual((work / "app.py").read_text(), "print(2)\n")
        self.assertEqual(sorted(p.name for p in work.iterdir()),
                         [".git", "README.md", "app.py", "compile.sh", "old.bin"])
        self.assertTrue((work / "compile.sh").stat().st_mode & 0o111)
        self.assertEqual((work / "old.bin").read_bytes(), b"\x00\x01binary")

    def test_cases_that_fail_on_the_reference_are_thrown_out(self):
        tests = TESTS + '@case("made up")\ndef _():\n    r = run(); assert r.stdout == "3\\n", r\n'
        blueprint = dict(BLUEPRINT, runCommand='python3 "$ROOT/app.py"')

        def handler(task):
            if task.role == "architect":
                return AgentResult(ok=True, data=blueprint)
            if task.role == "tester":
                return AgentResult(ok=True, data={"files": [{"path": "test_a.py", "text": tests}]})
            (task.workdir / "app.py").write_text("print(2)\n")
            return AgentResult(ok=True)

        import cycletime_factory.factory as module
        old, module.REFERENCE = module.REFERENCE, "echo 2"
        self.addCleanup(setattr, module, "REFERENCE", old)
        result, _, runner = self.run_job(handler, brief="be like echo 2")
        cases = {c["name"]: c["status"] for c in result.data["tests"]["cases"]}
        self.assertEqual(cases, {"two": "pass", "made up": "overruled"})
        self.assertTrue(result.data["result"]["solved"])

    def test_failure_never_raises_and_leaves_the_tree(self):
        result, work, _ = self.run_job(lambda task: AgentResult(ok=False, error="no", cost_usd=0.2))
        self.assertFalse(result.ok)
        self.assertLessEqual(result.cost_usd, 1.0)
        self.assertEqual((work / "app.py").read_text(), "print(1)\n")


if __name__ == "__main__":
    unittest.main()
