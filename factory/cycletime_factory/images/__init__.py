"""Builds the box image when it is missing."""
from __future__ import annotations

import os
import shutil
import subprocess
import tempfile
from pathlib import Path

BOX_IMAGE = "cycletime-box:1"


def image_exists(image: str) -> bool:
    return subprocess.run(["docker", "image", "inspect", image], capture_output=True).returncode == 0


def ensure_image(image: str) -> None:
    """Build the default box image if needed; any other image must already exist locally."""
    if image_exists(image):
        return
    if image != BOX_IMAGE:
        raise RuntimeError(f"Docker image {image!r} is not present; pull or build it first")
    proxy = os.environ.get("HTTPS_PROXY") or os.environ.get("https_proxy") or ""
    ca = os.environ.get("SSL_CERT_FILE") or ""
    with tempfile.TemporaryDirectory() as context:
        shutil.copy(Path(__file__).with_name("Dockerfile"), context)
        target = Path(context) / "extra-ca.crt"
        if ca and Path(ca).is_file():
            shutil.copy(ca, target)
        else:
            target.write_bytes(b"")
        argv = ["docker", "build", "-t", image]
        if proxy:
            argv += ["--network", "host", "--build-arg", "HTTPS_PROXY"]
        env = {**os.environ, "HTTPS_PROXY": proxy} if proxy else None
        if subprocess.run([*argv, context], env=env).returncode != 0:
            raise RuntimeError("could not build the box image")
