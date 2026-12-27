"""Starts and stops a private CycleTime server for one run."""
from __future__ import annotations

import os
import shlex
import signal
import socket
import subprocess
import time
from pathlib import Path

from .plan import McpClient, PlanError

REPO = Path(__file__).resolve().parents[2]


def server_command() -> list[str]:
    """`CYCLETIME_SERVER_CMD`, else the newest fat jar built by `./gradlew buildFatJar`."""
    configured = os.environ.get("CYCLETIME_SERVER_CMD")
    if configured:
        return shlex.split(configured)
    libs = REPO / "build" / "libs"
    jars = sorted([*libs.glob("cycletime-server.jar"), *libs.glob("*-all.jar")], key=lambda p: p.stat().st_mtime)
    if not jars:
        raise PlanError("no CycleTime server: run `./gradlew buildFatJar`, set CYCLETIME_SERVER_CMD, "
                        "or pass --cycletime-url")
    return ["java", "-jar", str(jars[-1])]


def _free_port() -> int:
    with socket.socket() as sock:
        sock.bind(("127.0.0.1", 0))
        return sock.getsockname()[1]


class PrivateServer:
    def __init__(self, directory: Path, command: list[str] | None = None, start_timeout: float = 90):
        self.directory, self.command, self.start_timeout = Path(directory).resolve(), command, start_timeout
        self.proc: subprocess.Popen[bytes] | None = None
        self.url = ""

    def start(self) -> str:
        command = self.command or server_command()
        self.directory.mkdir(parents=True, exist_ok=True)
        port = _free_port()
        # development mode: a local, single-run server needs no GitHub OAuth settings; it listens on localhost only
        env = {**os.environ, "PORT": str(port), "HOST": "127.0.0.1", "KTOR_DEVELOPMENT": "true",
               "KTOR_AUTORELOAD": "false",
               "DATABASE_URL": f"jdbc:h2:file:{self.directory}/cycletime-db;MODE=PostgreSQL;DATABASE_TO_LOWER=TRUE"}
        log = (self.directory / "cycletime-server.log").open("wb")
        with log:
            self.proc = subprocess.Popen(command, cwd=self.directory, env=env, stdin=subprocess.DEVNULL,
                                         stdout=log, stderr=subprocess.STDOUT, start_new_session=True)
        self.url = f"http://127.0.0.1:{port}/mcp"
        deadline = time.monotonic() + self.start_timeout
        while time.monotonic() < deadline:
            if self.proc.poll() is not None:
                break
            try:
                with socket.create_connection(("127.0.0.1", port), timeout=1):
                    pass
                McpClient(self.url, timeout=10).request("tools/list")
                return self.url
            except (OSError, PlanError):
                time.sleep(0.5)
        self.stop()
        raise PlanError(f"CycleTime server did not start; see {self.directory}/cycletime-server.log")

    def stop(self) -> None:
        if not self.proc:
            return
        try:
            os.killpg(self.proc.pid, signal.SIGTERM)
            self.proc.wait(timeout=10)
        except subprocess.TimeoutExpired:
            os.killpg(self.proc.pid, signal.SIGKILL)
            self.proc.wait()
        except ProcessLookupError:
            pass
        self.proc = None
