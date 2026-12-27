"""Shared by the bench tests: a small image that stands in for a benchmark's containers."""
import json
import os
import shutil
import subprocess
import unittest

# Has python3, gcc, git, bash and tar, like the benchmark images.
BASE_IMAGE = os.environ.get("BENCH_TEST_IMAGE", "python:3.10")


def has_image(image: str = BASE_IMAGE) -> bool:
    if not shutil.which("docker"):
        return False
    return subprocess.run(["docker", "image", "inspect", image], capture_output=True).returncode == 0


needs_docker = unittest.skipUnless(has_image(), f"docker with {BASE_IMAGE} is needed (docker pull {BASE_IMAGE})")


def build_image(tag: str, run: str, user: str = "0") -> str:
    dockerfile = f"FROM {BASE_IMAGE}\nUSER {user}\nRUN {run}\n"
    subprocess.run(["docker", "build", "-q", "-t", tag, "-"], input=dockerfile.encode(), check=True, capture_output=True)
    return tag


def write_executable(path, text: str) -> None:
    path.write_text(text)
    path.chmod(0o755)


def heredoc(path: str, text: str) -> str:
    """A shell command that writes `text` to `path`, for a one-line Dockerfile RUN."""
    return f"printf '%b' {json.dumps(text.encode('unicode_escape').decode()).replace('$', chr(92) + '$')} > {path}"
