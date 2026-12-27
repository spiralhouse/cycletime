"""Keeper of the held-out sets. Always its own process, with its own root outside this repository.

    python3 -m cycletime_factory.bench.custodian --root /var/lib/bench-custodian <command>

    init {programbench,cooperbench}   fetch the data, split once, print counts and the commitment
    status                            counts, commitments, freeze, runs (never a held-out name)
    dev BENCH                         the development items
    inputs BENCH --dest D ITEM...     what an agent may see of development items
    named BENCH NAME --source TEXT    someone saw this name in public: force it into development
    freeze --repo R --tag T           record the frozen version (tag must point at HEAD)
    claim BENCH --arm A --repo R --inputs D [--sample N]   the held-out items, once per arm
    score BENCH --run-dir D [--arm A] run the harness; with --arm, on the held-out claim
    report BENCH                      after freeze: held-out results, names and the salt

What this protects against: accidents. Builders run as the same user on the same machine and could
read the root or edit the log. It is not a defence against an adversary. The hash chain shows edits
in the middle of the log, not a removed tail: keep the latest hash that `status` prints elsewhere.
"""
from __future__ import annotations

import argparse
import contextlib
import fcntl
import hashlib
import json
import os
import random
import re
import secrets
import shutil
import subprocess
import sys
import zipfile
from datetime import datetime, timezone
from itertools import combinations
from pathlib import Path

from . import cooperbench, programbench
from .common import ARMS
from .estimate import paired, wilson

BENCHMARKS = ("programbench", "cooperbench")
PROGRAMBENCH_VERSION = "1.2.5"
COOPERBENCH_VERSION = "0.0.29"
PROGRAMBENCH_FIXTURE = "testorg__"  # the harness's own test item, shipped next to the real ones
REPO = Path(__file__).resolve().parents[3]

# Programs seen by name in public docs or harness source. They can only be development items.
# ProgramBench names are repository names; CooperBench ones are "repo/task_id".
named_in_public_docs: dict[str, dict[str, str]] = {
    "programbench": {
        **{n: "ProgramBench docs/README.md" for n in ("cmatrix", "zip-password-finder", "zoxide", "chroma", "ffmpeg")},
        "entr": "ProgramBench cli/main.py example",
        "skeema": "ProgramBench container.py comment",
        "jq": "ProgramBench eval/eval.py comment",
        "calcurse": "ProgramBench eval/eval.py comment",
        "xz": "ProgramBench eval/eval.py comment",
        **{n: "mini-swe-agent config/benchmarks/programbench.yaml example"
           for n in ("zstd", "nnn", "miniserve", "lua")},
    },
    "cooperbench": {
        "go_chi_task/26": "CooperBench eval/sandbox.py comment",
        "dspy_task/8394": "CooperBench cli.py docstring",
    },
}


class Refused(Exception):
    pass


def _canonical(data) -> bytes:
    return json.dumps(data, sort_keys=True, separators=(",", ":")).encode()


def _commit(salt: str, split: dict) -> str:
    return hashlib.sha256(bytes.fromhex(salt) + _canonical(split)).hexdigest()


def _name_of(benchmark: str, item: str) -> str:
    if benchmark == "programbench":  # owner__repo.sha7
        return item.split("__", 1)[-1].rsplit(".", 1)[0].lower()
    return item.rsplit("/", 1)[0].lower()  # repo/task_id/pair -> repo/task_id


def _group_of(benchmark: str, item: str) -> str:
    """Items that share code are split together: all feature pairs of a CooperBench task."""
    return item if benchmark == "programbench" else item.rsplit("/", 1)[0]


def make_split(benchmark: str, strata: dict[str, str], forced: set[str], seed: int, fraction: float) -> dict:
    """Seeded split, by group, the same share of every stratum held out. Forced names go to dev."""
    groups: dict[str, list[str]] = {}
    for item in sorted(strata):
        groups.setdefault(_group_of(benchmark, item), []).append(item)
    by_stratum: dict[str, list[str]] = {}
    for group, members in groups.items():
        by_stratum.setdefault(strata[members[0]], []).append(group)
    rng = random.Random(seed)
    heldout, carry = [], 0.0
    for stratum in sorted(by_stratum):
        everyone = by_stratum[stratum]
        eligible = [g for g in everyone if _name_of(benchmark, groups[g][0]) not in forced]
        rng.shuffle(eligible)
        # The carry keeps the total at `fraction` when strata are too small to divide evenly.
        want = carry + fraction * len(everyone)
        take = max(0, min(round(want), len(eligible)))
        carry = want - take
        heldout += [item for g in eligible[:take] for item in groups[g]]
    return {"dev": sorted(set(strata) - set(heldout)), "heldout": sorted(heldout)}


class Store:
    def __init__(self, root: Path):
        root = root.resolve()
        if root == REPO or root.is_relative_to(REPO):
            raise Refused("the custodian root must be outside the repository")
        root.mkdir(parents=True, exist_ok=True)
        os.chmod(root, 0o700)
        self.root = root
        self.log_path = root / "log.jsonl"

    @contextlib.contextmanager
    def locked(self):
        with open(self.root / ".lock", "w") as handle:
            fcntl.flock(handle, fcntl.LOCK_EX)
            yield

    def events(self) -> list[dict]:
        if not self.log_path.exists():
            return []
        events, previous = [], "0" * 64
        for number, line in enumerate(self.log_path.read_text().splitlines()):
            event = json.loads(line)
            claimed = event.pop("hash")
            if event["seq"] != number or event["prev"] != previous or claimed != hashlib.sha256(_canonical(event)).hexdigest():
                raise Refused(f"the log was altered at entry {number}; stopping")
            previous = event["hash"] = claimed
            events.append(event)
        return events

    def append(self, event: str, **data) -> None:
        events = self.events()
        entry = {"seq": len(events), "t": datetime.now(timezone.utc).isoformat(timespec="seconds"),
                 "event": event, "data": data, "prev": events[-1]["hash"] if events else "0" * 64}
        entry["hash"] = hashlib.sha256(_canonical(entry)).hexdigest()
        descriptor = os.open(self.log_path, os.O_WRONLY | os.O_APPEND | os.O_CREAT, 0o600)
        with os.fdopen(descriptor, "w") as handle:
            handle.write(json.dumps(entry, sort_keys=True) + "\n")

    def find(self, event: str, **match) -> list[dict]:
        return [e["data"] for e in self.events()
                if e["event"] == event and all(e["data"].get(k) == v for k, v in match.items())]

    def split(self, benchmark: str) -> dict:
        commits = self.find("split", benchmark=benchmark)
        if not commits:
            raise Refused(f"{benchmark} has not been initialised")
        saved = json.loads((self.root / benchmark / "split.json").read_text())
        if _commit(saved["salt"], saved["split"]) != commits[-1]["commitment"]:
            raise Refused("split.json does not match the logged commitment")
        return saved

    def save_split(self, benchmark: str, saved: dict) -> str:
        path = self.root / benchmark / "split.json"
        path.parent.mkdir(parents=True, exist_ok=True)
        path.touch(mode=0o600)
        path.write_text(json.dumps(saved))
        commitment = _commit(saved["salt"], saved["split"])
        self.append("split", benchmark=benchmark, commitment=commitment, seed=saved["seed"],
                    dev=len(saved["split"]["dev"]), heldout=len(saved["split"]["heldout"]))
        return commitment

    def freeze(self) -> dict:
        frozen = self.find("freeze")
        if not frozen:
            raise Refused("there is no freeze record yet")
        return frozen[0]


# Data ----------------------------------------------------------------------------------------

def _venv(store: Store, benchmark: str, requirement: str) -> Path:
    env = store.root / "venv" / benchmark
    if not (env / "bin" / benchmark).exists():
        subprocess.run([sys.executable, "-m", "venv", str(env)], check=True)
        subprocess.run([str(env / "bin" / "pip"), "install", "-q", requirement], check=True, stdout=sys.stderr)
    return env


def _programbench_source(store: Store, version: str) -> tuple[Path, str]:
    """The harness wheel carries the task list; it is installed only inside the 0700 root."""
    env = _venv(store, "programbench", f"programbench=={version}")
    found = list(env.glob("lib/python*/site-packages/programbench/data/tasks"))
    if not found:
        raise Refused("the installed programbench has no data/tasks directory")
    return found[0], str(env / "bin" / "programbench")


def _cooperbench_source(store: Store, version: str) -> tuple[Path, str]:
    env = _venv(store, "cooperbench", f"cooperbench=={version}")
    harness = str(env / "bin" / "cooperbench")
    done = subprocess.run([harness, "prepare"], cwd=store.root, capture_output=True, text=True)
    if done.returncode != 0:  # its output can list files, so only the tail of the error is shown
        raise Refused("cooperbench prepare failed (it needs huggingface.co): " + done.stderr.strip()[-300:])
    return store.root / "dataset", harness


def read_items(benchmark: str, source: Path) -> tuple[dict[str, str], str]:
    """Item ids with the stratum of each, and what they were stratified by."""
    strata: dict[str, str] = {}
    if benchmark == "cooperbench":
        for task in sorted(source.glob("*_task/task*")):
            # The dataset also holds partial copies of tasks; without a test runner nothing can be scored.
            if not (task / "runner.sh").is_file():
                continue
            features = sorted(int(p.name[7:]) for p in task.glob("feature*") if p.is_dir())
            for first, second in combinations(features, 2):
                strata[f"{task.parent.name}/{task.name[4:]}/f{first}_f{second}"] = task.parent.name
        return strata, "repository"
    by = "nothing"
    for task in sorted(source.iterdir()):
        if not (task / "task.yaml").is_file() or task.name.startswith(PROGRAMBENCH_FIXTURE):
            continue
        text = (task / "task.yaml").read_text()
        match = re.search(r"(?m)^(language|lang)\s*:\s*[\"']?([\w+#-]+)", text)
        strata[task.name] = match[2].lower() if match else "unknown"
        by = match[1] if match else by
    return strata, by


# Commands ------------------------------------------------------------------------------------

def cmd_init(store: Store, args) -> dict:
    bench = args.benchmark
    with store.locked():
        if store.find("split", benchmark=bench):
            raise Refused(f"{bench} is already split; a split is made once")
        if args.source:
            source, harness = Path(args.source).resolve(), args.harness or bench
        elif bench == "programbench":
            source, harness = _programbench_source(store, args.version or PROGRAMBENCH_VERSION)
        else:
            source, harness = _cooperbench_source(store, args.version or COOPERBENCH_VERSION)
        strata, by = read_items(bench, source)
        if not strata:
            raise Refused(f"no items found for {bench}")
        forced = set(named_in_public_docs[bench]) | {d["name"] for d in store.find("named", benchmark=bench)}
        seed = secrets.randbits(32) if args.seed is None else args.seed
        split = make_split(bench, strata, forced, seed, args.fraction)
        store.append("init", benchmark=bench, items=len(strata), stratified_by=by, fraction=args.fraction,
                     source="given" if args.source else "downloaded", source_dir=str(source), harness=harness,
                     forced_names=sorted(forced))
        commitment = store.save_split(bench, {"salt": secrets.token_hex(32), "seed": seed, "split": split})
    return {"benchmark": bench, "items": len(strata), "dev": len(split["dev"]), "heldout": len(split["heldout"]),
            "stratified_by": by, "strata": len(set(strata.values())), "commitment": commitment}


def cmd_status(store: Store, args) -> dict:
    out: dict = {"log_entries": len(store.events()), "log_head": (store.events() or [{"hash": None}])[-1]["hash"],
                 "freeze": (store.find("freeze") or [None])[0], "benchmarks": {}}
    for bench in BENCHMARKS:
        if store.find("split", benchmark=bench):
            last = store.find("split", benchmark=bench)[-1]
            out["benchmarks"][bench] = {
                # Not the seed: with the public item list it rebuilds the split. `report` reveals it.
                **{k: last[k] for k in ("dev", "heldout", "commitment")},
                "claims": [c["arm"] for c in store.find("claim", benchmark=bench)],
                "results": {arm: len(store.find("result", benchmark=bench, arm=arm)) for arm in ARMS}}
    return out


def cmd_dev(store: Store, args) -> dict:
    return {"benchmark": args.benchmark, "dev": store.split(args.benchmark)["split"]["dev"]}


def _export(store: Store, bench: str, items: list[str], dest: Path) -> None:
    """Only what an agent is given: feature descriptions. ProgramBench inputs are the public images."""
    dest.mkdir(parents=True, exist_ok=True)
    if bench == "cooperbench":
        source = Path(store.find("init", benchmark=bench)[0]["source_dir"])
        for item in items:
            repo, task_id, features = cooperbench.parse_item(item)
            for feature in features:
                target = dest / repo / f"task{task_id}" / f"feature{feature}"
                target.mkdir(parents=True, exist_ok=True)
                shutil.copy(source / repo / f"task{task_id}" / f"feature{feature}" / "feature.md", target)
    (dest / "items.json").write_text(json.dumps(items))


def cmd_inputs(store: Store, args) -> dict:
    dev = set(store.split(args.benchmark)["split"]["dev"])
    if not set(args.items) <= dev:
        raise Refused("only development items can be asked for by name")
    _export(store, args.benchmark, args.items, Path(args.dest))
    return {"exported": len(args.items)}


def cmd_named(store: Store, args) -> dict:
    """The answer never says whether the name was held out."""
    bench, name = args.benchmark, args.name.lower()
    with store.locked():
        if store.find("freeze"):
            raise Refused("the split cannot change after the freeze")
        store.append("named", benchmark=bench, name=name, source=args.source)
        if store.find("split", benchmark=bench):
            saved = store.split(bench)
            moved = [i for i in saved["split"]["heldout"] if _name_of(bench, i) == name]
            if moved:
                saved["split"]["heldout"] = sorted(set(saved["split"]["heldout"]) - set(moved))
                saved["split"]["dev"] = sorted(set(saved["split"]["dev"]) | set(moved))
                store.save_split(bench, saved)
    return {"recorded": name, "note": "it can only be a development item"}


def _git(repo: Path, *args: str) -> str:
    done = subprocess.run(["git", "-C", str(repo), *args], capture_output=True, text=True)
    if done.returncode != 0:
        raise Refused(f"git {args[0]} failed: {done.stderr.strip()}")
    return done.stdout.strip()


def cmd_freeze(store: Store, args) -> dict:
    repo = Path(args.repo).resolve()
    with store.locked():
        if store.find("freeze"):
            raise Refused("already frozen; there is one freeze")
        commit = _git(repo, "rev-parse", "HEAD")
        if _git(repo, "rev-parse", f"refs/tags/{args.tag}^{{commit}}") != commit:
            raise Refused(f"tag {args.tag} does not point at HEAD")
        if _git(repo, "status", "--porcelain"):
            raise Refused("the working tree has uncommitted changes")
        store.append("freeze", tag=args.tag, commit=commit, repo=str(repo))
    return {"frozen": args.tag, "commit": commit}


def _check_frozen_tree(store: Store, repo: Path) -> None:
    frozen = store.freeze()
    if _git(repo, "rev-parse", "HEAD") != frozen["commit"] or _git(repo, "status", "--porcelain"):
        raise Refused(f"the scored runs use the frozen version: check out {frozen['tag']} with a clean tree")


def cmd_claim(store: Store, args) -> dict:
    bench, arm = args.benchmark, args.arm
    with store.locked():
        _check_frozen_tree(store, Path(args.repo).resolve())
        saved = store.split(bench)
        claims = store.find("claim", benchmark=bench)
        mine = [c for c in claims if c["arm"] == arm]
        sample = claims[0]["sample"] if claims else args.sample
        if claims and args.sample not in (None, sample):
            raise Refused(f"both arms run the same items: the sample is {sample}")
        heldout = saved["split"]["heldout"]
        # A seeded order independent of the split, so a sample is the same for both arms.
        items = sorted(heldout, key=lambda i: hashlib.sha256(f"{saved['salt']}:{i}".encode()).hexdigest())[:sample]
        if mine and not args.resume:
            raise Refused(f"the {arm} run has been claimed; there is one. --resume continues it")
        if args.resume:
            if not mine:
                raise Refused("there is no run to resume")
            done = {r["item"] for r in store.find("result", benchmark=bench, arm=arm)}
            done |= {r["item"] for r in store.find("submitted", benchmark=bench, arm=arm)}
            items = [i for i in items if i not in done]
            store.append("resume", benchmark=bench, arm=arm, remaining=len(items))
        else:
            store.append("claim", benchmark=bench, arm=arm, sample=sample, items=len(items))
    _export(store, bench, items, Path(args.inputs))
    return {"benchmark": bench, "arm": arm, "items": items}


def _harness(store: Store, bench: str, run_dir: Path, items: list[str], run_name: str, workers: int) -> dict:
    init = store.find("init", benchmark=bench)[0]
    if bench == "programbench":
        return programbench.score_run(run_dir, items, harness=init["harness"], workers=workers)
    return cooperbench.score_run(run_name, run_dir, Path(init["source_dir"]), items,
                                 harness=init["harness"], workers=workers)


def _submission(bench: str, run_dir: Path, run_name: str, item: str) -> Path:
    if bench == "programbench":
        return run_dir / item / "submission.tar.gz"
    repo, task_id, features = cooperbench.parse_item(item)
    return run_dir / run_name / "solo" / repo / str(task_id) / "_".join(f"f{f}" for f in sorted(features)) / "solo.patch"


def cmd_score(store: Store, args) -> dict:
    """run_dir: <dir>/<instance>/submission.tar.gz (ProgramBench) or the CooperBench logs dir."""
    bench, run_dir = args.benchmark, Path(args.run_dir).resolve()
    split = store.split(bench)["split"]
    if bench == "cooperbench" and not args.run_name:
        raise Refused("cooperbench needs --run-name")
    if not args.arm:
        items = [i for i in split["dev"] if _submission(bench, run_dir, args.run_name, i).is_file()]
        results = _harness(store, bench, run_dir, items, args.run_name, args.workers) if items else {}
        return {"set": "development", "solved": sum(r["solved"] for r in results.values()), "of": len(results),
                "results": results}

    with store.locked():
        store.freeze()
        claim = store.find("claim", benchmark=bench, arm=args.arm)
        if not claim:
            raise Refused(f"claim the {args.arm} run first")
        # Copies stay in the root: the harness writes hidden test output next to them.
        private = store.root / "scoring" / bench / args.arm
        done = {r["item"] for r in store.find("result", benchmark=bench, arm=args.arm)}
        fingerprints = {r["item"]: r["sha256"] for r in store.find("submitted", benchmark=bench, arm=args.arm)}
        items = []
        for item in split["heldout"]:
            found = _submission(bench, run_dir, args.run_name, item)
            if item in done or not found.is_file():
                continue
            digest = hashlib.sha256(found.read_bytes()).hexdigest()
            if fingerprints.get(item, digest) != digest:
                raise Refused("a submission changed after it was first scored; one run means one submission")
            if item not in fingerprints:
                store.append("submitted", benchmark=bench, arm=args.arm, item=item, sha256=digest)
            target = _submission(bench, private, args.run_name, item)
            target.parent.mkdir(parents=True, exist_ok=True)
            shutil.copy(found, target)
            if bench == "cooperbench":
                shutil.copy(found.with_name("result.json"), target.with_name("result.json"))
            items.append(item)
    results = _harness(store, bench, private, items, args.run_name, args.workers) if items else {}
    with store.locked():
        for item, result in results.items():
            if not result.get("infra_error"):
                store.append("result", benchmark=bench, arm=args.arm, item=item,
                             solved=result["solved"], note=result.get("note", "")[:200])
    return {"set": "held-out", "arm": args.arm, "recorded": sum(not r.get("infra_error") for r in results.values()),
            "to_rescore": sum(bool(r.get("infra_error")) for r in results.values())}


def cmd_report(store: Store, args) -> dict:
    bench = args.benchmark
    frozen = store.freeze()
    saved = store.split(bench)
    claims = store.find("claim", benchmark=bench)
    if {c["arm"] for c in claims} != set(ARMS):
        raise Refused("held-out results are reported once both runs have been claimed")
    split = saved["split"]
    heldout = sorted(split["heldout"], key=lambda i: hashlib.sha256(f"{saved['salt']}:{i}".encode()).hexdigest())
    items = heldout[: claims[0]["sample"]]
    arms, missing = {}, {}
    for arm in ARMS:
        results = {r["item"]: r["solved"] for r in store.find("result", benchmark=bench, arm=arm)}
        missing[arm] = sum(i not in results for i in items)
        arms[arm] = {i: results.get(i, False) for i in items}
    store.append("report", benchmark=bench)
    comparison = paired(arms["factory"], arms["solo"])
    return {"benchmark": bench, "freeze": frozen, "seed": saved["seed"], "salt": saved["salt"],
            "commitment": _commit(saved["salt"], split), "split": split, "items": items,
            "results": arms, "without_result_counted_unsolved": missing,
            "factory_ci95": wilson(comparison["solved_a"], comparison["n"]), "factory_vs_solo": comparison}


def main(argv: list[str] | None = None) -> int:
    parser = argparse.ArgumentParser(prog="custodian", description=__doc__,
                                     formatter_class=argparse.RawDescriptionHelpFormatter)
    parser.add_argument("--root", required=True, type=Path)
    sub = parser.add_subparsers(dest="command", required=True)

    def command(name, function, benchmark=True):
        one = sub.add_parser(name)
        one.set_defaults(function=function)
        if benchmark:
            one.add_argument("benchmark", choices=BENCHMARKS)
        return one

    init = command("init", cmd_init)
    init.add_argument("--source", help="use this data directory instead of downloading (tests, mirrors)")
    init.add_argument("--harness", help="harness executable to go with --source")
    init.add_argument("--version")
    init.add_argument("--seed", type=int)
    init.add_argument("--fraction", type=float, default=0.5, help="share held out")
    command("status", cmd_status, benchmark=False)
    command("dev", cmd_dev)
    inputs = command("inputs", cmd_inputs)
    inputs.add_argument("--dest", required=True)
    inputs.add_argument("items", nargs="+")
    named = command("named", cmd_named)
    named.add_argument("name")
    named.add_argument("--source", required=True)
    freeze = command("freeze", cmd_freeze, benchmark=False)
    freeze.add_argument("--repo", required=True)
    freeze.add_argument("--tag", required=True)
    claim = command("claim", cmd_claim)
    claim.add_argument("--arm", required=True, choices=ARMS)
    claim.add_argument("--repo", required=True)
    claim.add_argument("--inputs", required=True)
    claim.add_argument("--sample", type=int, help="run only the first N held-out items (same for both arms)")
    claim.add_argument("--resume", action="store_true")
    score = command("score", cmd_score)
    score.add_argument("--run-dir", required=True)
    score.add_argument("--run-name")
    score.add_argument("--arm", choices=ARMS)
    score.add_argument("--workers", type=int, default=1)
    command("report", cmd_report)
    args = parser.parse_args(argv)
    try:
        store = Store(args.root)
        # The harnesses download data and hidden tests into this cache; its default is outside the root.
        os.environ["HF_HOME"] = str(store.root / "huggingface")
        print(json.dumps(args.function(store, args), indent=2))
    except Refused as exc:
        print(f"refused: {exc}", file=sys.stderr)
        return 2
    return 0


if __name__ == "__main__":
    sys.exit(main())
