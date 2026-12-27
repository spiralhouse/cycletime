"""Runs agents. `ClaudeRunner` is headless `claude -p` with only the box; `FakeRunner` is for tests."""
from __future__ import annotations

import json
import os
import signal
import subprocess
import sys
import tempfile
import threading
import time
from pathlib import Path
from typing import Any, Callable

from .box import TOOL_NAMES, Box, BoxError, Limits
from .types import AgentResult, AgentTask

# Variables of a surrounding Claude Code session that would change how a child agent behaves.
# Authentication variables are left alone and never read.
_DROP_ENV = ("CLAUDECODE", "CLAUDE_EFFORT", "CLAUDE_CODE_EFFORT_LEVEL", "CLAUDE_CODE_SESSION_ID",
             "CLAUDE_CODE_CHILD_SESSION", "CLAUDE_CODE_ADDITIONAL_DIRECTORIES_CLAUDE_MD",
             "CLAUDE_ADDITIONAL_DIRECTORIES", "CLAUDE_CODE_SYNC_SKILLS", "CLAUDE_CODE_SYNC_PLUGINS",
             "CLAUDE_CODE_MESSAGING_SOCKET", "CLAUDE_CODE_MESSAGING_TOKEN")


def child_env() -> dict[str, str]:
    env = {k: v for k, v in os.environ.items() if k not in _DROP_ENV}
    env.update(MCP_TOOL_TIMEOUT="1800000", MCP_TIMEOUT="60000", DISABLE_AUTOUPDATER="1",
               CLAUDE_CODE_DISABLE_AUTO_MEMORY="1", MAX_MCP_OUTPUT_TOKENS="30000")
    return env


class ClaudeRunner:
    def __init__(self, run_id: str, slot_dir: Path, limits: Limits | None = None, claude: str = "claude",
                 effort: str = ""):
        self.run_id, self.slot_dir, self.claude, self.effort = run_id, Path(slot_dir), claude, effort
        self.limits = limits or Limits.for_host()
        self._lock = threading.Lock()
        self._procs: set[subprocess.Popen[bytes]] = set()
        self._cancelled = threading.Event()

    def cancel(self) -> None:
        """Stop every agent this runner started. New ones are refused."""
        with self._lock:
            self._cancelled.set()
            for proc in self._procs:
                _kill_group(proc)

    def command(self, task: AgentTask, mcp_config: Path | None) -> list[str]:
        argv = [self.claude, "-p", "--model", task.model, "--output-format", "json", "--strict-mcp-config",
                "--setting-sources", "", "--no-session-persistence", "--disable-slash-commands",
                "--max-budget-usd", f"{task.budget_usd:.4f}", "--tools", ""]
        if self.effort:
            argv += ["--effort", self.effort]
        if task.system:
            argv += ["--system-prompt", task.system]
        if mcp_config:
            names = TOOL_NAMES + (["dispute_test"] if task.can_dispute else [])
            argv += ["--mcp-config", str(mcp_config), "--allowedTools", ",".join(f"mcp__box__{n}" for n in names)]
        if task.schema:
            argv += ["--json-schema", json.dumps(task.schema)]
        return argv

    def run(self, task: AgentTask) -> AgentResult:
        started = time.monotonic()
        if self._cancelled.is_set():
            return AgentResult(ok=False, error="cancelled")
        box: Box | None = None
        try:
            with tempfile.TemporaryDirectory(prefix="ct-agent-") as tmp_name:
                tmp = Path(tmp_name)
                (tmp / "cwd").mkdir()
                requests = tmp / "requests.jsonl"
                mcp = None
                if task.tools:
                    box = Box.start(task.image, task.workdir, self.run_id, task.readonly, self.limits)
                    mcp = self._mcp_config(tmp, box, task, requests)
                result = self._run(self.command(task, mcp), task, tmp / "cwd")
                if requests.exists():
                    result.change_requests = [json.loads(line) for line in requests.read_text().splitlines()[:50]]
        except (BoxError, OSError, ValueError, subprocess.SubprocessError) as exc:
            result = AgentResult(ok=False, error=str(exc))
        finally:
            if box:
                box.stop()
        result.seconds = time.monotonic() - started
        return result

    def _mcp_config(self, tmp: Path, box: Box, task: AgentTask, requests: Path) -> Path:
        config = tmp / "box.json"
        config.write_text(json.dumps({
            "container": box.name, "readonly": list(task.readonly), "requests": str(requests),
            "slotDir": str(self.slot_dir), "slots": self.limits.exec_slots, "canDispute": task.can_dispute}))
        package_parent = str(Path(__file__).resolve().parent.parent)
        mcp = tmp / "mcp.json"
        mcp.write_text(json.dumps({"mcpServers": {"box": {
            "type": "stdio", "command": sys.executable,
            "args": ["-P", "-m", "cycletime_factory.box", str(config)],
            "env": {"PYTHONPATH": package_parent}}}}))
        return mcp

    def _run(self, argv: list[str], task: AgentTask, cwd: Path) -> AgentResult:
        with self._lock:
            if self._cancelled.is_set():
                return AgentResult(ok=False, error="cancelled")
            proc = subprocess.Popen(argv, cwd=cwd, env=child_env(), stdin=subprocess.PIPE,
                                    stdout=subprocess.PIPE, stderr=subprocess.PIPE, start_new_session=True)
            self._procs.add(proc)
        try:
            try:
                out, err = proc.communicate(task.prompt.encode(), timeout=task.timeout_s)
            except subprocess.TimeoutExpired:
                _kill_group(proc)
                proc.communicate()
                # The cost of a killed agent is unknown, so charge all it was allowed.
                return AgentResult(ok=False, error=f"agent ran longer than {task.timeout_s}s",
                                   cost_usd=task.budget_usd)
        finally:
            _kill_group(proc)
            with self._lock:
                self._procs.discard(proc)
        return parse_output(out, err, proc.returncode, task)


def parse_output(out: bytes, err: bytes, code: int, task: AgentTask) -> AgentResult:
    try:
        reply = json.loads(out)
        cost = float(reply["total_cost_usd"])
    except (ValueError, KeyError, TypeError):
        detail = (err or out).decode(errors="replace").strip()[-500:]
        return AgentResult(ok=False, error=f"claude exited {code} without a result: {detail}",
                           cost_usd=task.budget_usd)
    text = reply.get("result") or ""
    data = reply.get("structured_output")
    ok = code == 0 and not reply.get("is_error")
    if task.schema and data is None:
        try:
            data = json.loads(text)
        except ValueError:
            data = None
        if data is None:
            ok = False
    error = None if ok else f"{reply.get('subtype', 'error')}: {(text or 'no structured answer')[:500]}"
    return AgentResult(ok=ok, text=text, data=data, cost_usd=cost, turns=int(reply.get("num_turns") or 0),
                       error=error)


def _kill_group(proc: subprocess.Popen[Any]) -> None:
    try:
        os.killpg(proc.pid, signal.SIGKILL)
    except (ProcessLookupError, PermissionError):
        pass


class FakeRunner:
    """For tests: `handler(task)` plays the agent, writing files into `task.workdir`."""

    def __init__(self, handler: Callable[[AgentTask], AgentResult]):
        self.handler = handler
        self.tasks: list[AgentTask] = []
        self._lock = threading.Lock()
        self._cancelled = threading.Event()

    def cancel(self) -> None:
        self._cancelled.set()

    def run(self, task: AgentTask) -> AgentResult:
        with self._lock:
            self.tasks.append(task)
        if self._cancelled.is_set():
            return AgentResult(ok=False, error="cancelled")
        try:
            return self.handler(task)
        except Exception as exc:  # the Runner contract: never raise for an agent failure
            return AgentResult(ok=False, error=f"{type(exc).__name__}: {exc}")
