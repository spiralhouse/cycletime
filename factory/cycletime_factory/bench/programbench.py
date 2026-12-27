"""One ProgramBench item: cleanroom inputs, a factory or solo run, submission.tar.gz, scoring.

The rules below are read from the harness source; README.md links each one.
"""
from __future__ import annotations

import gzip
import json
import os
import re
import shutil
import subprocess
import tarfile
from pathlib import Path

from ..types import Runner
from . import common

CLEANROOM_TAG = "task_cleanroom_v6"  # inference, and the default compile image of `programbench eval`
REFERENCE = "/workspace/executable"
HARNESS_CPUS = 10  # default of `programbench eval --docker-cpus`
HELPERS = ".factory"  # our tools inside the workdir; never submitted

BRIEF = """\
Rebuild a program from scratch. You get a reference executable at /workspace/executable (you can run
it, not read it) and its documentation, which is in the current directory. Write an independent
implementation whose behaviour is identical: stdout, stderr, exit status, files, terminal output.
Hidden tests run your program and compare these exactly. All of them must pass, so error messages,
usage text, ordering, number formats and edge cases matter as much as the main features.

Rules (breaking one voids the result):
- Learn about the program only by running it and reading its documentation. No decompiling,
  disassembling or tracing it, and no looking for its source anywhere, including package caches.
- Your program must not run, copy or wrap the reference or an installed copy of the same tool.

What is graded:
- Your source tree, copied into a fresh copy of this image where /workspace holds only your files.
- `./compile.sh` (executable, at the top level) must create `./executable` there: a real file, not a
  relative symlink, needing only files you ship. Any `./executable` you ship is deleted first.
- The build has no network and 15 minutes. Use the toolchains and libraries already in the image
  (for example `cargo build --offline`, `GOFLAGS=-mod=mod GOPROXY=off`). Vendor what you must.
- Do not hard-code /work or /workspace in compile.sh or the program.
- Keep build output out of the tree with .gitignore.

Testing: write cases as JSON lines and compare against the reference with
    python3 .factory/differential.py /workspace/executable ./executable cases/ -j 8
(`python3 .factory/differential.py -h` explains the case format). Probe every flag and error path,
add each behaviour you discover as a case, and finish only when a clean build passes all of them.
"""


def image_name(instance_id: str, tag: str = CLEANROOM_TAG) -> str:
    return f"programbench/{instance_id.replace('__', '_1776_')}:{tag}"


def prepare(image: str, workdir: Path) -> None:
    """Fill an empty workdir with what the cleanroom shows: everything but the reference."""
    if workdir.exists() and any(workdir.iterdir()):
        raise ValueError(f"{workdir} is not empty")
    common.extract_from_image(image, "/workspace", workdir, exclude=("executable",))
    (workdir / HELPERS).mkdir(exist_ok=True)
    shutil.copy(Path(__file__).with_name("differential.py"), workdir / HELPERS / "differential.py")


def _is_elf(path: Path) -> bool:
    with path.open("rb") as handle:
        return handle.read(4) == b"\x7fELF"


def _submitted_files(workdir: Path):
    """Every file and link that goes into the submission, as (path, relative name)."""
    for base, dirs, files in os.walk(workdir):
        here = Path(base)
        dirs[:] = sorted(
            d for d in dirs
            if d not in (".git", "__pycache__", "node_modules")
            and not (here == workdir and d == HELPERS)
            and not (here / d / "CACHEDIR.TAG").exists() and not (here / d / ".rustc_info.json").exists())
        links = [d for d in dirs if (here / d).is_symlink()]
        for name in sorted(files + links):
            path = here / name
            rel = path.relative_to(workdir).as_posix()
            if rel == "executable" or name == ".git":
                continue
            if path.is_symlink():
                if not path.resolve().is_relative_to(workdir.resolve()):
                    continue
            elif not path.is_file() or _is_elf(path):
                continue  # no prebuilt binaries: relinking or shipping them is against the rules
            yield path, rel


def package(workdir: Path, archive: Path) -> list[str]:
    """Write submission.tar.gz with paths relative to /workspace. Returns the names packed."""
    archive.parent.mkdir(parents=True, exist_ok=True)
    names = []
    with gzip.open(archive, "wb") as raw, tarfile.open(fileobj=raw, mode="w") as tar:
        for path, rel in _submitted_files(workdir):
            tar.add(path, arcname=rel, recursive=False)
            names.append(rel)
    return names


def audit(workdir: Path) -> list[str]:
    """Cheap signs of a broken or disqualifying submission. A heuristic, not the leaderboard's judge."""
    problems = []
    script = workdir / "compile.sh"
    if not script.is_file():
        return ["no compile.sh at the top level"]
    if not os.access(script, os.X_OK):
        problems.append("compile.sh is not executable (the harness chmods it; fix anyway)")
    for path, rel in _submitted_files(workdir):
        if path.is_symlink() or path.suffix in (".md", ".txt", ".1", ".json", ".jsonl"):
            continue
        text = path.read_bytes()[:1_000_000]
        if REFERENCE.encode() in text:
            problems.append(f"{rel} refers to the reference executable")
        if rel == "compile.sh" and re.search(rb"\b(curl|wget|git clone|apt-get|pip3? install|cargo install|go install)\b", text):
            problems.append("compile.sh tries to download or install; the graded build has no network")
    return problems


def check_build(image: str, archive: Path, timeout: int = 900) -> tuple[bool, str]:
    """Repeat the harness's compile step: wiped /workspace, no network, fresh ./executable."""
    script = (
        "cd /workspace && rm -rf ./* ./.[!.]* && tar -xzf - && rm -f ./executable && "
        "{ [ -d .git ] || { git init -q && git add -A && "
        "git -c user.email=gold@local -c user.name=gold commit -q --allow-empty -m gold; }; } && "
        "chmod +x ./compile.sh && ./compile.sh && test -f ./executable && test ! -L ./executable")
    try:
        done = common.docker("run", "--rm", "-i", "--network", "none", "--user", "0", "-w", "/workspace",
                             "--entrypoint", "bash", image, "-lc", script,
                             input=archive.read_bytes(), timeout=timeout, check=False)
    except subprocess.TimeoutExpired:
        return False, f"compile exceeded {timeout}s"
    return done.returncode == 0, (done.stdout + done.stderr).decode(errors="replace")[-4000:]


def run_item(instance_id: str, arm: str, run_dir: Path, *, model: str, budget_usd: float,
             runner: Runner | None = None, factory: common.FactoryFn | None = None,
             image: str | None = None, timeout_s: int = 6 * 3600) -> dict:
    """Solve one item and leave <run_dir>/<instance_id>/submission.tar.gz."""
    out = run_dir / instance_id
    workdir = out / "work"
    image = image or image_name(instance_id)
    prepare(image, workdir)
    job = common.FactoryJob(BRIEF, workdir, image, model, budget_usd, timeout_s)
    result = common.solve(arm, job, runner=runner, factory=factory)
    # Whatever the agent left is submitted, also after a failure or a spent budget.
    package(workdir, out / "submission.tar.gz")
    built, log = check_build(image, out / "submission.tar.gz")
    record = {"item": instance_id, "arm": arm, "model": model, "budget_usd": budget_usd,
              "cost_usd": result.cost_usd, "seconds": result.seconds, "agent_ok": result.ok,
              "error": result.error, "builds": built, "audit": audit(workdir)}
    (out / "meta.json").write_text(json.dumps(record, indent=2))
    if not built:
        (out / "build.log").write_text(log)
    return record


_ROW = re.compile(r"^\s*(\S+)\s+(✅|\d{1,3})\s+(.*?)\s*$")


def parse_info(text: str) -> dict[str, dict]:
    """Rows of `programbench info`. Only a check mark is solved; "100" can be a rounded 99.6."""
    rows = {}
    for line in text.splitlines():
        match = _ROW.match(line)
        if match and "__" in match[1]:
            solved = match[2] == "✅"
            rows[match[1]] = {"solved": solved, "score": 1.0 if solved else int(match[2]) / 100, "note": match[3]}
    return rows


def score_run(run_dir: Path, items: list[str], *, harness: str = "programbench", workers: int = 1) -> dict[str, dict]:
    """`programbench eval` then `programbench info`. Every item asked for gets a row.

    No submission counts as unsolved. A submission the harness gave no result for is marked
    `infra_error`: it must be scored again, not counted.
    """
    env = {**os.environ, "COLUMNS": "400"}
    submitted = [i for i in items if (run_dir / i / "submission.tar.gz").is_file()]
    # Only pip: a wider setting could change how the program under test behaves.
    common.trust_ca([image_name(i) for i in submitted], ("PIP_CERT",))
    # The harness asks for 10 CPUs per container; docker refuses more than the host has.
    cpus = min(HARNESS_CPUS, os.cpu_count() or 1)
    subprocess.run([harness, "eval", str(run_dir), "-w", str(workers), "--docker-cpus", str(cpus)], env=env, check=True)
    info = subprocess.run([harness, "info", str(run_dir)], env=env, capture_output=True, text=True)
    rows = parse_info(info.stdout) if info.returncode == 0 else {}
    results = {}
    for item in items:
        if item in rows:
            results[item] = rows[item]
        else:
            submitted = (run_dir / item / "submission.tar.gz").is_file()
            results[item] = {"solved": False, "score": 0.0, "note": "no result" if submitted else "no submission",
                             "infra_error": submitted}
    return results
