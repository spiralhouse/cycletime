"""The acceptance suite: written from brief and contracts alone, run in a fresh container."""
from __future__ import annotations

import json
import secrets
import shlex
from dataclasses import dataclass, field
from pathlib import Path
from typing import Any, Callable

from . import harness
from .architect import ACCEPTANCE_DIR
from .box import Box, Limits, exec_slot
from .paths import path_error
from .prompts import render
from .types import AgentResult, Blueprint
from .workspace import Workspace, safe_write

HARNESS_PATH = ACCEPTANCE_DIR + "ct_harness.py"
MAX_ROUNDS = 2
BUILD_TIMEOUT = 600
SUITE_TIMEOUT = 600

TESTS_SCHEMA: dict[str, Any] = {"type": "object", "required": ["files"], "properties": {"files": {
    "type": "array", "items": {"type": "object", "required": ["path", "text"], "properties": {
        "path": {"type": "string"}, "text": {"type": "string"}}}}}}
JUDGE_SCHEMA: dict[str, Any] = {"type": "object", "required": ["ruling", "reason"], "properties": {
    "ruling": {"type": "string", "enum": ["test_wrong", "code_wrong"]}, "reason": {"type": "string"}}}


@dataclass
class Verdict:
    build_ok: bool = False
    build_output: str = ""
    cases: list[dict[str, str]] = field(default_factory=list)
    complete: bool = False

    def passing(self) -> set[str]:
        return {c["name"] for c in self.cases if c["status"] == "pass"}

    def failing(self, overruled: dict[str, str] | None = None) -> list[dict[str, str]]:
        return [c for c in self.cases if c["status"] == "fail" and c["name"] not in (overruled or {})]

    def solved(self, overruled: dict[str, str]) -> bool:
        counted = [c for c in self.cases if c["name"] not in overruled]
        return self.build_ok and self.complete and bool(counted) and all(c["status"] == "pass" for c in counted)


def regressions(before: Verdict, after: Verdict, overruled: dict[str, str]) -> list[str]:
    """What passed before and does not now."""
    broken = []
    if before.build_ok and not after.build_ok:
        broken.append("build")
    broken += sorted(before.passing() - after.passing() - set(overruled))
    return broken


def collect_tests(files: Any) -> tuple[dict[str, str], list[str]]:
    """The tester's files as {path: text}, and what is wrong with them."""
    result: dict[str, str] = {}
    errors: list[str] = []
    for entry in files if isinstance(files, list) else []:
        name = str(entry.get("path", "")).removeprefix(ACCEPTANCE_DIR)
        if path_error(name) or "/" in name or not (name.startswith("test_") and name.endswith(".py")):
            errors.append(f"file name {name!r} must look like test_something.py")
            continue
        try:
            compile(entry["text"], name, "exec")
        except (SyntaxError, ValueError, RecursionError, MemoryError) as exc:
            errors.append(f"{name}: {exc}")
            continue
        result[ACCEPTANCE_DIR + name] = entry["text"]
    if not result and not errors:
        errors.append("no test files were returned")
    return result, errors


def add_suite(directory: Path, tests: dict[str, str]) -> None:
    safe_write(directory, HARNESS_PATH, Path(harness.__file__).read_bytes())
    for path, text in tests.items():
        safe_write(directory, path, text.encode())


class Checker:
    """Builds a commit and runs the suite on it, each time from a clean checkout in a new container."""

    def __init__(self, workspace: Workspace, blueprint: Blueprint, run_id: str, limits: Limits, slot_dir: Path):
        self.workspace, self.blueprint, self.run_id = workspace, blueprint, run_id
        self.limits, self.slot_dir = limits, slot_dir

    def check(self, commit: str, tests: dict[str, str], label: str = "check") -> Verdict:
        directory = self.workspace.export(commit, self.workspace.root / label)
        add_suite(directory, tests)
        box = Box.start(self.blueprint.image, directory, self.run_id, limits=self.limits)
        try:
            with exec_slot(self.slot_dir, self.limits.exec_slots):
                return self._run(box)
        finally:
            box.stop()

    def _run(self, box: Box) -> Verdict:
        build = box.exec("export ROOT=/work\n" + (self.blueprint.build_command or "true"), BUILD_TIMEOUT)
        verdict = Verdict(build_ok=build.code == 0, build_output=build.output[-4000:])
        nonce = secrets.token_hex(8)
        command = (f"printf '%s\\n' {nonce} | ROOT=/work CT_RUN={shlex.quote(self.blueprint.run_command)} "
                   f"python3 -I {HARNESS_PATH}")
        suite = box.exec(command, SUITE_TIMEOUT, head=4_000_000, tail=200_000)
        parse(suite.output, nonce, verdict)
        return verdict


def parse(output: str, nonce: str, verdict: Verdict) -> None:
    for line in output.splitlines():
        if line == f"END {nonce}":
            verdict.complete = True
        elif line.startswith(f"CASE {nonce} "):
            try:
                case = json.loads(line.split(" ", 2)[2])
                status = "pass" if case["status"] == "pass" else "fail"
                verdict.cases.append({"name": str(case["name"])[:300], "status": status,
                                      "detail": str(case.get("detail", ""))})
            except (ValueError, KeyError, TypeError):
                continue


def write_tests(ask: Callable[[str, dict[str, Any]], AgentResult], brief: str, contracts: str,
                load: Callable[[dict[str, str]], Verdict], note: Callable[[str], None], extra: str = "",
                against_reference: bool = False) -> tuple[dict[str, str], list[str]]:
    """Have the tester write the suite; have it rewritten only if too little of it is usable.

    With `against_reference`, `load` runs the suite on a program known to be right, so every failing
    case is a wrong test. Returns (files, names of cases in them that are wrong).
    """
    errors: list[str] = []
    best: tuple[int, dict[str, str], list[str]] = (0, {}, [])
    for round_no in range(1, MAX_ROUNDS + 1):
        feedback = ""
        if errors:
            feedback = ("\n# Your previous answer was rejected\nFix these and return all files again:\n"
                        + "\n".join(f"- {e}" for e in errors[:10]))
        result = ask(render("tester", brief=brief, contracts=contracts, harness_doc=harness.__doc__.strip(),
                            errors=feedback) + extra, TESTS_SCHEMA)
        if result.data is None:
            errors = [result.error or "no structured answer"]
        else:
            tests, errors = collect_tests(result.data.get("files"))
            if tests:
                loaded = load(tests)
                unloaded = [c for c in loaded.cases if c["name"].startswith("load:")]
                for case in unloaded:       # a file that does not load is left out whole
                    tests.pop(ACCEPTANCE_DIR + case["name"].removeprefix("load:"), None)
                # a case that trips over its own code is broken whatever the program does
                wrong = [c for c in loaded.cases if c not in unloaded and (
                    "\nNameError:" in c["detail"] or (against_reference and c["status"] == "fail"))]
                errors += [f"{c['name']}: {c['detail'][-600:]}" for c in unloaded + wrong]
                good = len(loaded.cases) - len(unloaded) - len(wrong)
                if good > best[0]:
                    best = (good, tests, [c["name"] for c in wrong])
                if not loaded.cases:
                    errors.append("no @case was found")
                # enough to go on with: rewriting a whole suite for a few bad cases is not worth it
                lost_file = len(errors) > len(wrong)
                if good and good >= 0.7 * (len(loaded.cases) - len(unloaded)) and (not lost_file or good >= 15):
                    break
        if errors:
            note(f"acceptance tests round {round_no} had problems: " + "; ".join(errors)[:400])
        else:
            break
    return best[1], best[2]


def judge(ask: Callable[[str, dict[str, Any]], AgentResult], brief: str, contracts: str, tests: dict[str, str],
          case: dict[str, str], reason: str) -> tuple[bool, str]:
    """(is the test wrong, why). A judge that cannot answer leaves the test standing."""
    source = next((text for text in tests.values() if case["name"].split(" #")[0] in text), None)
    source = source if source is not None else "\n\n".join(tests.values())
    result = ask(render("judge", brief=brief, contracts=contracts, source=source[:60_000], name=case["name"],
                        detail=case["detail"], reason=reason), JUDGE_SCHEMA)
    if not isinstance(result.data, dict):
        return False, result.error or "the judge gave no ruling"
    return result.data.get("ruling") == "test_wrong", str(result.data.get("reason", ""))[:1000]
