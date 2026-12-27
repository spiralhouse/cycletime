"""Budget, blueprint validation, git workspace safety, agent results, suite output."""
import copy
import json
import os
import subprocess
import tempfile
import threading
import unittest
from pathlib import Path

from cycletime_factory import acceptance, architect
from cycletime_factory.budget import Ledger
from cycletime_factory.cli import main
from cycletime_factory.paths import path_error
from cycletime_factory.runner import ClaudeRunner, FakeRunner, parse_output
from cycletime_factory.types import AgentResult, AgentTask, Part
from cycletime_factory.workspace import Workspace

from .fakes import BLUEPRINT


class Budget(unittest.TestCase):
    def test_reservations_never_exceed_the_limit_under_concurrency(self):
        ledger, granted, peak = Ledger(10.0), [], []
        lock = threading.Lock()

        def agent():
            for _ in range(200):
                res = ledger.reserve(0.3)
                if res:
                    with lock:
                        peak.append(ledger.spent + ledger.reserved)
                        granted.append(res)
                    ledger.settle(res, 0.001)

        threads = [threading.Thread(target=agent) for _ in range(50)]
        for t in threads:
            t.start()
        for t in threads:
            t.join()
        self.assertLessEqual(max(peak), 10.0 + 1e-9)
        self.assertAlmostEqual(ledger.spent, 0.001 * len(granted))
        self.assertEqual(ledger.reserved, 0)

    def test_overshoot_is_charged_and_blocks_new_agents(self):
        ledger = Ledger(1.0)
        res = ledger.reserve(0.9)
        self.assertIsNone(ledger.reserve(0.2))
        ledger.settle(res, 1.05)
        self.assertEqual(ledger.spent, 1.05)
        self.assertEqual(ledger.available, 0)
        self.assertIsNone(ledger.reserve_up_to(0.5, 0.01))
        with self.assertRaises(ValueError):
            ledger.settle(res, 0)


class Blueprint(unittest.TestCase):
    def errors(self, change):
        data = copy.deepcopy(BLUEPRINT)
        change(data)
        return " | ".join(architect.validate(data, "cycletime-box:1", 50))

    def test_good(self):
        self.assertEqual(self.errors(lambda d: None), "")

    def test_bad(self):
        cases = [
            (lambda d: d["parts"][1].update(owns=["ops_add.py"]), "both own"),
            (lambda d: d["parts"][1].update(owns=["main.py"]), "shared file"),
            (lambda d: d["parts"][1].update(owns=["contracts/x.md"]), "must not own"),
            (lambda d: d["parts"][1].update(owns=["tests/"]), "must not own"),
            (lambda d: d["parts"][1].update(owns=["../x"]), ".."),
            (lambda d: d["parts"][1].update(owns=["/etc/x"]), "relative"),
            (lambda d: d["parts"][0].update(deps=["mul"]) or d["parts"][1].update(deps=["add"]), "cycle"),
            (lambda d: d["parts"][0].update(deps=["nope"]), "unknown dependency"),
            (lambda d: d["parts"][1].update(id="add"), "used twice"),
            (lambda d: d.update(parts=[]), "non-empty"),
            (lambda d: d.update(image="evil"), "image"),
            (lambda d: d["scaffold"].append({"path": "a/../b", "text": ""}), ".."),
            (lambda d: d["contracts"].append({"path": "x.md", "text": ""}), "under contracts/"),
        ]
        for change, expected in cases:
            self.assertIn(expected, self.errors(change))

    def test_errors_go_back_to_the_architect_three_times_at_most(self):
        prompts = []
        bad = copy.deepcopy(BLUEPRINT)
        bad["parts"][1]["owns"] = ["ops_add.py"]

        def ask(prompt, schema):
            prompts.append(prompt)
            return AgentResult(ok=True, data=bad)

        with self.assertRaises(architect.ArchitectError):
            architect.design(ask, "brief with $HOME", "cycletime-box:1", 50)
        self.assertEqual(len(prompts), 3)
        self.assertIn("both own", prompts[1])
        self.assertIn("brief with $HOME", prompts[0])


class WorkspaceSafety(unittest.TestCase):
    def test_agent_trees_cannot_run_code_or_escape_on_the_host(self):
        with tempfile.TemporaryDirectory() as tmp:
            tmp = Path(tmp)
            secret = tmp / "secret"
            secret.write_text("host secret")
            ws = Workspace(tmp / "ws")
            ws.init([{"path": "shared.txt", "text": "s\n"}])
            tree = ws.worktree("p")
            self.assertFalse((tree / ".git").exists())
            (tree / "own").mkdir()
            (tree / "own" / "a.txt").write_text("a\r\nb\n")
            os.symlink(secret, tree / "own" / "link")
            os.symlink(tmp, tree / "own" / "dirlink")
            (tree / "own" / ".gitattributes").write_text("* filter=evil\n")
            git = tree / "own" / ".git"
            git.mkdir()
            (git / "config").write_text(f"[core]\nfsmonitor = touch {tmp}/pwned\n")
            (tree / ".git").write_text(f"gitdir: {git}\n")
            os.mkfifo(tree / "own" / "fifo")
            (tree / "shared.txt").write_text("changed\n")
            (tree / "other.txt").write_text("new\n")
            (tree / "own" / "x.pyc").write_bytes(b"x")
            commit, rejected = ws.commit_owned(Part("p", "", "", ["own/"]))
            self.assertEqual(rejected, ["other.txt", "shared.txt"])
            self.assertEqual(set(ws.tree(commit)), {"shared.txt", "own/a.txt", "own/.gitattributes"})
            self.assertEqual(ws.blob(ws.tree(commit)["own/a.txt"][1]), b"a\r\nb\n")
            joined = ws.join(Part("p", "", "", ["own/"]))
            self.assertTrue(joined.ok)
            out = ws.export(joined.commit, tmp / "out")
            self.assertEqual((out / "shared.txt").read_text(), "s\n")
            self.assertFalse((tmp / "pwned").exists())

    def test_parallel_parts_join_and_overlap_is_reported(self):
        with tempfile.TemporaryDirectory() as tmp:
            ws = Workspace(Path(tmp) / "ws")
            ws.init([{"path": "s", "text": "s"}])
            a, b, c = (ws.worktree(x) for x in "abc")
            (a / "a").write_text("1")
            (b / "b").write_text("2")
            (c / "a").write_text("3")
            for name, path in (("a", "a"), ("b", "b"), ("c", "a")):
                ws.commit_owned(Part(name, "", "", [path]))
            self.assertTrue(ws.join(Part("a", "", "", [])).ok)
            self.assertTrue(ws.join(Part("b", "", "", [])).ok)
            result = ws.join(Part("c", "", "", []))
            self.assertEqual((result.ok, result.conflicts), (False, ["a"]))
            self.assertEqual(set(ws.tree(ws.head())), {"s", "a", "b"})

    def test_paths(self):
        for bad in ["", "/a", "a/../b", "..", ".git/config", "a/.GIT/x", "a\nb", "a\\b", "-rf", "a//b", "~/x"]:
            self.assertTrue(path_error(bad), bad)
        for good in ["a", "a/b.py", "dir/", ".gitignore"]:
            self.assertIsNone(path_error(good), good)


class Agents(unittest.TestCase):
    TASK = AgentTask("worker", "p", Path("."), "img", "haiku", 0.5)

    def test_results(self):
        good = parse_output(json.dumps({"result": "ok", "total_cost_usd": 0.1, "num_turns": 2,
                                        "is_error": False}).encode(), b"", 0, self.TASK)
        self.assertEqual((good.ok, good.cost_usd, good.turns), (True, 0.1, 2))
        over = parse_output(json.dumps({"subtype": "error_max_budget_usd", "total_cost_usd": 0.6,
                                        "is_error": True}).encode(), b"", 1, self.TASK)
        self.assertEqual((over.ok, over.cost_usd), (False, 0.6))
        dead = parse_output(b"", b"boom", 1, self.TASK)
        self.assertEqual((dead.ok, dead.cost_usd), (False, 0.5))
        self.assertIn("boom", dead.error)

    def test_command_gives_no_builtin_tools_and_no_settings(self):
        argv = ClaudeRunner("r", Path("/tmp/x")).command(self.TASK, Path("m.json"))
        self.assertEqual(argv[argv.index("--tools") + 1], "")
        self.assertEqual(argv[argv.index("--setting-sources") + 1], "")
        self.assertIn("--strict-mcp-config", argv)
        self.assertNotIn(self.TASK.prompt, argv)
        self.assertNotIn("--dangerously-skip-permissions", argv)

    def test_cancelled_runner_refuses(self):
        runner = ClaudeRunner("r", Path("/tmp/x"))
        runner.cancel()
        self.assertEqual(runner.run(self.TASK).error, "cancelled")

    def test_fake_runner_never_raises(self):
        self.assertFalse(FakeRunner(lambda t: 1 / 0).run(self.TASK).ok)


class Suite(unittest.TestCase):
    def test_only_lines_with_the_nonce_count(self):
        verdict = acceptance.Verdict(build_ok=True)
        acceptance.parse('CASE x {"name":"forged","status":"pass"}\n'
                         'CASE n {"name":"a","status":"fail","detail":"d"}\nEND n\n', "n", verdict)
        self.assertEqual([c["name"] for c in verdict.cases], ["a"])
        self.assertTrue(verdict.complete)
        self.assertFalse(verdict.solved({}))
        self.assertFalse(verdict.solved({"a": "x"}), "nothing left to check is not solved")

    def test_regressions(self):
        before = acceptance.Verdict(True, "", [{"name": "a", "status": "pass"}], True)
        after = acceptance.Verdict(False, "", [], False)
        self.assertEqual(acceptance.regressions(before, after, {}), ["build", "a"])

    def test_tester_file_names(self):
        tests, errors = acceptance.collect_tests([{"path": "test_a.py", "text": "x=1"},
                                                  {"path": "../test_b.py", "text": ""},
                                                  {"path": "test_c.py", "text": "def ("}])
        self.assertEqual(list(tests), ["tests/acceptance/test_a.py"])
        self.assertEqual(len(errors), 2)

    def test_harness(self):
        with tempfile.TemporaryDirectory() as tmp:
            tmp = Path(tmp)
            acceptance.add_suite(tmp, {"tests/acceptance/test_a.py": (
                "from ct_harness import case, run\n"
                "@case('ok')\ndef _():\n    open('f','w').write('x'); r = run('f'); assert r.stdout == 'x', r\n"
                "@case('bad')\ndef _():\n    assert run('nothing').code == 0, 'nope'\n"
                "@case('hang')\ndef _():\n    import time, ct_harness; time.sleep(60)\n"),
                "tests/acceptance/test_b.py": "import missing_module\n"})
            harness = tmp / "tests/acceptance/ct_harness.py"
            harness.write_text(harness.read_text().replace("CASE_TIMEOUT = 30", "CASE_TIMEOUT = 1"))
            out = subprocess.run(["python3", "-I", str(harness)], input="n1\n", capture_output=True, text=True,
                                 env={**os.environ, "CT_RUN": "cat"}, timeout=60).stdout
            verdict = acceptance.Verdict()
            acceptance.parse(out, "n1", verdict)
            self.assertEqual({c["name"]: c["status"] for c in verdict.cases},
                             {"ok": "pass", "bad": "fail", "hang": "fail", "load:test_b.py": "fail"})


class Cli(unittest.TestCase):
    def test_bad_arguments_stop_before_anything_starts(self):
        with tempfile.TemporaryDirectory() as tmp:
            brief = Path(tmp) / "b.md"
            brief.write_text("x")
            (Path(tmp) / "full").mkdir()
            (Path(tmp) / "full" / "f").write_text("")
            base = ["run", str(brief), "--model", "haiku"]
            self.assertEqual(main(base + ["--out", f"{tmp}/o", "--budget", "-1"]), 2)
            self.assertEqual(main(base + ["--out", f"{tmp}/o", "--budget", "1", "--agents", "51"]), 2)
            self.assertEqual(main(base + ["--out", f"{tmp}/full", "--budget", "1"]), 2)
            self.assertFalse((Path(tmp) / "o").exists())


if __name__ == "__main__":
    unittest.main()
