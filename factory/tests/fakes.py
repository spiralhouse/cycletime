"""A scripted "team" for end-to-end tests: a two-part calculator."""
import json
from pathlib import Path

from cycletime_factory.types import AgentResult

MAIN = '''import sys

mods = {}
for name in ("add", "mul"):
    try:
        mods[name] = __import__("ops_" + name)
    except ImportError:
        pass
if len(sys.argv) != 4 or sys.argv[1] not in ("add", "mul"):
    print("usage: calc add|mul A B", file=sys.stderr)
    sys.exit(2)
if sys.argv[1] not in mods:
    sys.exit(3)
print(mods[sys.argv[1]].apply(int(sys.argv[2]), int(sys.argv[3])))
'''

BLUEPRINT = {
    "title": "calc", "image": "cycletime-box:1", "buildCommand": "true", "runCommand": 'python3 "$ROOT/main.py"',
    "contracts": [{"path": "contracts/cli.md", "text": "calc add|mul A B prints the result.\n"}],
    "scaffold": [{"path": "main.py", "text": MAIN}],
    "parts": [
        {"id": "add", "title": "Addition", "description": "apply(a, b) adds", "owns": ["ops_add.py"], "deps": []},
        {"id": "mul", "title": "Multiplication", "description": "apply(a, b) multiplies", "owns": ["ops_mul.py"],
         "deps": []},
    ],
}

TESTS = '''from ct_harness import case, run

@case("add")
def _():
    r = run("add", "2", "3")
    assert r.code == 0 and r.stdout == "5\\n", r

@case("mul")
def _():
    r = run("mul", "4", "5")
    assert r.stdout == "20\\n", r

@case("usage")
def _():
    r = run("nope")
    assert r.code == 2, r

@case("invented rule")
def _():
    r = run("add", "1", "1")
    assert r.stdout == "two\\n", r
'''

GOOD_ADD = "def apply(a, b):\n    return a + b\n"
GOOD_MUL = "def apply(a, b):\n    return a * b\n"


class Team:
    def __init__(self):
        self.log = []

    def __call__(self, task):
        prompt = task.prompt
        if task.role == "architect":
            return AgentResult(ok=True, data=BLUEPRINT, cost_usd=0.01)
        if task.role == "tester":
            return AgentResult(ok=True, data={"files": [{"path": "test_calc.py", "text": TESTS}]}, cost_usd=0.01)
        if task.role == "judge" and prompt.startswith("Assign"):
            return AgentResult(ok=True, data={"assignments": [{"case": "mul", "part": "mul"}]}, cost_usd=0.001)
        if task.role == "judge":
            self.log.append("judge")
            return AgentResult(ok=True, data={"ruling": "test_wrong", "reason": "the brief prints numbers"},
                               cost_usd=0.001)
        work = Path(task.workdir)
        if task.role == "integrator":
            self.log.append("integrator")
            (work / "main.py").write_text("# integrated\n" + (work / "main.py").read_text())
            (work / "ops_add.py").write_text("raise SystemExit(9)\n")       # not the integrator's to change
            return AgentResult(ok=True, cost_usd=0.01)
        if prompt.startswith("Fix a program"):
            if "## mul" in prompt:
                self.log.append("repair-mul")
                (work / "ops_mul.py").write_text(GOOD_MUL)
                return AgentResult(ok=True, cost_usd=0.01)
            self.log.append("repair-whole")
            return AgentResult(ok=True, cost_usd=0.01, change_requests=[
                {"kind": "dispute", "name": "invented rule", "reason": "sums are numbers"}])
        if "# Your part: Addition" in prompt:
            self.log.append("add")
            (work / "ops_add.py").write_text(GOOD_ADD)
            (work / "main.py.bak").write_text("not mine")
            return AgentResult(ok=True, cost_usd=0.01, change_requests=[
                {"kind": "change", "path": "main.py", "reason": "needs a note"},
                {"kind": "change", "path": "ops_mul.py", "reason": "another part's file"}])
        if "# Your earlier attempt" not in prompt:
            self.log.append("mul-1")
            # prints when imported: breaks the addition case that passed before
            (work / "ops_mul.py").write_text("print('debug')\n" + GOOD_MUL)
        else:
            self.log.append("mul-2")
            assert "passed before your change" in prompt, prompt
            assert "print('debug')" in (work / "ops_mul.py").read_text()
            (work / "ops_mul.py").write_text("def apply(a, b):\n    return a + b\n")  # wrong, for repair
        return AgentResult(ok=True, cost_usd=0.01)


def state_of(out):
    return json.loads((Path(out) / "state.json").read_text())
