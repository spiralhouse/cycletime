"""The factory as the benchmarks call it: `factory(job: FactoryJob) -> AgentResult`."""
from __future__ import annotations

import time
import uuid
from pathlib import Path

from .bench.common import FactoryJob
from .box import Limits
from .orchestrate import Factory
from .plan import CycleTimePlan, Plan
from .runner import ClaudeRunner
from .server import PrivateServer
from .types import AgentResult, Runner

REFERENCE = "/workspace/executable"     # ProgramBench's cleanroom: runnable, not readable
DEFAULT_AGENTS = 16


def factory(job: FactoryJob, *, agents: int = DEFAULT_AGENTS, runner: Runner | None = None,
            plan: Plan | None = None) -> AgentResult:
    """Run the whole factory on the tree in `job.workdir`, changing it in place, within the job's budget.

    The run's own files (state.json, repository, plan database) go beside the work directory.
    `runner` and `plan` exist for tests; by default the plan is a private CycleTime server.
    """
    started = time.monotonic()
    workdir = Path(job.workdir).resolve()
    out = workdir.parent / f"{workdir.name}.factory-run"
    if out.exists():
        out = out.with_name(f"{out.name}-{uuid.uuid4().hex[:6]}")
    run_id = uuid.uuid4().hex[:12]
    server, run = None, None
    try:
        if plan is None:
            server = PrivateServer(out / ".factory" / "server")
            plan = CycleTimePlan(server.start())
        limits = Limits.for_host()
        runner = runner or ClaudeRunner(run_id, out / ".factory" / "slots", limits)
        run = Factory(job.brief, out, job.budget_usd, agents, job.model, runner, plan, image=job.image,
                      run_id=run_id, limits=limits, base=workdir, deadline_s=job.timeout_s,
                      reference=REFERENCE if REFERENCE in job.brief else "",
                      agent_timeout_s=min(3600, job.timeout_s))
        state = run.run()
    except Exception as exc:  # a benchmark batch must go on; the cost still counts
        return AgentResult(ok=False, error=f"{type(exc).__name__}: {exc}",
                           cost_usd=run.ledger.spent if run else 0.0, seconds=time.monotonic() - started)
    finally:
        if server:
            server.stop()
    tests = state["tests"]
    done = state["phase"] == "done"
    return AgentResult(
        ok=done, cost_usd=run.ledger.spent, seconds=time.monotonic() - started,
        text=f"{len(state['parts'])} part(s); {tests['passed']}/{tests['total']} of its own acceptance cases; "
             f"solved by its own tests: {state['result']['solved']}; run files in {out}",
        data=state, error=None if done else state["events"][-1]["text"])
