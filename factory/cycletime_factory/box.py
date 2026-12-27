"""The sandbox: one Docker container per agent, and the MCP stdio server that is the agent's only tool.

`python -m cycletime_factory.box CONFIG.json` serves exec/read_file/write_file/edit_file/request_change
for an already running container. Every file operation runs inside the container, as a non-root user
with no network, so a symlink or a `..` can at worst name something in the container.
"""
from __future__ import annotations

import fcntl
import json
import os
import posixpath
import subprocess
import sys
import threading
import time
import uuid
from contextlib import contextmanager
from dataclasses import dataclass
from pathlib import Path
from typing import Any, Iterator

from .paths import path_error

RUN_LABEL = "cycletime.run"
CONTAINER_LIFETIME_S = 4 * 3600  # containers end by themselves if nobody removes them
OUTPUT_HEAD, OUTPUT_TAIL = 8_000, 16_000
MAX_READ_BYTES = 2_000_000
MAX_WRITE_BYTES = 2_000_000


class BoxError(RuntimeError):
    pass


def box_user() -> tuple[int, int]:
    return (os.getuid(), os.getgid()) if os.getuid() else (1000, 1000)


def give_to_box(path: Path) -> None:
    """Let the unprivileged box user write a directory the host (as root) created."""
    if os.getuid():
        return
    uid, gid = box_user()
    os.lchown(path, uid, gid)
    for directory, dirs, files in os.walk(path, followlinks=False):
        for name in dirs + files:
            os.lchown(os.path.join(directory, name), uid, gid)


@dataclass(frozen=True)
class Limits:
    memory_mb: int = 1024
    cpus: float = 2.0
    pids: int = 256
    tmp_mb: int = 256
    exec_slots: int = 4

    @staticmethod
    def for_host() -> "Limits":
        cpus = os.cpu_count() or 2
        try:
            total_mb = os.sysconf("SC_PAGE_SIZE") * os.sysconf("SC_PHYS_PAGES") // 1_048_576
        except (ValueError, OSError):
            total_mb = 4096
        slots = max(2, cpus)
        memory = max(512, min(2048, total_mb // 2 // slots))
        return Limits(memory_mb=memory, cpus=float(min(2, cpus)), exec_slots=slots)


@contextmanager
def exec_slot(slot_dir: Path | None, slots: int) -> Iterator[None]:
    """Host-wide limit on commands running at once, shared by every box server of a run."""
    if slot_dir is None:
        yield
        return
    slot_dir.mkdir(parents=True, exist_ok=True)
    files = [open(slot_dir / f"slot{i}", "w") for i in range(max(1, slots))]
    try:
        held = None
        while held is None:
            for f in files:
                try:
                    fcntl.flock(f, fcntl.LOCK_EX | fcntl.LOCK_NB)
                    held = f
                    break
                except BlockingIOError:
                    continue
            else:
                time.sleep(0.1)
        yield
    finally:
        for f in files:
            f.close()


class _Bounded:
    """Keeps the start and the end of a stream, however long it is."""

    def __init__(self, head: int, tail: int):
        self.head_limit, self.tail_limit = head, tail
        self.head, self.tail, self.total = bytearray(), bytearray(), 0

    def add(self, chunk: bytes) -> None:
        self.total += len(chunk)
        room = self.head_limit - len(self.head)
        if room > 0:
            self.head += chunk[:room]
            chunk = chunk[room:]
        self.tail += chunk
        if len(self.tail) > self.tail_limit:
            del self.tail[: len(self.tail) - self.tail_limit]

    def text(self) -> str:
        if not self.dropped:
            return (self.head + self.tail).decode(errors="replace")
        middle = f"\n... [{self.dropped} bytes left out] ...\n"
        return self.head.decode(errors="replace") + middle + self.tail.decode(errors="replace")

    @property
    def dropped(self) -> int:
        return self.total - len(self.head) - len(self.tail)


@dataclass
class ExecResult:
    code: int
    output: str
    timed_out: bool = False
    truncated: bool = False


def _capture(argv: list[str], timeout: float, data: bytes | None, head: int, tail: int) -> ExecResult:
    """Run a docker client command with bounded output. `timed_out` if the client had to be killed."""
    proc = subprocess.Popen(argv, stdin=subprocess.PIPE if data is not None else subprocess.DEVNULL,
                            stdout=subprocess.PIPE, stderr=subprocess.STDOUT, start_new_session=True)
    buf = _Bounded(head, tail)

    def pump() -> None:
        assert proc.stdout
        for chunk in iter(lambda: proc.stdout.read1(65536), b""):
            buf.add(chunk)

    reader = threading.Thread(target=pump, daemon=True)
    reader.start()
    timed_out = False
    try:
        if data is not None:
            assert proc.stdin
            try:
                proc.stdin.write(data)
                proc.stdin.close()
            except BrokenPipeError:
                pass
        proc.wait(timeout=timeout)
    except subprocess.TimeoutExpired:
        timed_out = True
        proc.kill()
        proc.wait()
    reader.join(timeout=5)
    if not reader.is_alive() and proc.stdout:
        proc.stdout.close()
    return ExecResult(proc.returncode, buf.text(), timed_out, buf.dropped > 0)


class Box:
    """One container. `start` creates it; `attach` wraps one that is already running."""

    def __init__(self, name: str):
        self.name = name

    @classmethod
    def start(cls, image: str, workdir: Path, run_id: str, readonly: tuple[str, ...] = (),
              limits: Limits | None = None) -> "Box":
        limits = limits or Limits.for_host()
        workdir = Path(workdir).resolve()
        if ":" in str(workdir):
            raise BoxError("work directory path must not contain `:`")
        give_to_box(workdir)
        uid, gid = box_user()
        name = f"ct-{run_id[:20]}-{uuid.uuid4().hex[:12]}"
        argv = ["docker", "run", "-d", "--rm", "--init", "--name", name, "--label", f"{RUN_LABEL}={run_id}",
                "--network", "none", "--user", f"{uid}:{gid}", "--cap-drop", "ALL",
                "--security-opt", "no-new-privileges", "--read-only",
                "--tmpfs", f"/tmp:rw,exec,mode=1777,size={limits.tmp_mb}m",
                "--memory", f"{limits.memory_mb}m", "--memory-swap", f"{limits.memory_mb}m",
                "--cpus", str(limits.cpus), "--pids-limit", str(limits.pids),
                "--ulimit", "fsize=200000000", "-e", "HOME=/tmp", "-e", "ROOT=/work", "-w", "/work",
                "-v", f"{workdir}:/work"]
        for entry in readonly:
            rel = entry.rstrip("/")
            source = workdir / rel
            if path_error(rel) or not source.exists():
                continue
            if source.resolve() != source:
                raise BoxError(f"read-only path {rel!r} goes through a symlink")
            argv += ["-v", f"{source}:/work/{rel}:ro"]
        argv += ["--entrypoint", "sleep", image, str(CONTAINER_LIFETIME_S)]
        proc = subprocess.run(argv, capture_output=True, text=True, timeout=120)
        if proc.returncode != 0:
            raise BoxError(f"could not start container: {proc.stderr.strip()}")
        return cls(name)

    def stop(self) -> None:
        subprocess.run(["docker", "rm", "-f", self.name], capture_output=True, timeout=60)

    def exec(self, command: str, timeout: float = 120, head: int = OUTPUT_HEAD,
             tail: int = OUTPUT_TAIL, stdin: bytes | None = None) -> ExecResult:
        """Run a shell command in /work. After `timeout` every process it started is killed."""
        marker = uuid.uuid4().hex
        inner = 'if command -v bash >/dev/null 2>&1; then exec bash -c "$1"; else exec sh -c "$1"; fi'
        argv = ["docker", "exec", *(["-i"] if stdin is not None else []), "-e", f"CT_CMD={marker}", self.name,
                "timeout", "-s", "KILL", str(max(1, int(timeout))), "sh", "-c", inner, "sh", command]
        started = time.monotonic()
        result = _capture(argv, timeout + 15, stdin, head, tail)
        expired = result.timed_out or (result.code in (124, 137) and time.monotonic() - started >= int(timeout))
        if expired:
            self._kill_marked(marker)
            result = ExecResult(124, result.output, True, result.truncated)
        return result

    def _kill_marked(self, marker: str) -> None:
        """Kill processes that inherited the marker, including ones that left the process group."""
        script = ('for p in /proc/[0-9]*; do '
                  'if tr "\\000" "\\n" < $p/environ 2>/dev/null | grep -qx "CT_CMD=$1"; '
                  'then kill -9 ${p#/proc/} 2>/dev/null; fi; done')
        subprocess.run(["docker", "exec", self.name, "sh", "-c", script, "sh", marker],
                       capture_output=True, timeout=60)

    # -- files ------------------------------------------------------------
    def _file_op(self, script: str, path: str, data: bytes | None = None, head: int = MAX_READ_BYTES) -> ExecResult:
        argv = ["docker", "exec", *(["-i"] if data is not None else []), self.name,
                "timeout", "-s", "KILL", "30", "sh", "-c", script, "sh", path]
        return _capture(argv, 45, data, head, 0)

    def read(self, path: str) -> str:
        script = ('r=$(readlink -f -- "$1") || exit 4; case "$r" in /work/*) ;; *) echo "outside /work" >&2; exit 3;; '
                  'esac; [ -f "$r" ] || { echo "not a file" >&2; exit 4; }; cat -- "$r"')
        result = self._file_op(script, work_path(path))
        if result.code != 0:
            raise BoxError(f"cannot read {path}: {result.output.strip() or 'no such file'}")
        if result.truncated:
            raise BoxError(f"{path} is larger than {MAX_READ_BYTES} bytes; use exec to look at parts of it")
        return result.output

    def write(self, path: str, content: str) -> None:
        data = content.encode()
        if len(data) > MAX_WRITE_BYTES:
            raise BoxError("content is too large")
        script = ('d=$(dirname -- "$1"); mkdir -p -- "$d" || exit 4; r=$(readlink -f -- "$1") || exit 4; '
                  'case "$r" in /work/*) ;; *) echo "outside /work" >&2; exit 3;; esac; cat > "$r"')
        result = self._file_op(script, work_path(path), data, head=4000)
        if result.code != 0:
            raise BoxError(f"cannot write {path}: {result.output.strip()}")


def work_path(path: str) -> str:
    """`path` as an absolute path under /work, or an error."""
    if not isinstance(path, str):
        raise BoxError("path must be a string")
    if path.startswith("/work/"):
        path = path[len("/work/"):]
    path = posixpath.normpath(path) if path and not path.startswith("/") else path
    error = path_error(path)
    if error:
        raise BoxError(f"bad path {path!r}: {error}. Use a path relative to /work.")
    return f"/work/{path}"


def is_readonly(path: str, readonly: tuple[str, ...]) -> bool:
    rel = work_path(path)[len("/work/"):]
    return any(rel == r.rstrip("/") or rel.startswith(r.rstrip("/") + "/") for r in readonly)


def remove_run_containers(run_id: str) -> None:
    """Remove every container this run started, and no other."""
    listed = subprocess.run(["docker", "ps", "-aq", "--filter", f"label={RUN_LABEL}={run_id}"],
                            capture_output=True, text=True, timeout=60)
    ids = listed.stdout.split()
    if ids:
        subprocess.run(["docker", "rm", "-f", *ids], capture_output=True, timeout=120)


# -- MCP server ------------------------------------------------------------

def _tool(name: str, description: str, required: list[str], /, **properties: str) -> dict[str, Any]:
    return {"name": name, "description": description, "inputSchema": {
        "type": "object", "required": required,
        "properties": {k: {"type": v} for k, v in properties.items()}}}


TOOLS = [
    _tool("exec", "Run a shell command in /work. Returns exit code and combined output. No network.",
          ["command"], command="string", timeout_seconds="integer"),
    _tool("read_file", "Read a file under /work. offset is the first line (from 1), limit the number of lines.",
          ["path"], path="string", offset="integer", limit="integer"),
    _tool("write_file", "Create or replace a file under /work.", ["path", "content"], path="string", content="string"),
    _tool("edit_file", "Replace old_string with new_string in a file. old_string must occur exactly once "
          "unless replace_all is true.", ["path", "old_string", "new_string"],
          path="string", old_string="string", new_string="string", replace_all="boolean"),
    _tool("request_change", "Ask the integrator to change a shared file you may not edit.",
          ["path", "reason"], path="string", reason="string"),
]
DISPUTE_TOOL = _tool("dispute_test", "Say that an acceptance test contradicts the brief. An independent judge rules. "
                     "name is the test case name.", ["name", "reason"], name="string", reason="string")
TOOL_NAMES = [t["name"] for t in TOOLS]


class BoxServer:
    def __init__(self, config: dict[str, Any]):
        self.box = Box(config["container"])
        self.readonly = tuple(config.get("readonly", ()))
        self.requests = Path(config["requests"])
        self.slot_dir = Path(config["slotDir"]) if config.get("slotDir") else None
        self.slots = int(config.get("slots", 4))
        self.tools = TOOLS + ([DISPUTE_TOOL] if config.get("canDispute") else [])

    def call(self, name: str, args: dict[str, Any]) -> str:
        if name == "exec":
            timeout = min(600, max(1, int(args.get("timeout_seconds") or 120)))
            with exec_slot(self.slot_dir, self.slots):
                result = self.box.exec(str(args["command"]), timeout)
            status = f"killed after {timeout}s" if result.timed_out else f"exit code {result.code}"
            return f"{status}\n{result.output}"
        if name == "read_file":
            lines = self.box.read(args["path"]).splitlines(keepends=True)
            offset = max(1, int(args.get("offset") or 1))
            limit = max(1, int(args.get("limit") or 2000))
            text = "".join(lines[offset - 1: offset - 1 + limit])
            if len(text) > 60_000:
                text = text[:60_000] + "\n... [cut; use offset and limit]"
            elif offset - 1 + limit < len(lines):
                text += f"\n... [{len(lines)} lines in total]"
            return text or "(empty)"
        if name in ("write_file", "edit_file"):
            path = args["path"]
            if is_readonly(path, self.readonly):
                raise BoxError(f"{path} is read-only. Use request_change if it must change.")
            if name == "write_file":
                self.box.write(path, str(args["content"]))
                return f"wrote {path}"
            text = self.box.read(path)
            old, new = str(args["old_string"]), str(args["new_string"])
            count = text.count(old) if old else 0
            if count == 0:
                raise BoxError("old_string not found")
            if count > 1 and not args.get("replace_all"):
                raise BoxError(f"old_string occurs {count} times; give more context or set replace_all")
            self.box.write(path, text.replace(old, new))
            return f"edited {path}"
        if name == "request_change":
            self._record({"kind": "change", "path": str(args["path"])[:240], "reason": str(args["reason"])[:4000]})
            return "recorded; the integrator will handle it after your work is joined. Carry on without it."
        if name == "dispute_test" and any(t["name"] == name for t in self.tools):
            self._record({"kind": "dispute", "name": str(args["name"])[:300], "reason": str(args["reason"])[:4000]})
            return "recorded; a judge will rule on it."
        raise BoxError(f"unknown tool {name}")

    def _record(self, entry: dict[str, str]) -> None:
        with self.requests.open("a", encoding="utf-8") as f:
            f.write(json.dumps(entry) + "\n")

    def handle(self, message: dict[str, Any]) -> dict[str, Any] | None:
        method, ident = message.get("method"), message.get("id")
        if ident is None:
            return None
        if method == "initialize":
            version = (message.get("params") or {}).get("protocolVersion", "2025-06-18")
            result: dict[str, Any] = {"protocolVersion": version, "capabilities": {"tools": {}},
                                      "serverInfo": {"name": "box", "version": "1"}}
        elif method == "tools/list":
            result = {"tools": self.tools}
        elif method == "tools/call":
            params = message.get("params") or {}
            try:
                text, error = self.call(params.get("name", ""), params.get("arguments") or {}), False
            except (BoxError, KeyError, ValueError, TypeError, OSError, subprocess.SubprocessError) as exc:
                text = f"missing argument {exc}" if isinstance(exc, KeyError) else str(exc)
                error = True
            result = {"content": [{"type": "text", "text": text}], "isError": error}
        elif method == "ping":
            result = {}
        else:
            return {"jsonrpc": "2.0", "id": ident, "error": {"code": -32601, "message": f"unknown method {method}"}}
        return {"jsonrpc": "2.0", "id": ident, "result": result}


def main(argv: list[str]) -> int:
    server = BoxServer(json.loads(Path(argv[0]).read_text()))
    for line in sys.stdin:
        try:
            message = json.loads(line)
        except ValueError:
            continue
        reply = server.handle(message)
        if reply is not None:
            sys.stdout.write(json.dumps(reply) + "\n")
            sys.stdout.flush()
    return 0


if __name__ == "__main__":
    raise SystemExit(main(sys.argv[1:]))
