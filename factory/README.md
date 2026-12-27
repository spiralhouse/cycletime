# CycleTime factory

A one-page brief in, one tested program out. An architect agent writes exact contracts and splits the work into
parts with separate files; workers build the parts at the same time; a tester who never sees their code writes
black-box tests; parts are joined one at a time, then repaired until the tests pass. CycleTime holds the plan.
How the pieces agree with each other is in [CONTRACTS.md](CONTRACTS.md).

## Run

Needs Python 3.12+, git, a running Docker daemon, a logged-in `claude` command, and Java 21 for CycleTime.

    ./gradlew buildFatJar                      # in the repository root, once
    cd factory
    python3 -m cycletime_factory run brief.md --out /tmp/myrun --budget 2 --agents 12 --model haiku

The box image (`cycletime-box:1`: python, node, go, gcc, make, sqlite) is built on first use, which needs network.

| Option | Meaning |
| --- | --- |
| `--out` | A new or empty directory |
| `--budget` | Hard limit in US dollars |
| `--agents` | Agents at once, 1-50; lowered if the host has too little memory |
| `--model`, `--effort` | Passed to every agent |
| `--image` | Another box image (needs `sh`, `timeout`, `python3`; no network at run time) |
| `--cycletime-url` | Use a running CycleTime server instead of starting a private one |

Exit code: 0 solved, 1 not solved, 2 could not start, 130 stopped. Ctrl-C or SIGTERM removes this run's agents and
containers.

In `--out`: `program/` (the result, with its tests in `program/tests/`), `state.json` and `events.jsonl` (live
progress), `.factory/` (git history of the run, server log).

**Solved** means: the program built and passed every acceptance test in a fresh container. Those tests were written
by a model from the brief; they are evidence, not proof.

## Safety

Agents have no built-in tools. Their only tool is a box: a container per agent with no network, a non-root user, a
read-only root file system, memory, CPU and process limits, and shared files mounted read-only. No credential enters
it. The host never runs git, or any code, inside a tree an agent wrote.

## Limits

- One run per `--out`; a stopped run cannot be resumed.
- The plan and the parts are fixed once the architect has answered.
- Symlinks, files over 5 MB and compiled binaries an agent makes are not kept.
- Programs that need a network or packages not in the image cannot be built.
- No disk quota on the work directory.
- The tester can be wrong; only a dispute gets a test looked at again.
- A program that set out to forge test results from inside the test container could.

## Tests

    python3 -m unittest discover -s tests -t .      # no model calls; needs Docker and the box image

Benchmarks: see [cycletime_factory/bench/README.md](cycletime_factory/bench/README.md).

The benchmarks call `cycletime_factory.factory.factory(job)`: the same run on an existing tree, changed in place.
