# Factory contracts

These are the agreements between the factory's own parts. Change this file first, then the code.

## Shape

`factory/` is a Python 3.12+ package, `cycletime_factory`, standard library only. CycleTime (the Kotlin
server) holds the plan; the package reaches it only through MCP over HTTP. Agents are headless `claude -p`
processes. An agent has **no built-in tools**: it gets one MCP server, `box`, whose tools run inside a Docker
container with no network. So no credential enters the sandbox, and an agent cannot reach the internet or the host.

    brief -> architect -> contracts + scaffold + plan (in CycleTime)
          -> acceptance tests, written by a separate agent from the brief and contracts alone
          -> up to 50 workers, one part each, own branch and worktree
          -> join queue (one at a time, tests after each) -> repair loop -> finished program

## Why joining cannot conflict

1. Every file has exactly one owning part. `owns` is a list of exact paths or `dir/` prefixes; two parts may not overlap.
2. `contracts/`, build files and anything else shared belong to the scaffold, written before any worker starts.
3. After a worker ends, edits outside its `owns` are dropped before the join and recorded as `rejectedEdits`.
   A worker that needs a shared file changed calls `request_change`; the integrator applies such requests one at a time.

## Python interfaces (`types.py` holds the dataclasses)

- `Runner.run(AgentTask) -> AgentResult`. `ClaudeRunner` is real, `FakeRunner` is for tests. Never raises for an agent
  failure: it returns `ok=False` with `error`. `AgentTask.tools=False` means no box and no container (the agent only
  answers); `system` replaces the default system prompt; `can_dispute` adds the `dispute_test` tool.
- `Ledger(limit_usd)`: `reserve(usd) -> Reservation | None`, `settle(reservation, actual_usd)`. Spent + reserved never
  exceeds the limit. Each agent runs with `--max-budget-usd` set to 80% of its reservation: the CLI checks its limit
  between turns, so the last turn can overshoot, and `settle` records the true cost. An agent that is killed or
  returns no cost is charged all it was allowed. No reservation, no agent.
- `Plan`: `create_project`, `add_task(title, description, deps) -> id`, `claim_next(project_id, worker) -> task | None`,
  `set_status(id, status)`, `snapshot(project_id)`. `CycleTimePlan` is real; `MemoryPlan` is for unit tests only and the CLI
  never falls back to it.
- `Workspace`: `init`, `worktree(part)`, `commit_owned(part) -> (sha, rejected_paths)`, `join(part) -> JoinResult`.
  A "worktree" is a plain checkout with no `.git`; the host never runs git inside an agent-written tree.
- `State.emit(kind, text, **changes)`: appends to `events.jsonl` and atomically rewrites `state.json`.

## Acceptance suite

The tester returns `test_*.py` files. They live in `tests/acceptance/` beside `ct_harness.py` (copied from
`harness.py`), use `case`, `run` and `start`, and run `$ROOT`'s program through the blueprint's `runCommand`.
The harness prints `CASE <nonce> {"name","status","detail"}` per case and `END <nonce>`; the nonce arrives on stdin.
Workers do not see the suite; repair agents get it read-only and may call `dispute_test`. A separate judge rules, and
only its `test_wrong` ruling overrules a case. With a reference program (ProgramBench), cases that fail against the
reference are overruled before they are used.

## Existing trees (benchmarks)

`factory.factory(job)` runs the factory on the tree in `job.workdir`: the architect and tester may look at a copy,
parts may own existing files, and what was joined is written back in place (never `contracts/` or
`tests/acceptance/`), also when the run fails or runs out of time.

## MCP tools the factory needs from CycleTime

| Tool | Contract |
| --- | --- |
| `create_issue` | also accepts `estimate`, `status` (BACKLOG or TODO) and `dependencies` (ids); all or nothing |
| `update_issue` | also accepts `status`, `assigneeId`, `addDependencies`, `removeDependencies`; one transaction; an illegal transition or a cycle is an error and changes nothing |
| `list_issues` | also accepts `projectId` and `status` filters |
| `get_next_task` | `projectId` (required), `assigneeId`, `claim` (default false). Returns `{task, remaining, inProgress, blocked}`. A task is ready when it has no children, is BACKLOG or TODO, and every dependency is DONE. Order: most transitive dependents first, then oldest. With `claim`, it is moved to IN_PROGRESS for `assigneeId` atomically: two callers never get the same task. `task` is null when none is ready |
| (status rules) | Only `TODO -> IN_PROGRESS -> IN_REVIEW -> DONE` (and back a step); setting the same status again is an error. A canceled dependency blocks its dependents |
| `execute_workflow_stage` | `workflowId`, `stage`, `issueId`. Moves the issue to that stage if the workflow and the status rules allow it, and returns the true status and the allowed next stages. Otherwise an error. It never claims success for work it did not do |

## `state.json`

    { "runId", "title", "brief", "phase": "contracts|tests|building|joining|repair|done|failed",
      "startedAt", "updatedAt", "finishedAt", "model", "budgetUsd", "spentUsd", "agentsMax", "agentsPeak",
      "contracts": [{"path","text"}],
      "parts": [{"id","title","issueId","status","deps","owns","attempts","costUsd","agentState":"waiting|working|joining|done|failed","note"}],
      "join": {"ok","conflicts","rejectedEdits"},
      "tests": {"total","passed","cases":[{"name","status","detail"}]},
      "result": {"runCommand","files":[{"path","bytes"}],"solved": bool},
      "events": [{"t","kind","text"}] }

Times are ISO-8601 UTC. A case's `status` is `pass`, `fail` or `overruled` (its `detail` then says why);
`tests.total` leaves overruled cases out. `result.solved` is true only when the build succeeded and every acceptance
test that was not overruled passed (and there is at least one) on the joined program in a fresh container.

## Benchmarks (`bench/`)

- `custodian.py` runs as its own process with its own storage root outside this repo. It downloads the data, splits it once
  with a recorded seed, and gives builders only the development set. It refuses to name held-out programs; it prints counts and a
  SHA-256 commitment of the split. Programs named in the benchmark's public docs can only go to development.
- `programbench.py` and `cooperbench.py` turn a benchmark item into a factory run or a solo run, and write the submission format
  each benchmark defines. Factory and solo use the same model, sandbox, tools and dollar budget per item.
- Any run estimated over the written spending limit stops before the first agent starts.
