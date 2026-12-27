"""End to end with a scripted team: real git and real Docker."""
import subprocess
import tempfile
import threading
import time
import unittest
from pathlib import Path

from cycletime_factory.images import BOX_IMAGE, image_exists
from cycletime_factory.orchestrate import Factory
from cycletime_factory.plan import MemoryPlan
from cycletime_factory.runner import FakeRunner
from cycletime_factory.types import AgentResult

from .fakes import BLUEPRINT, Team, state_of

DOCKER = image_exists(BOX_IMAGE)


def containers(run_id):
    return subprocess.run(["docker", "ps", "-aq", "--filter", f"label=cycletime.run={run_id}"],
                          capture_output=True, text=True).stdout.split()


@unittest.skipUnless(DOCKER, "the box image is not built")
class EndToEnd(unittest.TestCase):
    def test_parallel_parts_join_repair_and_judge(self):
        with tempfile.TemporaryDirectory() as tmp:
            team, plan, out = Team(), MemoryPlan(), Path(tmp) / "out"
            runner = FakeRunner(team)
            state = Factory("make calc", out, 5.0, 4, "haiku", runner, plan).run()

            self.assertEqual(state["phase"], "done", state["events"])
            self.assertTrue(state["result"]["solved"], state["events"])
            self.assertEqual({p["status"] for p in state["parts"]}, {"DONE"})
            self.assertEqual([t["status"] for t in plan.snapshot("")], ["DONE", "DONE"])
            self.assertIn("mul-2", team.log)
            self.assertIn("repair-mul", team.log)
            self.assertIn("judge", team.log)
            self.assertEqual(team.log.count("integrator"), 1, "only shared files are taken up")
            self.assertTrue((out / "program" / "main.py").read_text().startswith("# integrated"))
            self.assertIn("return a + b", (out / "program" / "ops_add.py").read_text())
            self.assertIn("add: main.py.bak", state["join"]["rejectedEdits"])
            self.assertEqual((state["tests"]["total"], state["tests"]["passed"]), (3, 3))
            self.assertEqual([c["status"] for c in state["tests"]["cases"]].count("overruled"), 1)
            self.assertFalse((out / "program" / "main.py.bak").exists())
            self.assertTrue((out / "program" / "tests" / "acceptance" / "test_calc.py").exists())
            self.assertAlmostEqual(state["spentUsd"], sum_costs(runner, team), places=6)
            self.assertEqual(state_of(out)["result"], state["result"])
            self.assertEqual(containers(state["runId"]), [])
            # agents that only answer get no box; the tester never sees code
            self.assertTrue(all(not t.tools for t in runner.tasks if t.role in ("architect", "tester", "judge")))

    def test_no_money_for_workers_is_reported_not_solved(self):
        with tempfile.TemporaryDirectory() as tmp:
            def handler(task):
                if task.role == "architect":
                    return AgentResult(ok=True, data=BLUEPRINT, cost_usd=1.0)
                return AgentResult(ok=False, error="x", cost_usd=0.0)
            state = Factory("make calc", Path(tmp) / "o", 1.0, 2, "haiku", FakeRunner(handler), MemoryPlan()).run()
            self.assertEqual(state["phase"], "failed")
            self.assertFalse(state["result"]["solved"])
            self.assertLessEqual(state["spentUsd"], 1.0)

    def test_stop_removes_running_containers(self):
        from cycletime_factory.box import Box
        with tempfile.TemporaryDirectory() as tmp:
            started = threading.Event()
            release = threading.Event()

            def handler(task):
                if task.role == "architect":
                    return AgentResult(ok=True, data=BLUEPRINT)
                if task.role == "worker":
                    Box.start(task.image, task.workdir, factory.run_id)
                    started.set()
                    release.wait(30)
                return AgentResult(ok=False, error="stopped")

            factory = Factory("make calc", Path(tmp) / "o", 1.0, 2, "haiku", FakeRunner(handler), MemoryPlan())
            thread = threading.Thread(target=factory.run)
            errors = []
            threading.excepthook, old = errors.append, threading.excepthook
            try:
                thread.start()
                self.assertTrue(started.wait(30))
                self.assertTrue(containers(factory.run_id))
                factory.cancelled.set()
                release.set()
                thread.join(60)
            finally:
                threading.excepthook = old
            self.assertFalse(thread.is_alive())
            deadline = time.monotonic() + 10
            while containers(factory.run_id) and time.monotonic() < deadline:
                time.sleep(0.2)
            self.assertEqual(containers(factory.run_id), [])
            self.assertEqual(state_of(factory.out)["phase"], "failed")


def sum_costs(runner, team):
    cost = {"architect": 0.01, "tester": 0.01}
    total = 0.0
    for task in runner.tasks:
        total += cost.get(task.role, 0.001 if task.role == "judge" else 0.01)
    return total


if __name__ == "__main__":
    unittest.main()
