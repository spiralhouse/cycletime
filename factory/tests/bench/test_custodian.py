"""The custodian as a separate process, on made-up data."""
import json
import os
import subprocess
import sys
import tempfile
import unittest
from pathlib import Path

from cycletime_factory.bench import custodian
from support import write_executable

PACKAGE_PARENT = str(custodian.REPO / "factory")

# Stands in for `programbench`: an item is solved if its submission says so.
HARNESS = """#!/usr/bin/env python3
import sys, pathlib
command, run = sys.argv[1], pathlib.Path(sys.argv[2])
if command == "info":
    for sub in sorted(run.glob("*/submission.tar.gz")):
        print(" ", sub.parent.name, " ", "✅" if sub.read_bytes() == b"good" else "40", " 3 tests")
"""


class CustodianTest(unittest.TestCase):
    def setUp(self):
        self.tmp = Path(tempfile.mkdtemp())
        self.addCleanup(subprocess.run, ["rm", "-rf", str(self.tmp)])
        self.root = self.tmp / "root"
        data = self.tmp / "data"
        self.items = [f"org__tool{i}.{i:07d}" for i in range(20)] + ["x__cmatrix.5c082c6", "y__jq.1234567"]
        for index, item in enumerate(self.items):
            (data / item).mkdir(parents=True)
            (data / item / "task.yaml").write_text(f"language: {'rust' if index % 2 else 'c'}\n")
        (data / "testorg__fixture.abc1234").mkdir()  # the harness's own test item: never counted
        (data / "testorg__fixture.abc1234" / "task.yaml").write_text("language: bash\n")
        self.harness = self.tmp / "programbench"
        write_executable(self.harness, HARNESS)
        self.data = data

    def run_custodian(self, *args, ok=True):
        done = subprocess.run(
            [sys.executable, "-m", "cycletime_factory.bench.custodian", "--root", str(self.root), *args],
            cwd=PACKAGE_PARENT, capture_output=True, text=True)
        if ok:
            self.assertEqual(done.returncode, 0, done.stderr)
            return json.loads(done.stdout)
        self.assertEqual(done.returncode, 2, done.stdout + done.stderr)
        return done.stderr

    def init(self):
        return self.run_custodian("init", "programbench", "--source", str(self.data), "--harness", str(self.harness),
                                  "--seed", "7")

    def frozen_repo(self):
        repo = self.tmp / "repo"
        repo.mkdir()
        env = {**os.environ, "GIT_AUTHOR_NAME": "t", "GIT_AUTHOR_EMAIL": "t@t", "GIT_COMMITTER_NAME": "t",
               "GIT_COMMITTER_EMAIL": "t@t"}
        for args in (["init", "-q"], ["commit", "-q", "--allow-empty", "-m", "v1"], ["tag", "-a", "v1", "-m", "v1"]):
            subprocess.run(["git", "-C", str(repo), *args], check=True, env=env)
        return str(repo)

    def submit(self, run_dir, item, content):
        (run_dir / item).mkdir(parents=True, exist_ok=True)
        (run_dir / item / "submission.tar.gz").write_bytes(content)

    def test_split_is_made_once_and_keeps_names_back(self):
        summary = self.init()
        self.assertEqual((summary["items"], summary["heldout"], summary["stratified_by"]), (22, 11, "language"))
        self.assertNotIn("seed", json.dumps(summary) + json.dumps(self.run_custodian("status")))
        self.assertEqual(self.root.stat().st_mode & 0o777, 0o700)
        self.assertEqual((self.root / "log.jsonl").stat().st_mode & 0o777, 0o600)
        dev = set(self.run_custodian("dev", "programbench")["dev"])
        self.assertLessEqual({"x__cmatrix.5c082c6", "y__jq.1234567"}, dev)  # publicly named
        heldout = set(self.items) - dev
        shown = json.dumps([summary, self.run_custodian("status")]) + (self.root / "log.jsonl").read_text()
        self.assertFalse([name for name in heldout if name in shown])
        self.assertIn("once", self.run_custodian("init", "programbench", "--source", str(self.data), ok=False))
        item = sorted(heldout)[0]
        self.assertIn("development", self.run_custodian("inputs", "programbench", "--dest",
                                                        str(self.tmp / "in"), item, ok=False))
        self.assertIn("freeze", self.run_custodian("report", "programbench", ok=False))
        self.assertIn("freeze", self.run_custodian(
            "claim", "programbench", "--arm", "factory", "--repo", str(self.tmp), "--inputs",
            str(self.tmp / "in"), ok=False))

        # A name seen later moves to development without saying whether it was held out.
        name = custodian._name_of("programbench", item)
        answer = self.run_custodian("named", "programbench", name, "--source", "a blog")
        self.assertEqual(set(answer), {"recorded", "note"})
        self.assertIn(item, self.run_custodian("dev", "programbench")["dev"])

    def test_one_scored_run_per_arm_then_the_report(self):
        self.init()
        repo = self.frozen_repo()
        self.assertEqual(self.run_custodian("freeze", "--repo", repo, "--tag", "v1")["frozen"], "v1")
        self.assertIn("one freeze", self.run_custodian("freeze", "--repo", repo, "--tag", "v1", ok=False))
        claim = lambda arm, *more, ok=True: self.run_custodian(
            "claim", "programbench", "--arm", arm, "--repo", repo, "--inputs", str(self.tmp / arm), *more, ok=ok)
        score = lambda arm, ok=True: self.run_custodian(
            "score", "programbench", "--arm", arm, "--run-dir", str(self.tmp / f"run-{arm}"), ok=ok)
        items = claim("factory", "--sample", "6")["items"]
        self.assertEqual(len(items), 6)
        self.assertIn("claimed", claim("factory", ok=False))
        self.assertIn("sample is 6", claim("solo", "--sample", "8", ok=False))
        self.assertIn("claimed", self.run_custodian("report", "programbench", ok=False))
        self.assertEqual(claim("solo")["items"], items)

        for item in items[:5]:
            self.submit(self.tmp / "run-factory", item, b"good")
        for item in items:
            self.submit(self.tmp / "run-solo", item, b"good" if item in items[:2] else b"bad")
        self.assertEqual(score("factory")["recorded"], 5)
        self.assertEqual(claim("factory", "--resume")["items"], items[5:])
        self.assertEqual(score("solo")["recorded"], 6)
        self.submit(self.tmp / "run-solo", items[3], b"good")  # a second try must not count
        self.assertEqual(score("solo")["recorded"], 0)

        report = self.run_custodian("report", "programbench")
        self.assertEqual((report["factory_vs_solo"]["solved_a"], report["factory_vs_solo"]["solved_b"]), (5, 2))
        self.assertEqual(report["without_result_counted_unsolved"], {"factory": 1, "solo": 0})
        self.assertEqual(custodian._commit(report["salt"], report["split"]), report["commitment"])
        self.assertEqual(report["commitment"],
                         self.run_custodian("status")["benchmarks"]["programbench"]["commitment"])

    def test_tampering_stops_it(self):
        self.init()
        log = self.root / "log.jsonl"
        log.write_text(log.read_text().replace('"stratified_by": "language"', '"stratified_by": "nothing"'))
        self.assertIn("altered", self.run_custodian("status", ok=False))

    def test_cooperbench_tasks_are_never_divided_and_gold_patches_stay(self):
        data = self.tmp / "cb"
        for repo in ("a_task", "go_chi_task"):
            for task in (26, 27, 28, 29):
                for feature in (1, 2, 3):
                    folder = data / repo / f"task{task}" / f"feature{feature}"
                    folder.mkdir(parents=True)
                    (folder / "feature.md").write_text("spec")
                    (folder / "feature.patch").write_text("gold")
                (data / repo / f"task{task}" / "runner.sh").write_text("")
        for feature in (1, 2):  # partial copies, as in the real dataset: no items
            (data / "a" / "task26" / f"feature{feature}").mkdir(parents=True)
            (data / "b_task" / "task1" / f"feature{feature}").mkdir(parents=True)
        strata, by = custodian.read_items("cooperbench", data)
        split = custodian.make_split("cooperbench", strata, {"go_chi_task/26"}, 1, 0.5)
        tasks = lambda items: {i.rsplit("/", 1)[0] for i in items}
        self.assertFalse(tasks(split["dev"]) & tasks(split["heldout"]))
        self.assertNotIn("go_chi_task/26", tasks(split["heldout"]))
        self.assertEqual((len(strata), len(split["heldout"]), by), (24, 12, "repository"))

        self.run_custodian("init", "cooperbench", "--source", str(data), "--harness", "unused", "--seed", "1")
        item = self.run_custodian("dev", "cooperbench")["dev"][0]
        self.run_custodian("inputs", "cooperbench", "--dest", str(self.tmp / "in"), item)
        self.assertEqual({p.name for p in (self.tmp / "in").rglob("*") if p.is_file()}, {"feature.md", "items.json"})

    def test_root_inside_the_repository_is_refused(self):
        with self.assertRaises(custodian.Refused):
            custodian.Store(custodian.REPO / "factory" / "cycletime_factory" / "secret")


if __name__ == "__main__":
    unittest.main()
