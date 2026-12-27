"""The factory run: blueprint, plan, tests, parallel workers, join queue, repair, verdict.

One thread (the caller's) does all planning and joining; agents run in worker threads and report
back through a queue.
"""
from __future__ import annotations

import queue
import shlex
import threading
import uuid
from dataclasses import dataclass, field, replace
from pathlib import Path
from typing import Any

from . import acceptance, architect
from .acceptance import Checker, Verdict, regressions
from .architect import ACCEPTANCE_DIR
from .box import Limits, remove_run_containers
from .budget import Ledger, Reservation
from .images import BOX_IMAGE
from .paths import overlaps, owned, path_error
from .plan import Plan
from .prompts import render
from .state import State, now
from .types import AgentResult, AgentTask, Part, Runner
from .workspace import Workspace, remove_tree, safe_write, scan_tree

MAX_AGENTS = 50
MAX_ATTEMPTS = 3            # builds of one part, the first included
MAX_REPAIR_ROUNDS = 6
MAX_STALE_ROUNDS = 2        # repair rounds without progress before giving up
MAX_INTEGRATIONS = 10
AGENT_MB = 200              # memory one `claude` process needs
CAP_SHARE = 0.8             # an agent's own limit, leaving room in its reservation for the last turn
MIN_AGENT_USD = {"haiku": 0.02, "sonnet": 0.10, "opus": 0.30}

EXISTING = """
# There is an existing tree
/work already holds files (documentation, code, or both). Look at what you need first; change nothing now.
- Parts may own existing files, to modify them. Existing files that no part owns stay as they are.
- `scaffold` is only for new shared files, or shared files that must be rewritten before the parts start.
- One part is right for most changes to existing code.
- Be quick: learn only enough to split the work. The builders study the details themselves.
- A program may wait for input forever: run it as `timeout 3 program ...`.
"""
EXISTING_TESTS = """
# There is an existing tree
/work holds the files the program starts from. Look at what you need before writing the tests.
A program may wait for input forever: run it as `timeout 3 program ...`.
"""
REFERENCE_TESTS = """
# A reference program
`{reference}` in your sandbox behaves exactly as the program must. Do not guess expected values: run it, and
assert exactly what it does. Your suite is run against it, and every case that fails there is thrown out.
"""


class Cancelled(Exception):
    pass


class OutOfBudget(Exception):
    pass


def agent_limit(requested: int) -> int:
    """How many agents this host can hold at once."""
    try:
        with open("/proc/meminfo") as f:
            available = next(int(line.split()[1]) // 1024 for line in f if line.startswith("MemAvailable"))
    except (OSError, StopIteration, ValueError):
        return max(1, min(requested, MAX_AGENTS))
    return max(1, min(requested, MAX_AGENTS, (available - 2048) // AGENT_MB))


@dataclass
class _Work:
    """One part's progress."""
    part: Part
    attempts: int = 0
    cost: float = 0.0
    status: str = "waiting"             # waiting | working | done | failed
    feedback: str = ""
    overlay: str = ""                   # its last commit, to build on after a failed join
    plan_status: str = "TODO"
    requests: list[dict[str, str]] = field(default_factory=list)


class Factory:
    def __init__(self, brief: str, out: Path, budget_usd: float, agents: int, model: str,
                 runner: Runner, plan: Plan, image: str = BOX_IMAGE, run_id: str = "",
                 limits: Limits | None = None, echo: bool = False, base: Path | None = None,
                 deadline_s: float | None = None, reference: str = "", agent_timeout_s: int = 3600):
        """`base`: an existing tree to change; the result is written back into it.
        `reference`: a command in the image that behaves as the program should."""
        self.brief, self.model, self.image = brief.strip(), model, image
        self.base = Path(base).resolve() if base else None
        self.deadline_s, self.reference, self.agent_timeout_s = deadline_s, reference, agent_timeout_s
        self.base_files: dict[str, tuple[str, bytes]] = {}
        self.timed_out = False
        self.out = Path(out).resolve()
        self.runner, self.plan = runner, plan
        self.run_id = run_id or uuid.uuid4().hex[:12]
        self.limits = limits or Limits.for_host()
        self.ledger = Ledger(budget_usd)
        self.requested_agents = agents
        self.cap = agent_limit(agents)
        self.min_usd = next((v for k, v in MIN_AGENT_USD.items() if k in model), 0.30)
        self.hidden = self.out / ".factory"
        self.workspace = Workspace(self.hidden)
        self.slot_dir = self.hidden / "slots"
        self.project_id = ""
        self.state = State(self.out, {
            "runId": self.run_id, "title": "", "brief": self.brief, "phase": "contracts", "model": model,
            "budgetUsd": budget_usd, "spentUsd": 0.0, "agentsMax": self.cap, "agentsPeak": 0,
            "contracts": [], "parts": [], "join": {"ok": True, "conflicts": [], "rejectedEdits": []},
            "tests": {"total": 0, "passed": 0, "cases": []},
            "result": {"runCommand": "", "files": [], "solved": False}}, echo=echo)
        self.cancelled = threading.Event()
        self._events: queue.Queue[tuple[str, Any, AgentResult]] = queue.Queue()
        self._slots = threading.Semaphore(self.cap)
        self._active = 0
        self._lock = threading.Lock()
        self._money = threading.Condition()
        self._threads: list[threading.Thread] = []
        self.blueprint: Any = None
        self.work: dict[str, _Work] = {}
        self.tests: dict[str, str] = {}
        self.overruled: dict[str, str] = {}
        self.verdict = Verdict()
        self.contracts_text = ""
        self._integrations = 0

    # -- agents and money ---------------------------------------------------
    def _check_cancel(self) -> None:
        if self.cancelled.is_set():
            raise Cancelled

    def _reserve(self, want: float) -> Reservation | None:
        """Reserve up to `want`; while other agents hold the rest, wait for them to settle."""
        want = max(want, self.min_usd)
        with self._money:
            while not self.cancelled.is_set():
                # while others hold money, wait for a decent share rather than start an agent on scraps
                others = self.ledger.reserved > 0
                reservation = self.ledger.reserve_up_to(want, max(self.min_usd, 0.6 * want) if others else self.min_usd)
                if reservation or not others:
                    return reservation
                self._money.wait(1.0)
        return None

    def _agent(self, role: str, prompt: str, want: float, workdir: Path | None = None,
               **options: Any) -> AgentResult:
        with self._slots:
            if self.cancelled.is_set():
                return AgentResult(ok=False, error="cancelled")
            reservation = self._reserve(want)
            if reservation is None:
                return AgentResult(ok=False, error="budget exhausted")
            result = AgentResult(ok=False, error="interrupted", cost_usd=reservation.usd)
            with self._lock:
                self._active += 1
                if self._active > self.state.data["agentsPeak"]:
                    self.state.update(agentsPeak=self._active)
            try:
                result = self.runner.run(AgentTask(
                    role=role, prompt=prompt, workdir=workdir or self.hidden, image=self.image, model=self.model,
                    budget_usd=round(reservation.usd * CAP_SHARE, 4), tools=workdir is not None,
                    timeout_s=self.agent_timeout_s, **options))
            finally:
                with self._lock:
                    self._active -= 1
                self.ledger.settle(reservation, result.cost_usd)
                with self._money:
                    self._money.notify_all()
                self.state.update(spentUsd=round(self.ledger.spent, 6))
        if result.error:
            self.state.emit("agent", f"{role}: {result.error[:300]}")
        return result

    def _ask(self, role: str, want: float, view: Path | None = None):
        """An agent that only answers. With `view` it gets a box on that throwaway directory to look around."""
        def ask(prompt: str, schema: dict[str, Any]) -> AgentResult:
            self._check_cancel()
            result = self._agent(role, prompt, want, workdir=view, schema=schema,
                                 system="Look at what you need, then answer with the requested structured output."
                                 if view else "Answer with the requested structured output only.")
            if result.error == "budget exhausted":
                raise OutOfBudget(f"no money left for the {role}")
            return result
        return ask

    def _spawn(self, tag: str, key: Any, function) -> None:
        def body() -> None:
            try:
                result = function()
            except Exception as exc:
                result = AgentResult(ok=False, error=f"{type(exc).__name__}: {exc}")
            self._events.put((tag, key, result))

        thread = threading.Thread(target=body, daemon=True, name=f"ct-{tag}-{key}")
        self._threads.append(thread)
        thread.start()

    def _next_event(self) -> tuple[str, Any, AgentResult]:
        while True:
            self._check_cancel()
            try:
                return self._events.get(timeout=0.2)
            except queue.Empty:
                continue

    # -- the run ------------------------------------------------------------
    def _expire(self) -> None:
        self.timed_out = True
        self.cancelled.set()
        cancel = getattr(self.runner, "cancel", None)
        if cancel:
            cancel()

    def run(self) -> dict[str, Any]:
        timer = threading.Timer(self.deadline_s, self._expire) if self.deadline_s else None
        if timer:
            timer.daemon = True
            timer.start()
        try:
            self._run()
        except (Cancelled, KeyboardInterrupt) as exc:
            why = "out of time" if self.timed_out else "stopped before finishing"
            self.state.emit("failed", why, phase="failed", finishedAt=now())
            if isinstance(exc, KeyboardInterrupt) or not self.timed_out:
                raise
        except Exception as exc:
            self.state.emit("failed", f"{type(exc).__name__}: {exc}", phase="failed", finishedAt=now())
        finally:
            if timer:
                timer.cancel()
            self.stop()
            self._write_back()
        return self.state.snapshot()

    def _write_back(self) -> None:
        """For an existing tree: leave whatever was joined in it, however the run ended."""
        if not self.base or not self.workspace.base:
            return
        private = tuple(c["path"] for c in self.blueprint.contracts) + (ACCEPTANCE_DIR,)
        skipped = self.workspace.write_changes(self.workspace.base, self.workspace.head(), self.base, private)
        if skipped:
            self.state.emit("write", f"could not write back: {', '.join(skipped[:20])}")

    def stop(self) -> None:
        """Stop agents and containers that this run started, and only those."""
        self.cancelled.set()
        cancel = getattr(self.runner, "cancel", None)
        if cancel:
            cancel()
        for thread in self._threads:
            thread.join(timeout=60)
        try:
            remove_run_containers(self.run_id)
        except OSError:
            pass

    def _run(self) -> None:
        if not self.brief:
            raise ValueError("the brief is empty")
        if self.cap < min(self.requested_agents, MAX_AGENTS):
            self.state.emit("limit", f"this host holds {self.cap} agents at once, not {self.requested_agents}")
        self._design()
        self._start_tests()
        self._build()
        self._repair()
        self._finish()

    def _design(self) -> None:
        self.state.emit("contracts", "the architect is writing contracts and the plan", phase="contracts")
        view, extra = None, ""
        if self.base:
            self.base_files = scan_tree(self.base)
            view = self._view("view", [])
            extra = EXISTING
        self.blueprint = architect.design(
            self._ask("architect", 0.35 * self.ledger.limit, view), self.brief, self.image, MAX_AGENTS,
            note=lambda text: self.state.emit("architect", text), extra=extra)
        bp = self.blueprint
        self.workspace.init(bp.contracts + bp.scaffold, self.base_files)
        self.checker = Checker(self.workspace, bp, self.run_id, self.limits, self.slot_dir)
        self.contracts_text = "\n\n".join(f"--- {c['path']} ---\n{c['text']}" for c in bp.contracts)
        self.project_id = self.plan.create_project(f"{bp.title} [{self.run_id}]", self.brief[:2000])
        by_id = {p.id: p for p in bp.parts}
        order = architect.topological({p.id: p.deps for p in bp.parts}) or list(by_id)
        for ident in order:
            part = by_id[ident]
            part.issue_id = self.plan.add_task(
                part.title, part.description, [by_id[d].issue_id for d in part.deps])
            self.work[ident] = _Work(part)
        self.state.emit(
            "plan", f"{len(bp.parts)} part(s): " + ", ".join(by_id), title=bp.title, contracts=bp.contracts,
            result={"runCommand": bp.run_command, "files": [], "solved": False},
            parts=[{"id": p.id, "title": p.title, "issueId": p.issue_id, "status": "TODO", "deps": p.deps,
                    "owns": p.owns, "attempts": 0, "costUsd": 0.0, "agentState": "waiting", "note": ""}
                   for p in bp.parts])

    # -- tests --------------------------------------------------------------
    def _start_tests(self) -> None:
        """The tester works beside the builders; it sees the brief and contracts, never their code."""
        base = self.workspace.head()
        view, extra = None, ""
        if self.base:
            view = self._view("tester-view", self.blueprint.contracts)
            extra = EXISTING_TESTS
        if self.reference:
            extra += REFERENCE_TESTS.format(reference=self.reference)
        ask = self._ask("tester", 0.25 * self.ledger.limit, view)
        checker = self.checker
        if self.reference:
            checker = Checker(self.workspace, replace(self.blueprint, build_command="true", run_command=self.reference),
                              self.run_id, self.limits, self.slot_dir)

        def load(tests: dict[str, str]) -> Verdict:
            return checker.check(base, tests, label="load")

        def write() -> None:
            try:
                self.tests, wrong = acceptance.write_tests(
                    ask, self.brief, self.contracts_text, load,
                    note=lambda text: self.state.emit("tests", text), extra=extra,
                    against_reference=bool(self.reference))
                for name in wrong:
                    self.overruled[name] = "fails against the reference program, so the test is wrong"
            except Exception as exc:
                self.state.emit("tests", f"the tester failed: {exc}")

        self._tester = threading.Thread(target=write, daemon=True, name="ct-tester")
        self._threads.append(self._tester)
        self._tester.start()

    def _await_tests(self) -> None:
        if getattr(self, "_tester", None) is None:
            return
        while self._tester.is_alive():
            self._check_cancel()
            self._tester.join(0.2)
        self._tester = None
        if not self.tests:
            if not self.base:
                raise RuntimeError("there are no acceptance tests, so nothing can be verified")
            self.state.emit("tests", "no acceptance tests; joins are checked by the build alone")
        (self.hidden / "suite").mkdir(exist_ok=True)
        for path, text in self.tests.items():
            (self.hidden / "suite" / path.removeprefix(ACCEPTANCE_DIR)).write_text(text, encoding="utf-8")
        self.verdict = self.checker.check(self.workspace.head(), self.tests, label="baseline")
        self.state.emit("tests", f"{len(self.verdict.cases)} acceptance cases are ready")
        self._publish_tests()

    def _view(self, name: str, extra: list[dict[str, str]]) -> Path:
        """A throwaway copy of the existing tree (plus `extra` files) for an agent that only looks."""
        directory = self.hidden / name
        directory.mkdir(parents=True, exist_ok=True)
        for path, (mode, data) in self.base_files.items():
            safe_write(directory, path, data, mode == "100755")
        for entry in extra:
            safe_write(directory, entry["path"], entry["text"].encode())
        return directory

    def _publish_tests(self) -> None:
        cases = [{**c, "status": "overruled", "detail": self.overruled[c["name"]]} if c["name"] in self.overruled
                 else dict(c, detail=c["detail"][:2000]) for c in self.verdict.cases]
        counted = [c for c in cases if c["status"] != "overruled"]
        self.state.update(tests={"total": len(counted), "passed": sum(c["status"] == "pass" for c in counted),
                                 "cases": cases})

    # -- building -------------------------------------------------------------
    def _build(self) -> None:
        self.state.emit("building", "workers are building", phase="building")
        remaining = max(0.0, self.ledger.limit - self.ledger.spent)
        # the tester may still hold its reservation; keep a third back for fixes
        self.worker_usd = max(self.min_usd, 0.65 * remaining / max(1, len(self.work)))
        running = 0
        while True:
            running += self._claim(self.cap - running)
            if not running:
                if self._claim_blocked():
                    running += 1
                    continue
                break
            tag, ident, result = self._next_event()
            if tag != "worked":
                continue
            running -= 1
            running += self._join(self.work[ident], result)

    def _claim(self, free: int) -> int:
        started = 0
        by_issue = {w.part.issue_id: w for w in self.work.values()}
        while free > started:
            task = self.plan.claim_next(self.project_id, f"{self.run_id}-{started}")
            if task is None:
                break
            work = by_issue.get(task["id"])
            if work is None:
                raise RuntimeError(f"the plan gave out a task this run did not create: {task['id']}")
            if work.status != "waiting":
                break
            self._start_worker(work)
            started += 1
        return started

    def _claim_blocked(self) -> bool:
        """A part whose dependency failed never becomes ready in the plan; build it anyway."""
        for work in self.work.values():
            if work.status == "waiting" and all(self.work[d].status in ("done", "failed") for d in work.part.deps):
                self._set_status(work, "IN_PROGRESS")
                self._start_worker(work)
                return True
        return False

    def _shared_files(self) -> list[str]:
        """The contracts and scaffold: fixed for workers. (Files of an existing tree that no part owns are
        not listed: there can be thousands, and edits to them are dropped at the join anyway.)"""
        owns = [entry for w in self.work.values() for entry in w.part.owns]
        written = self.blueprint.contracts + self.blueprint.scaffold
        return sorted(f["path"] for f in written if not owned(f["path"], owns))

    def _start_worker(self, work: _Work) -> None:
        part, bp = work.part, self.blueprint
        work.status = "working"
        work.plan_status = "IN_PROGRESS"    # claimed
        work.attempts += 1
        directory = self.workspace.worktree(part.id, work.overlay)
        shared = self._shared_files()
        feedback = f"\n# Your earlier attempt\n{work.feedback}" if work.feedback else ""
        prompt = render("worker", brief=self.brief, contracts=self.contracts_text, title=part.title,
                        description=part.description, owns=", ".join(part.owns), build=bp.build_command,
                        run=bp.run_command, feedback=feedback,
                        shared=", ".join(shared[:60]) + (" and more" if len(shared) > 60 else "") or "none")
        want = self.worker_usd if work.attempts == 1 else 0.7 * self.worker_usd
        self.state.part(part.id, status="IN_PROGRESS", attempts=work.attempts, agentState="working")
        self.state.emit("worker", f"{part.id}: started (attempt {work.attempts})")
        def build() -> AgentResult:
            result = self._agent("worker", prompt, want, workdir=directory, readonly=tuple(shared),
                                 system=render("system"))
            self.state.part(part.id, agentState="joining")     # queued for the join
            return result

        self._spawn("worked", part.id, build)

    def _set_status(self, work: _Work, status: str) -> None:
        """Mirror the part's status into the plan and the state."""
        self.plan.set_status(work.part.issue_id, status)
        work.plan_status = status
        self.state.part(work.part.id, status=status)

    # -- the join queue -------------------------------------------------------
    def _commit(self, part: Part) -> tuple[str, bool]:
        """Commit a part's owned edits; record the rest. Returns (commit, whether anything changed)."""
        commit, rejected = self.workspace.commit_owned(part)
        rejected = [p for p in rejected if not p.startswith(ACCEPTANCE_DIR)]
        if rejected:
            join = self.state.snapshot()["join"]
            join["rejectedEdits"] = (join["rejectedEdits"] + [f"{part.id}: {p}" for p in rejected])[:500]
            self.state.emit("rejected", f"{part.id}: dropped edits outside its paths: {', '.join(rejected[:10])}",
                            join=join)
        changed = self.workspace.tree(commit) != self.workspace.tree(f"{commit}^")
        return commit, changed

    def _try_join(self, part: Part) -> tuple[str, Verdict | None, str]:
        """Join onto main and test. Returns (previous head, verdict of the result, conflict text)."""
        head = self.workspace.head()
        joined = self.workspace.join(part)
        if not joined.ok:
            state = self.state.snapshot()["join"]
            state.update(ok=False, conflicts=state["conflicts"] + joined.conflicts)
            self.state.emit("conflict", f"{part.id}: {', '.join(joined.conflicts)}", join=state)
            return head, None, "your files conflicted with: " + ", ".join(joined.conflicts)
        try:
            return head, self.checker.check(joined.commit, self.tests, label="join"), ""
        except Exception:
            self.workspace.reset(head)
            raise

    def _describe(self, broken: list[str], verdict: Verdict) -> str:
        text = []
        for name in broken[:8]:
            if name == "build":
                text.append(f"The build now fails:\n{verdict.build_output[-2500:]}")
                continue
            detail = next((c["detail"] for c in verdict.cases if c["name"] == name), "did not run")
            text.append(f"Acceptance case {name!r} passed before your change and fails now:\n{detail[:1500]}")
        return "\n\n".join(text)

    def _join(self, work: _Work, result: AgentResult) -> int:
        """Handle a finished worker. Returns 1 if the part was started again."""
        part = work.part
        work.cost += result.cost_usd
        work.requests += [r for r in result.change_requests if r.get("kind") == "change"]
        self.state.part(part.id, costUsd=round(work.cost, 6), agentState="joining")
        self._await_tests()
        self.state.emit("join", f"{part.id}: joining", phase="joining")
        commit, changed = self._commit(part)
        can_retry = work.attempts < MAX_ATTEMPTS and self.ledger.available + self.ledger.reserved >= self.min_usd
        failure, broken, verdict, head = "", [], None, ""
        if not changed:
            failure = f"You wrote nothing in your paths. {result.error or ''}"
        else:
            self._set_status(work, "IN_REVIEW")
            head, verdict, failure = self._try_join(part)
            if verdict is not None:
                broken = regressions(self.verdict, verdict, self.overruled)
                failure = self._describe(broken, verdict) if broken else ""
        if failure and can_retry:
            if verdict is not None:
                self.workspace.reset(head)
                work.overlay = commit
            if changed:
                self._set_status(work, "IN_PROGRESS")
            work.feedback = failure[:6000]
            self.state.emit("retry", f"{part.id}: sent back: {failure.splitlines()[0][:200]}", phase="building")
            self._start_worker(work)
            return 1
        if verdict is None or ("build" in broken and self.verdict.passing()):
            if verdict is not None:
                self.workspace.reset(head)
            work.status = "failed"
            self.state.part(part.id, agentState="failed", note=failure[:1000])
            self.state.emit("part", f"{part.id}: failed: {failure.splitlines()[0][:200]}", phase="building")
            return 0
        # joined; anything still broken is left to the repair loop
        self.verdict = verdict
        work.status = "done"
        self._set_status(work, "DONE")
        self.state.part(part.id, agentState="done", note=failure[:1000])
        self._publish_tests()
        tests = self.state.snapshot()["tests"]
        self.state.emit("joined", f"{part.id}: joined; {tests['passed']}/{tests['total']} cases pass",
                        phase="building")
        for request in work.requests:
            self._integrate(part, request)
        work.requests = []
        return 0

    def _integrate(self, asker: Part, request: dict[str, str]) -> None:
        path = request.get("path", "").removeprefix("/work/")
        owns = [e for w in self.work.values() for e in w.part.owns]
        if (path_error(path) or path.endswith("/") or owned(path, owns) or overlaps(path, ACCEPTANCE_DIR)
                or self._integrations >= MAX_INTEGRATIONS):
            self.state.emit("request", f"{asker.id}: change to {path[:100]!r} not taken up")
            return
        self._integrations += 1
        shared = sorted(set(self._shared_files()) | {path})          # what the integrator may change
        pseudo = Part(id="integrator", title="integrator", description="", owns=shared)
        directory = self.workspace.worktree(pseudo.id)
        self.state.emit("request", f"{asker.id}: asks to change {path}: {request.get('reason', '')[:200]}")
        result = self._agent("integrator", render(
            "integrator", brief=self.brief, part=asker.id, path=path, reason=request.get("reason", ""),
            owns=", ".join(shared), build=self.blueprint.build_command), 0.1 * self.ledger.limit,
            workdir=directory, system=render("system"))
        if not result.ok:
            return
        _, changed = self._commit(pseudo)
        if changed:
            self._accept_if_no_regression(pseudo)

    def _accept_if_no_regression(self, part: Part) -> str:
        """Join a fix; undo it if it breaks what passed. Returns why it was undone."""
        head, verdict, conflict = self._try_join(part)
        if verdict is None:
            return conflict
        broken = regressions(self.verdict, verdict, self.overruled)
        if broken:
            self.workspace.reset(head)
            self.state.emit("undone", f"{part.id}: change undone, it broke {', '.join(broken[:5])}")
            return self._describe(broken, verdict)
        self.verdict = verdict
        self._publish_tests()
        return ""

    # -- repair ---------------------------------------------------------------
    def _repair(self) -> None:
        self._await_tests()
        best = len(self.verdict.passing())
        stale = 0
        feedback: dict[str, str] = {}
        for round_no in range(1, MAX_REPAIR_ROUNDS + 1):
            self._check_cancel()
            failing = self.verdict.failing(self.overruled)
            if self.verdict.build_ok and not failing and (self.verdict.complete or not self.tests):
                return
            if self.ledger.available < self.min_usd:
                self.state.emit("repair", "no money left for repairs")
                return
            if not failing:
                failing = [{"name": "build", "detail": self.verdict.build_output[-3000:]}]
            self.state.emit("repair", f"round {round_no}: {len(failing)} failing", phase="repair")
            groups = self._triage(failing)
            disputes: list[dict[str, str]] = []
            whole = groups.pop("*", None)
            if groups:
                disputes += self._repair_parts(groups, feedback)
            if whole:
                still = {c["name"] for c in self.verdict.failing(self.overruled)} | {"build"}
                whole = [c for c in whole if c["name"] in still]
                if whole:
                    disputes += self._repair_whole(whole, feedback)
            self._judge(disputes)
            passing = len(self.verdict.passing() | set(self.overruled))
            stale = 0 if passing > best else stale + 1
            best = max(best, passing)
            if stale >= MAX_STALE_ROUNDS:
                self.state.emit("repair", "no progress in two rounds; stopping")
                return

    def _triage(self, failing: list[dict[str, str]]) -> dict[str, list[dict[str, str]]]:
        parts = list(self.work)
        if len(parts) < 2 or failing[0]["name"] == "build":
            return {"*": failing}
        listing = "\n".join(f"- {w.part.id}: {w.part.title}; files {', '.join(w.part.owns)}"
                            for w in self.work.values())
        cases = "\n\n".join(f"## {c['name']}\n{c['detail'][:700]}" for c in failing[:40])
        schema = {"type": "object", "required": ["assignments"], "properties": {"assignments": {
            "type": "array", "items": {"type": "object", "required": ["case", "part"], "properties": {
                "case": {"type": "string"}, "part": {"type": "string"}}}}}}
        result = self._agent("judge", render("triage", parts=listing, failures=cases), 0.05 * self.ledger.limit,
                             schema=schema, system="Answer with the requested structured output only.")
        assigned = {}
        if isinstance(result.data, dict):
            for item in result.data.get("assignments", []):
                if isinstance(item, dict) and item.get("part") in self.work:
                    assigned[item.get("case")] = item["part"]
        groups: dict[str, list[dict[str, str]]] = {}
        for case in failing:
            groups.setdefault(assigned.get(case["name"], "*"), []).append(case)
        return groups

    def _repair_prompt(self, cases: list[dict[str, str]], owns: list[str], others: str, feedback: str) -> str:
        bp = self.blueprint
        shown = "\n\n".join(f"## {c['name']}\n{c['detail'][:1500]}" for c in cases[:12])
        if len(cases) > 12:
            shown += "\n\nAlso failing: " + "; ".join(c["name"] for c in cases[12:60])
        return render("repair", brief=self.brief, contracts=self.contracts_text, owns=", ".join(owns),
                      others=others, build=bp.build_command, run=bp.run_command,
                      run_quoted=shlex.quote(bp.run_command), failures=shown,
                      feedback=f"\n# The last attempt was undone\n{feedback}" if feedback else "")

    def _start_repair(self, part: Part, cases: list[dict[str, str]], want: float, others: str,
                      feedback: str) -> None:
        directory = self.workspace.worktree(part.id)
        acceptance.add_suite(directory, self.tests)
        theirs = [e for w in self.work.values() for e in w.part.owns] + self._shared_files()
        fixed = {e for e in theirs if not any(overlaps(e, mine) for mine in part.owns)}
        readonly = tuple(sorted(fixed | {"contracts", "tests/acceptance"}))
        prompt = self._repair_prompt(cases, part.owns, others, feedback)
        if part.id in self.work:
            self.state.part(part.id, agentState="working")
        self._spawn("repaired", part.id, lambda: self._agent(
            "worker", prompt, want, workdir=directory, readonly=readonly, system=render("system"),
            can_dispute=True))

    def _finish_repair(self, part: Part, result: AgentResult, feedback: dict[str, str]) -> list[dict[str, str]]:
        if part.id in self.work:
            work = self.work[part.id]
            work.cost += result.cost_usd
            self.state.part(part.id, costUsd=round(work.cost, 6), agentState="joining")
        _, changed = self._commit(part)
        undone = self._accept_if_no_regression(part) if changed else ""
        feedback[part.id] = undone[:4000]
        if part.id in self.work:
            done = self.work[part.id].status == "done"
            self.state.part(part.id, agentState="done" if done else "failed")
        tests = self.state.snapshot()["tests"]
        self.state.emit("repair", f"{part.id}: {tests['passed']}/{tests['total']} cases pass")
        return [r for r in result.change_requests if r.get("kind") == "dispute"]

    def _repair_parts(self, groups: dict[str, list[dict[str, str]]], feedback: dict[str, str]):
        """One agent per part, in parallel; their paths are disjoint, so their fixes join one by one."""
        want = 0.6 * self.ledger.available / len(groups)
        for ident, cases in groups.items():
            self._start_repair(self.work[ident].part, cases, want,
                               "Other parts are being fixed by others.", feedback.get(ident, ""))
        disputes: list[dict[str, str]] = []
        for _ in groups:
            tag, ident, result = self._next_event()
            disputes += self._finish_repair(self.work[ident].part, result, feedback)
        return disputes

    def _repair_whole(self, cases: list[dict[str, str]], feedback: dict[str, str]):
        # everything but the contracts and tests, as top-level entries so the list stays short
        files = set(self.workspace.tree(self.workspace.head())) | {e for w in self.work.values()
                                                                  for e in w.part.owns}
        owns = sorted({f.split("/")[0] + "/" if "/" in f else f for f in files
                       if not f.startswith(("contracts/", ACCEPTANCE_DIR))})
        part = Part(id="repair", title="repair", description="", owns=owns)
        self._start_repair(part, cases, 0.6 * self.ledger.available, "", feedback.get(part.id, ""))
        _, _, result = self._next_event()
        return self._finish_repair(part, result, feedback)

    def _judge(self, disputes: list[dict[str, str]]) -> None:
        seen: set[str] = set()
        for dispute in disputes:
            name = dispute.get("name", "")
            case = next((c for c in self.verdict.failing(self.overruled) if c["name"] == name), None)
            if case is None or name in seen:
                continue
            seen.add(name)
            try:
                wrong, why = acceptance.judge(self._ask("judge", 0.1 * self.ledger.limit), self.brief,
                                              self.contracts_text, self.tests, case, dispute.get("reason", ""))
            except OutOfBudget:
                return
            if wrong:
                self.overruled[name] = why
            self.state.emit("judge", f"{name}: {'test overruled' if wrong else 'test stands'}: {why[:300]}")
            self._publish_tests()

    # -- verdict --------------------------------------------------------------
    def _finish(self) -> None:
        self._await_tests()
        self.verdict = self.checker.check(self.workspace.head(), self.tests, label="final")
        self._publish_tests()
        program = self.out / "program"
        self.workspace.export(self.workspace.head(), program)
        acceptance.add_suite(program, self.tests)
        files = [{"path": p.relative_to(program).as_posix(), "bytes": p.stat().st_size}
                 for p in sorted(program.rglob("*")) if p.is_file()]
        solved = self.verdict.solved(self.overruled)
        if solved:
            # parts that failed to join but were completed by repairs are done now
            for work in self.work.values():
                steps = {"IN_PROGRESS": ("IN_REVIEW", "DONE"), "IN_REVIEW": ("DONE",)}.get(work.plan_status, ())
                for status in steps:
                    self._set_status(work, status)
                if steps:
                    self.state.part(work.part.id, agentState="done")
        for name in ("join", "load", "baseline", "check", "worktrees", "view", "tester-view"):
            remove_tree(self.hidden / name)
        tests = self.state.snapshot()["tests"]
        self.state.emit(
            "done", f"{'solved' if solved else 'not solved'}: {tests['passed']}/{tests['total']} cases pass, "
            f"${self.ledger.spent:.4f} spent", phase="done", finishedAt=now(),
            result={"runCommand": self.blueprint.run_command, "files": files, "solved": solved})
