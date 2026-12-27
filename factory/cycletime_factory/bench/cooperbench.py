"""One CooperBench item (a task and a feature pair): a factory or solo run, their log format, scoring.

Both arms hand in one patch for both features and are graded by the same code path (test_solo):
README.md gives the sources and why this is the fair number.
"""
from __future__ import annotations

import json
import subprocess
from datetime import datetime, timezone
from pathlib import Path

from ..types import Runner
from . import common

BRIEF = """\
Implement both features below in the repository in the current directory. Each is graded by its own
hidden tests, and the item counts only if both pass, so make sure neither breaks the other.
Edit the source in place. Do not edit existing tests; test files are dropped from what is graded.
There is no network; dependencies are already installed.

{features}
"""


def parse_item(item: str) -> tuple[str, int, list[int]]:
    """`repo/task_id/f1_f2`."""
    repo, task_id, pair = item.split("/")
    features = [int(p.removeprefix("f")) for p in pair.split("_")]
    if len(features) != 2:
        raise ValueError(f"not a feature pair: {item}")
    return repo, int(task_id), features


def image_name(repo: str, task_id: int) -> str:
    return f"akhatua/cooperbench-{repo.replace('_task', '').replace('_', '-')}:task{task_id}"


def box_image(image: str) -> str:
    """The box mounts the checkout at /work, but installed packages point at /workspace/repo.

    A derived image makes /workspace/repo a link to /work, so tests exercise the edited code.
    """
    tag = "cycletime-box/" + image.split("/")[-1]
    dockerfile = (f"FROM {image}\nUSER 0\n"
                  "RUN mv /workspace/repo /workspace/repo-pristine && ln -s /work /workspace/repo\n")
    common.docker("build", "-q", "-t", tag, "-", input=dockerfile.encode())
    return tag


def _git(image: str, workdir: Path, script: str) -> bytes:
    # In a container: the agent could have planted hooks or config in .git, which must not run here.
    return common.docker(
        "run", "--rm", "--network", "none", "--user", "0", "-v", f"{workdir.resolve()}:/work", "-w", "/work",
        "--entrypoint", "sh", image, "-ec",
        "export GIT_INDEX_FILE=/tmp/idx GIT_CONFIG_COUNT=1 GIT_CONFIG_KEY_0=safe.directory "
        "GIT_CONFIG_VALUE_0='*'\n" + script).stdout


def prepare(image: str, workdir: Path) -> str:
    """Check out the task's repository into workdir. Returns the tree id of its starting state."""
    if workdir.exists() and any(workdir.iterdir()):
        raise ValueError(f"{workdir} is not empty")
    common.extract_from_image(image, "/workspace/repo", workdir)
    return _git(image, workdir, "git read-tree HEAD; git add -A; git write-tree").decode().strip()


def diff(image: str, workdir: Path, base_tree: str) -> str:
    """Everything changed since `prepare`, committed or not, as one patch."""
    raw = _git(image, workdir,
               "git read-tree HEAD; git add -A; "
               f"git diff --cached --binary --no-ext-diff {base_tree} -- . ':!patch.txt' ':!.factory'")
    return raw.decode("utf-8", errors="surrogateescape")


def run_item(item: str, arm: str, *, feature_texts: dict[int, str], run_name: str, logs_dir: Path,
             work_root: Path, model: str, budget_usd: float, runner: Runner | None = None,
             factory: common.FactoryFn | None = None, image: str | None = None, timeout_s: int = 7200) -> dict:
    """Solve one item and write logs/<run>/solo/<repo>/<task>/f<i>_f<j>/{solo.patch,result.json}."""
    repo, task_id, features = parse_item(item)
    image = image or image_name(repo, task_id)
    workdir = work_root / run_name / item.replace("/", "_")
    base_tree = prepare(image, workdir)
    texts = "\n\n---\n\n".join(f"## Feature {f}\n\n{feature_texts[f]}" for f in features)
    job = common.FactoryJob(BRIEF.format(features=texts), workdir, box_image(image), model, budget_usd, timeout_s)
    started = datetime.now(timezone.utc)
    result = common.solve(arm, job, runner=runner, factory=factory)
    patch = diff(image, workdir, base_tree)
    log_dir = logs_dir / run_name / "solo" / repo / str(task_id) / "_".join(f"f{f}" for f in sorted(features))
    log_dir.mkdir(parents=True, exist_ok=True)
    (log_dir / "solo.patch").write_bytes(patch.encode("utf-8", errors="surrogateescape"))
    record = {
        "repo": repo, "task_id": task_id, "features": features, "setting": "solo", "arm": arm,
        "run_name": run_name, "agent_framework": f"cycletime-{arm}", "model": model,
        "started_at": started.isoformat(), "ended_at": datetime.now(timezone.utc).isoformat(),
        "duration_seconds": result.seconds, "total_cost": result.cost_usd, "budget_usd": budget_usd,
        "agent": {"status": "Submitted" if result.ok else "Error", "cost": result.cost_usd,
                  "steps": result.turns, "patch_lines": len(patch.splitlines()), "error": result.error},
    }
    (log_dir / "result.json").write_text(json.dumps(record, indent=2))
    return record


def score_run(run_name: str, logs_dir: Path, dataset_dir: Path, items: list[str], *,
              harness: str = "cooperbench", workers: int = 4) -> dict[str, dict]:
    """`cooperbench eval`, then one row per item. Solved means both features' tests pass.

    An item with no run counts as unsolved; a run the harness could not evaluate is `infra_error`.
    """
    common.trust_ca([image_name(*parse_item(i)[:2]) for i in items],
                    ("PIP_CERT", "SSL_CERT_FILE", "REQUESTS_CA_BUNDLE", "NODE_EXTRA_CA_CERTS"))
    # The harness skips anything with a verdict, so drop the ones that are only an error.
    for verdict in (logs_dir / run_name / "solo").glob("*/*/*/eval.json"):
        if json.loads(verdict.read_text()).get("error"):
            verdict.unlink()
    subprocess.run([harness, "eval", "-n", run_name, "--backend", "docker", "-c", str(workers),
                    "--log-dir", str(logs_dir.resolve()), "--dataset-dir", str(dataset_dir.resolve())], check=True)
    results = {}
    for item in items:
        repo, task_id, features = parse_item(item)
        log_dir = logs_dir / run_name / "solo" / repo / str(task_id) / "_".join(f"f{f}" for f in sorted(features))
        verdict = log_dir / "eval.json"
        if not (log_dir / "result.json").is_file():
            results[item] = {"solved": False, "note": "no submission"}
        elif not verdict.is_file():
            results[item] = {"solved": False, "note": "not evaluated", "infra_error": True}
        else:
            data = json.loads(verdict.read_text())
            # An empty patch is the agent's failure even if the harness calls it an error.
            empty = not (log_dir / "solo.patch").read_bytes().strip()
            error = None if empty else data.get("error")
            results[item] = {"solved": bool(data.get("both_passed")), "note": error or ""}
            if error:
                results[item]["infra_error"] = True
    return results
