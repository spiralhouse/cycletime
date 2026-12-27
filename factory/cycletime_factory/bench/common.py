"""What ProgramBench and CooperBench runs share: docker, and the two arms under one budget."""
from __future__ import annotations

import os
import shutil
import subprocess
import tarfile
import tempfile
from dataclasses import dataclass
from pathlib import Path
from typing import Callable

from ..types import AgentResult, AgentTask, Runner

ARMS = ("factory", "solo")


@dataclass(frozen=True)
class FactoryJob:
    """One item handed to the factory. The finished program must be left in `workdir`."""
    brief: str
    workdir: Path
    image: str
    model: str
    budget_usd: float
    timeout_s: int


# The core supplies this: run the whole factory on a job and report cost and success.
FactoryFn = Callable[[FactoryJob], AgentResult]


def solve(arm: str, job: FactoryJob, *, runner: Runner | None = None, factory: FactoryFn | None = None) -> AgentResult:
    """Run one arm. Both arms get the same job, so model, box image and budget cannot differ."""
    if arm not in ARMS:
        raise ValueError(f"arm must be one of {ARMS}")
    if arm == "factory":
        if factory is None:
            raise ValueError("the factory arm needs a factory function")
        return factory(job)
    if runner is None:
        raise ValueError("the solo arm needs a runner")
    return runner.run(AgentTask(role="solo", prompt=job.brief, workdir=job.workdir, image=job.image,
                                model=job.model, budget_usd=job.budget_usd, timeout_s=job.timeout_s))


def docker(*args: str, timeout: int = 900, check: bool = True, **kwargs) -> subprocess.CompletedProcess:
    done = subprocess.run(["docker", *args], capture_output=True, timeout=timeout, **kwargs)
    if check and done.returncode != 0:
        raise RuntimeError(f"docker {args[0]} failed: {done.stderr.decode(errors='replace')[-2000:]}")
    return done


def trust_ca(images: list[str], variables: tuple[str, ...]) -> None:
    """Before scoring behind a TLS-inspecting proxy: retag the images so that they trust its CA.

    Both harnesses `pip install` while scoring. Without this those installs fail quietly and correct
    work is scored as wrong. Off unless BENCH_CA_BUNDLE names a bundle; adds one file and `variables`.
    """
    bundle = os.environ.get("BENCH_CA_BUNDLE")
    if not bundle:
        return
    inside = "/opt/bench-ca.crt"
    for image in sorted(set(images)):
        label = docker("image", "inspect", "-f", '{{index .Config.Labels "bench-ca"}}', image, check=False)
        if label.returncode == 0 and label.stdout.strip() == b"1":
            continue
        with tempfile.TemporaryDirectory() as context:
            shutil.copy(bundle, Path(context) / "ca.crt")
            env = " ".join(f"{name}={inside}" for name in variables)
            (Path(context) / "Dockerfile").write_text(
                f"FROM {image}\nCOPY --chmod=644 ca.crt {inside}\nENV {env}\nLABEL bench-ca=1\n")
            docker("build", "-q", "-t", image, context, timeout=1800)


def _safe_member(member: tarfile.TarInfo, path: str) -> tarfile.TarInfo | None:
    try:
        return tarfile.data_filter(member, path)
    except tarfile.FilterError:
        return None  # links that point outside the tree are left behind


def extract_from_image(image: str, source: str, dest: Path, exclude: tuple[str, ...] = ()) -> None:
    """Copy a directory out of an image, without ever writing excluded files to the host."""
    dest.mkdir(parents=True, exist_ok=True)
    with tempfile.TemporaryFile() as archive:
        done = subprocess.run(
            ["docker", "run", "--rm", "--network", "none", "--user", "0", "--entrypoint", "tar", image,
             "-C", source, *[f"--exclude=./{name}" for name in exclude], "-cf", "-", "."],
            stdout=archive, stderr=subprocess.PIPE, timeout=900)
        if done.returncode != 0:
            raise RuntimeError(f"could not read {source} from {image}: {done.stderr.decode(errors='replace')[-2000:]}")
        archive.seek(0)
        with tarfile.open(fileobj=archive) as tar:
            tar.extractall(dest, filter=_safe_member)
