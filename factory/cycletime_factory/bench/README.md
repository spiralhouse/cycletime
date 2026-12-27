# Benchmark harness

| File | What it does |
| --- | --- |
| `custodian.py` | Own process and own 0700 root outside the repo: one split, held-out secrecy, one scored run per arm |
| `programbench.py` | Cleanroom inputs, factory or solo run, `submission.tar.gz`, clean-build check, scoring |
| `cooperbench.py` | Feature pair to factory or solo run, one patch, their log layout, scoring |
| `differential.py` | Reference vs candidate over a case corpus, inside the box |
| `estimate.py` | Cost and machine estimate, spending-limit guard, statistics |
| `common.py` | Docker helpers, `FactoryJob`, the two arms |

Tests: `cd factory && python3 -m unittest discover -s tests/bench -t tests/bench` (needs the `python:3.10` image).

## What the core has to supply

- `factory(job: FactoryJob) -> AgentResult`: run the factory on `job.brief` with `job.model`, inside `job.image`,
  spending at most `job.budget_usd`, and leave the finished tree in `job.workdir`. The solo arm calls
  `Runner.run` with the same job.
- ProgramBench: `job.workdir` already holds the docs, the image's `.git` and `.factory/differential.py`.
  Workers need that file too.
- The box should run as a non-root user. In the cleanroom the reference is `--x--x--x root`, so a non-root
  agent can run it but cannot read or copy it. Root can.
- No image here may be given network access.

## Running

    C="python3 -m cycletime_factory.bench.custodian --root /var/lib/bench-custodian"
    $C init programbench            # pip-installs the harness inside the root, splits once
    $C init cooperbench             # `cooperbench prepare`; needs huggingface.co and its CDN hosts
    $C dev programbench             # development items
    # development: programbench.run_item(...), then
    $C score programbench --run-dir RUN
    # final, after committing and tagging:
    $C freeze --repo . --tag v1
    $C claim programbench --arm factory --repo . --inputs IN --sample N
    $C score programbench --arm factory --run-dir RUN
    $C claim programbench --arm solo --repo . --inputs IN2    # same items
    $C score programbench --arm solo --run-dir RUN2
    $C report programbench          # results, names, salt

Wrap paid batches in `estimate.run_batch(..., limit_file=...)`. The file is `{"limit_usd": N}`, written after the
user agrees a limit; without it nothing starts. `spent_usd` must carry what earlier batches used.

`freeze` and `claim` need a clean tree, so `__pycache__` must be in `.gitignore`.

Custodian limits: same machine and same user, so it guards against accidents, not an adversary. `docker images`
shows the names of pulled held-out items, so run the scored runs on a separate machine. The development split
is the only data builders may see. Do not `pip install programbench` outside the root: the wheel carries every task.

## ProgramBench scoring rules (read from source, 1.2.5)

[docs]: https://github.com/facebookresearch/ProgramBench/blob/main/docs/README.md
[main]: https://github.com/facebookresearch/ProgramBench/blob/main/src/programbench/cli/main.py
[eval]: https://github.com/facebookresearch/ProgramBench/blob/main/src/programbench/eval/eval.py
[batch]: https://github.com/facebookresearch/ProgramBench/blob/main/src/programbench/eval/eval_batch.py
[net]: https://github.com/facebookresearch/ProgramBench/blob/main/src/programbench/utils/internet_control.py
[mini]: https://github.com/SWE-agent/mini-swe-agent/blob/main/src/minisweagent/config/benchmarks/programbench.yaml

- Submission: `<run>/<instance>/submission.tar.gz`, the whole codebase, paths relative to `/workspace` ([docs]).
- Images: `programbench/<owner>_1776_<repo>.<sha7>:task_cleanroom_v6` ([docs]).
- Eval compiles in `task_cleanroom_v6` by default ([main]). The guide says it pulls `task_v6`; the code is what runs.
- Build ([eval]): wipe `/workspace`, untar, delete files whose hash equals the gold binary, `rm -f ./executable`,
  seed a git repo, blackhole DNS ([net]), `chmod +x compile.sh && ./compile.sh` (900 s, root, `bash -lc`), move
  `./executable` aside (so a relative symlink breaks).
- Tests: each branch's tar is unpacked over the built image, the executable restored, `eval/run.sh` run, JUnit read.
  Failed tests are retried twice. Expected tests missing from the XML count as not run ([eval]).
- Score per instance: passed / expected active tests, ignored tests and branches removed ([batch], [main]).
  **Solved only when every one passes** (`info` shows a check mark; "100" can be 99.6).
- `info` averages only instances that have an `eval.json`. Our wrapper counts a missing submission as unsolved
  over all items, and marks a submission with no result `infra_error` (score again, do not count).
- Baseline agent's rules, used for both our arms ([mini]): no network, no source look-up, no wrapping the
  reference, no decompiling or tracing it. The leaderboard uses an automated judge for this; `audit()` here is
  only a heuristic.
- The baseline gives each instance 20 CPUs, 60 GB and 6 h, user `agent`, no `SYS_PTRACE` ([mini]).

## CooperBench scoring rules (read from source, main)

[cbeval]: https://github.com/cooperbench/CooperBench/blob/main/src/cooperbench/eval/evaluate.py
[sandbox]: https://github.com/cooperbench/CooperBench/blob/main/src/cooperbench/eval/sandbox.py
[runs]: https://github.com/cooperbench/CooperBench/blob/main/src/cooperbench/eval/runs.py
[solo]: https://github.com/cooperbench/CooperBench/blob/main/src/cooperbench/runner/solo.py
[team]: https://github.com/cooperbench/CooperBench/blob/main/src/cooperbench/runner/team.py
[utils]: https://github.com/cooperbench/CooperBench/blob/main/src/cooperbench/utils.py

- Item: a task and a pair of its features (all pairs; [tasks](https://github.com/cooperbench/CooperBench/blob/main/src/cooperbench/runner/tasks.py)).
  Image `akhatua/cooperbench-<repo>:task<id>` ([utils]), repo at `/workspace/repo`.
- Logs: `logs/<run>/<setting>/<repo>/<task>/f<i>_f<j>/` with `result.json` and `solo.patch` ([solo], [runs]) or
  `agent<i>.patch`, `agent<j>.patch` for coop and team ([team]).
- Test files are stripped from every patch ([sandbox]).
- Solo (`test_solo`): the one patch is applied to a fresh checkout for each feature's tests.
- Coop and team (`test_merged`): the two agents' patches are merged with plain `git merge`. On conflict, only
  agent1's patch is tried against both suites. If the two patches are byte-identical, the merge is skipped and
  that one patch is tested ([sandbox]).
- A feature passes if `runner.sh` exits 0 and at least one test passed. **The pair counts only if both pass.**
- Summary pass rate is passed / (passed + failed): errors are left out ([cbeval]). The runner's console line
  divides by all evaluated instead. We count errors against both arms and report infrastructure ones for rerun.

**Fair score for one joined patch:** write it as `solo.patch` and grade both our arms by `test_solo`. It is the
same test as their team path with two identical patches (which is how to publish it as `team` if wanted), and it
keeps the two arms on one code path. The pair number is solved pairs / all pairs, factory vs solo, same model and
budget, McNemar exact on the discordant pairs. These are our arms, not the paper's solo or team figures: our
agents have no network in the box, and both of ours get the same prompt and limits.

## Verified and assumed

Verified on `programbench/abishekvashok_1776_cmatrix.5c082c6:task_cleanroom_v6` (a publicly named program):
docs in `/workspace` with a one-commit `.git`; `/workspace/executable` execute-only, root-owned; image user root,
user `agent` exists; gcc 11, cmake, rustc 1.92, Go 1.21, Python 3.10, tmux, libtmux, pytest; no node or clang;
some crates and Go modules cached; `-dev` packages for ncurses, ssl, sqlite, curl, readline, zlib; 4.19 GB.
`run_item` with a stand-in agent produced a submission that passed the clean build, and the differential tester
ran 500 cases there in seconds.

Verified against the real packages (programbench 1.2.5, cooperbench 0.0.29):
- Split sources: 200 ProgramBench items, all with `language`; 652 CooperBench pairs in 30 tasks of 12 repositories.
  The harness's own `testorg__` fixture and a partial copy of one CooperBench task are left out.
- CooperBench scoring: gold patches score solved, empty ones unsolved. 20 files of its dataset (images, caches, the
  viewer's parquet) sit on a separate Hugging Face CDN host; scoring needs none of them.
- `programbench eval`/`info` through the wrapper, on the harness's bundled fixture only: right, wrong and unbuildable
  submissions give the results shipped with it.
- The harnesses `pip install` inside the scoring containers. Behind a TLS-inspecting proxy those installs fail
  quietly and correct work scores as wrong: set `BENCH_CA_BUNDLE=<bundle>` when scoring.
- ProgramBench asks for 10 CPUs per container; the wrapper lowers that to what the host has.

Not verified:
- Scoring a real ProgramBench item: every hidden test archive is on Hugging Face's CDN (`us.aws.cdn.hf.co`), which
  was blocked. Until then such a run gives `infra_error`.
- The clean-build check blocks all network; eval only blackholes DNS.

`init` and `status` do not print the split seed: with the public item list it rebuilds the split.

## Sample sizes

`python3 -m cycletime_factory.bench.estimate`. Exact tests, alpha 0.05, power 0.8.

| Show solve rate above 60% (one-sided) | true 65% | 70% | 75% | 80% |
| --- | --- | --- | --- | --- |
| held-out items | 585 | 155 | 65 | 40 |

| Show team > solo at 60% vs 50% (McNemar), by share of pairs only one arm solves | 50% | 30% | 20% | 10% |
| --- | --- | --- | --- | --- |
| pairs | 410 | 250 | 170 | 80 |

50% discordance is what independent arms would give; arms on one model are correlated, so 20-30% is a fair
guess until a development run measures it. CooperBench pairs from one task share code, so real power is lower
than the table says. Its README reports 652 items; half held out leaves about 326. For ProgramBench, `init`
prints the count; if about 100 are held out, showing "above 60%" needs a true rate near 73%. The point estimate
reaching 60% is a weaker claim, and the report gives the Wilson interval either way.

## Cost and machines

Worst case is items x arms x budget per item (every item spends its cap).

| items | $5 | $20 | $50 | $100 |
| --- | --- | --- | --- | --- |
| 50 | 500 | 2,000 | 5,000 | 10,000 |
| 100 | 1,000 | 4,000 | 10,000 | 20,000 |
| 200 | 2,000 | 8,000 | 20,000 | 40,000 |
| 400 | 4,000 | 16,000 | 40,000 | 80,000 |

(both arms, USD)

50 ProgramBench items at once, on assumed per-item figures (8 GB, 4 CPUs, 120 min, 1 GB of unique image): about
200 CPUs, 400 GB RAM, 200 GB disk if base layers are shared (840 GB if they are not), so a few large x86_64 Linux
hosts. Two hundred items on both arms would take about 16 h. A factory running up to 50 agents per item means up
to 2,500 `claude` processes on those hosts and as many parallel model streams: API rate limits and host RAM for
the agents are likely to bind before the containers do. Scoring also needs huggingface.co and Docker Hub
(mind pull limits), at 10 CPUs per container by default.
