"""programbench.py and cooperbench.py end to end with stand-in images, agents and harnesses."""
import json
import subprocess
import tarfile
import tempfile
import unittest
import uuid
from pathlib import Path

from cycletime_factory.bench import common, cooperbench, programbench
from cycletime_factory.types import AgentResult
from support import build_image, has_image, heredoc, needs_docker, write_executable

C_SOURCE = '#include <stdio.h>\\nint main(void){puts("hi");return 0;}\\n'


class FakeRunner:
    def __init__(self, work):
        self.work, self.tasks = work, []

    def run(self, task):
        self.tasks.append(task)
        self.work(task.workdir)
        return AgentResult(ok=True, cost_usd=0.5, turns=3)


def drop_images(*tags):
    subprocess.run(["docker", "rmi", "-f", *tags], capture_output=True)


@needs_docker
class ProgramBenchItemTest(unittest.TestCase):
    @classmethod
    def setUpClass(cls):
        # A made-up cleanroom: docs plus a reference that can be run but not read.
        cls.image = build_image(
            f"bench-test-pb:{uuid.uuid4().hex[:8]}",
            "mkdir /workspace && cd /workspace && echo 'prints hi' > README.md && "
            "printf '#include <stdio.h>\\nint main(void){puts(\"hi\");return 0;}\\n' > /tmp/r.c && "
            "gcc -o executable /tmp/r.c && chmod 111 executable && rm /tmp/r.c")
        cls.addClassCleanup(drop_images, cls.image)

    def test_solo_item_gives_a_buildable_submission_without_the_reference(self):
        def agent(work):
            self.assertFalse((work / "executable").exists())
            self.assertTrue((work / ".factory" / "differential.py").is_file())
            (work / "main.c").write_text(C_SOURCE.replace("\\n", "\n", 2))
            write_executable(work / "compile.sh", "#!/bin/sh\nset -e\ngcc -o executable main.c\n")
            (work / "executable").write_bytes(b"\x7fELF left behind")
            (work / "main.o").write_bytes(b"\x7fELF object")

        with tempfile.TemporaryDirectory() as tmp:
            runner = FakeRunner(agent)
            record = programbench.run_item("acme__hello.abc1234", "solo", Path(tmp), model="m", budget_usd=2.0,
                                           runner=runner, image=self.image)
            with tarfile.open(Path(tmp) / "acme__hello.abc1234" / "submission.tar.gz") as tar:
                names = sorted(tar.getnames())
        self.assertEqual(names, ["README.md", "compile.sh", "main.c"])
        self.assertTrue(record["builds"])
        self.assertEqual((record["audit"], record["cost_usd"]), ([], 0.5))
        task = runner.tasks[0]
        self.assertEqual((task.role, task.model, task.budget_usd, task.image), ("solo", "m", 2.0, self.image))

    def test_wrapping_the_reference_and_broken_builds_are_caught(self):
        def factory(job):
            write_executable(job.workdir / "compile.sh", f"#!/bin/sh\nln -s {programbench.REFERENCE} executable\n")
            return AgentResult(ok=False, error="budget spent")

        with tempfile.TemporaryDirectory() as tmp:
            record = programbench.run_item("acme__hello.abc1234", "factory", Path(tmp), model="m", budget_usd=1.0,
                                           factory=factory, image=self.image)
        self.assertFalse(record["builds"])  # a link is not a program the harness can keep
        self.assertIn("compile.sh refers to the reference executable", record["audit"])


class ScoreTest(unittest.TestCase):
    def test_only_a_check_mark_counts_and_missing_results_are_told_apart(self):
        with tempfile.TemporaryDirectory() as tmp:
            run = Path(tmp) / "run"
            for item in ("o__a.1111111", "o__b.2222222", "o__c.3333333"):
                (run / item).mkdir(parents=True)
                (run / item / "submission.tar.gz").write_bytes(b"x")
            harness = Path(tmp) / "programbench"
            write_executable(harness, "#!/bin/sh\n[ $1 = eval ] && exit 0\ncat <<'EOF'\n"
                             "        Evaluation Summary\n Instance      Score  Comment\n"
                             " o__a.1111111     ✅  12 tests\n o__b.2222222    100  ERRORS: WARN: 1\n"
                             " Average          99  2 instances\nEOF\n")
            rows = programbench.score_run(run, ["o__a.1111111", "o__b.2222222", "o__c.3333333", "o__d.4444444"],
                                          harness=str(harness))
        self.assertEqual([r["solved"] for r in rows.values()], [True, False, False, False])
        self.assertTrue(rows["o__c.3333333"]["infra_error"])
        self.assertFalse(rows["o__d.4444444"]["infra_error"])

    def test_image_names(self):
        self.assertEqual(programbench.image_name("abishekvashok__cmatrix.5c082c6"),
                         "programbench/abishekvashok_1776_cmatrix.5c082c6:task_cleanroom_v6")
        self.assertEqual(cooperbench.image_name("go_chi_task", 26), "akhatua/cooperbench-go-chi:task26")
        self.assertEqual(cooperbench.parse_item("go_chi_task/26/f1_f3"), ("go_chi_task", 26, [1, 3]))


@needs_docker
class CooperBenchItemTest(unittest.TestCase):
    @classmethod
    def setUpClass(cls):
        cls.image = build_image(
            f"bench-test-cb:{uuid.uuid4().hex[:8]}",
            "mkdir -p /workspace/repo && cd /workspace/repo && git init -q && echo 'x = 1' > lib.py && "
            "git add -A && git -c user.name=t -c user.email=t@t commit -qm base && echo built > cache.tmp")
        cls.addClassCleanup(drop_images, cls.image, "cycletime-box/" + cls.image)

    def test_one_patch_in_their_log_layout(self):
        seen = {}

        def factory(job):
            seen["brief"] = job.brief
            # In the box image, the installed path is the mounted checkout.
            seen["link"] = common.docker("run", "--rm", "--network", "none", job.image,
                                         "readlink", "/workspace/repo").stdout.strip()
            (job.workdir / "lib.py").write_text("x = 2\n")
            (job.workdir / "new.py").write_text("y = 3\n")
            (job.workdir / "patch.txt").write_text("noise\n")
            return AgentResult(ok=True, cost_usd=0.25)

        with tempfile.TemporaryDirectory() as tmp:
            record = cooperbench.run_item(
                "demo_task/1/f1_f2", "factory", feature_texts={1: "set x to 2", 2: "add y"}, run_name="r",
                logs_dir=Path(tmp) / "logs", work_root=Path(tmp) / "work", model="m", budget_usd=1.0,
                factory=factory, image=self.image)
            log_dir = Path(tmp) / "logs" / "r" / "solo" / "demo_task" / "1" / "f1_f2"
            patch = (log_dir / "solo.patch").read_text()
            saved = json.loads((log_dir / "result.json").read_text())
        self.assertIn("+x = 2", patch)
        self.assertIn("b/new.py", patch)
        self.assertNotIn("patch.txt", patch)
        self.assertNotIn("cache.tmp", patch)  # it was there before the agent started
        self.assertEqual(seen["link"], b"/work")
        self.assertIn("## Feature 1\n\nset x to 2", seen["brief"])
        self.assertEqual((saved["setting"], saved["arm"], record["total_cost"]), ("solo", "factory", 0.25))


if __name__ == "__main__":
    unittest.main()
