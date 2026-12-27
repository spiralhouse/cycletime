#!/usr/bin/env python3
"""Compare a candidate executable with a reference executable over a corpus of cases.

Standalone on purpose (standard library, Python 3.10+): it is copied into the box, where the
ProgramBench images carry Python 3.10. Usage:

    python3 differential.py /workspace/executable ./executable cases.jsonl [more...] [-j 8]

A case is a JSON object; only "argv" is required:

    {"name": "count", "argv": ["-n", "in.txt"], "stdin": "a\\n", "files": {"in.txt": "x\\n"},
     "env": {"LANG": "C"}, "tty": false, "timeout": 5}

"stdin" and file contents are text or {"b64": "..."}; a list of strings is sent in chunks (keys for
a TUI). A file may also be {"symlink": "target"}, {"dir": true} or {"content": "...", "mode": 493}.

Both programs are started as ./executable (so argv[0] and the script path agree) in an empty
directory at the same path, with HOME next to it. stdout, stderr, exit status and every file created,
changed or removed are compared. The reference is run again when the outputs differ: what it does
not repeat itself is not held against the candidate.
"""
from __future__ import annotations

import argparse
import base64
import errno
import fcntl
import hashlib
import json
import os
import pty
import re
import selectors
import shutil
import signal
import struct
import subprocess
import sys
import tempfile
import termios
import time
from concurrent.futures import ThreadPoolExecutor

OUTPUT_CAP = 1 << 20
FILE_CAP = 1 << 18
TOKEN = re.compile(rb"\d+|[A-Za-z]+|\s|[^A-Za-z\d\s]")
CASE_KEYS = {"name", "argv", "stdin", "stdin_delay", "files", "env", "tty", "rows", "cols", "timeout", "argv0"}

# Gives the pty to the child as its controlling terminal without forking a threaded parent.
_CTTY = (
    "import fcntl,json,os,signal,sys,termios\n"
    "fcntl.ioctl(0,termios.TIOCSCTTY,0)\n"
    "signal.signal(signal.SIGPIPE,signal.SIG_DFL)\n"
    "signal.signal(signal.SIGXFSZ,signal.SIG_DFL)\n"
    "os.execve('./executable',sys.argv[2:],json.loads(sys.argv[1]))\n"
)


def _bytes(value) -> bytes:
    if isinstance(value, dict):
        return base64.b64decode(value["b64"])
    return value.encode("utf-8", "surrogateescape")


def _inside(base: str, rel: str) -> str:
    if os.path.isabs(rel) or ".." in rel.split("/"):
        raise ValueError(f"case file path must be relative and stay inside the case directory: {rel}")
    return os.path.join(base, rel)


def _prepare(case: dict, root: str, target: str) -> None:
    shutil.rmtree(root, ignore_errors=True)
    work = os.path.join(root, "w")
    os.makedirs(work)
    os.makedirs(os.path.join(root, "home"))
    for rel, spec in (case.get("files") or {}).items():
        path = _inside(work, rel)
        if rel == "executable":
            raise ValueError("'executable' is the program under test; pick another file name")
        os.makedirs(os.path.dirname(path), exist_ok=True)
        if isinstance(spec, dict) and "symlink" in spec:
            os.symlink(spec["symlink"], path)
        elif isinstance(spec, dict) and spec.get("dir"):
            os.makedirs(path, exist_ok=True)
        else:
            mode = None
            if isinstance(spec, dict) and "content" in spec:
                mode, spec = spec.get("mode"), spec["content"]
            with open(path, "wb") as handle:
                handle.write(_bytes(spec))
            if mode is not None:
                os.chmod(path, mode)
    os.symlink(target, os.path.join(work, "executable"))


def _snapshot(root: str) -> dict:
    found = {}
    for base, dirs, files in os.walk(root):
        for name in dirs + files:
            path = os.path.join(base, name)
            rel = os.path.relpath(path, root)
            if rel == "w/executable":
                continue
            try:
                info = os.lstat(path)
                mode = info.st_mode & 0o7777
                if os.path.islink(path):
                    found[rel] = ("link", os.readlink(path))
                elif os.path.isdir(path):
                    found[rel] = ("dir", mode)
                elif os.path.isfile(path):
                    digest = hashlib.sha256()
                    head = b""
                    with open(path, "rb") as handle:
                        while chunk := handle.read(1 << 16):
                            digest.update(chunk)
                            if len(head) < FILE_CAP:
                                head += chunk[: FILE_CAP - len(head)]
                    found[rel] = ("file", mode, digest.hexdigest(), head)
                else:
                    found[rel] = ("special", mode)
            except OSError as exc:
                found[rel] = ("unreadable", errno.errorcode.get(exc.errno or 0, "?"))
    return found


def run_once(target: str, case: dict, root: str) -> dict:
    """Run one program on one case. Returns exit, stdout, stderr and file changes."""
    _prepare(case, root, target)
    work = os.path.join(root, "w")
    before = _snapshot(root)
    tty = bool(case.get("tty"))
    env = {"PATH": os.environ.get("PATH", "/usr/bin:/bin"), "HOME": os.path.join(root, "home"),
           "LANG": "C.UTF-8", "TZ": "UTC"}
    if tty:
        env["TERM"] = "xterm-256color"
    env.update(case.get("env") or {})
    argv = [case.get("argv0", "./executable"), *case.get("argv", [])]
    stdin = case.get("stdin", "")
    chunks = [_bytes(c) for c in (stdin if isinstance(stdin, list) else [stdin])]
    chunks = [c for c in chunks if c]
    master = None
    try:
        if tty:
            master, slave = pty.openpty()
            fcntl.ioctl(slave, termios.TIOCSWINSZ, struct.pack("HHHH", case.get("rows", 24), case.get("cols", 80), 0, 0))
            try:
                proc = subprocess.Popen(
                    [sys.executable, "-I", "-S", "-c", _CTTY, json.dumps(env), *argv],
                    stdin=slave, stdout=slave, stderr=slave, cwd=work, start_new_session=True)
            finally:
                os.close(slave)
        else:
            proc = subprocess.Popen(argv, executable="./executable", cwd=work, env=env, start_new_session=True,
                                    stdin=subprocess.PIPE, stdout=subprocess.PIPE, stderr=subprocess.PIPE)
    except OSError as exc:
        if master is not None:
            os.close(master)
        return {"exit": f"exec failed: {errno.errorcode.get(exc.errno or 0, exc)}", "stdout": b"", "stderr": b"",
                "files": {}}

    out = {"stdout": bytearray(), "stderr": bytearray()}
    selector = selectors.DefaultSelector()
    writer = master if tty else proc.stdin.fileno()
    if tty:
        selector.register(master, selectors.EVENT_READ, "stdout")
    else:
        selector.register(proc.stdout.fileno(), selectors.EVENT_READ, "stdout")
        selector.register(proc.stderr.fileno(), selectors.EVENT_READ, "stderr")
    os.set_blocking(writer, False)
    delay = case.get("stdin_delay", 0.2 if tty else 0)
    next_write = time.monotonic() + delay
    pending = b""
    writing = True
    deadline = time.monotonic() + case.get("timeout", 5)
    exited_at = None
    timed_out = flooded = False
    while True:
        now = time.monotonic()
        if now >= deadline:
            timed_out = proc.poll() is None
            break
        if writing and now >= next_write:
            if not pending and chunks:
                pending = chunks.pop(0)
            try:
                if pending:
                    pending = pending[os.write(writer, pending):]
                    if not pending:
                        next_write = now + (0.1 if isinstance(stdin, list) else 0)
                if not pending and not chunks:
                    writing = False
                    if not tty:
                        proc.stdin.close()
            except BlockingIOError:
                next_write = now + 0.005
            except OSError:
                writing = False
        # Checked before the select: once it has exited, an empty select means nothing is left to read.
        exited = proc.poll() is not None
        events = selector.select(0.002 if writing else 0.02)
        for key, mask in events:
            if not mask & selectors.EVENT_READ:
                continue
            try:
                data = os.read(key.fd, 1 << 16)
            except BlockingIOError:
                continue
            except OSError:
                data = b""
            if not data:
                selector.unregister(key.fd)
                continue
            buffer = out[key.data]
            buffer += data[: OUTPUT_CAP - len(buffer)]
            flooded = flooded or len(buffer) >= OUTPUT_CAP
        if flooded:
            break
        if exited:
            exited_at = exited_at or now
            if not events or not selector.get_map() or now - exited_at > 0.2:
                break
        elif not selector.get_map():
            try:
                proc.wait(0.002)
            except subprocess.TimeoutExpired:
                pass
    try:
        os.killpg(proc.pid, signal.SIGKILL)
    except (ProcessLookupError, PermissionError):
        pass
    proc.wait()
    selector.close()
    if tty:
        os.close(master)
    else:
        for stream in (proc.stdin, proc.stdout, proc.stderr):
            try:
                stream.close()
            except OSError:
                pass
    after = _snapshot(root)
    changes = {p: after.get(p) for p in set(before) | set(after) if before.get(p) != after.get(p)}
    status = "output limit" if flooded else "timeout" if timed_out else proc.returncode
    return {"exit": status, "stdout": bytes(out["stdout"]), "stderr": bytes(out["stderr"]), "files": changes}


def _stable(first: bytes, second: bytes, got: bytes) -> bool | None:
    """Does `got` agree with what the two reference runs share? None if that cannot be told."""
    a, b, c = (x.splitlines(True) for x in (first, second, got))
    if len(a) != len(b):
        return None
    if len(c) != len(a):
        return False
    for x, y, z in zip(a, b, c):
        if x == y:
            if z != x:
                return False
            continue
        tx, ty, tz = TOKEN.findall(x), TOKEN.findall(y), TOKEN.findall(z)
        if len(tx) != len(ty):
            continue
        if len(tz) != len(tx) or any(p == q and r != p for p, q, r in zip(tx, ty, tz)):
            return False
    return True


def _clip(line: bytes, at: int = 0, width: int = 160) -> str:
    start = max(0, at - 40)
    piece = line[start:start + width]
    return ("..." if start else "") + repr(piece)[2:-1] + ("..." if start + width < len(line) else "")


def _text_diff(want: bytes, got: bytes) -> str:
    a, b = want.splitlines(True), got.splitlines(True)
    n = next((i for i, (x, y) in enumerate(zip(a, b)) if x != y), min(len(a), len(b)))
    x = a[n] if n < len(a) else b""
    y = b[n] if n < len(b) else b""
    col = next((i for i, (p, q) in enumerate(zip(x, y)) if p != q), min(len(x), len(y)))
    return (f"first difference at line {n + 1}, byte {col + 1} (lines: want {len(a)}, got {len(b)})\n"
            f"  want: {_clip(x, col) if n < len(a) else '<end>'}\n"
            f"  got:  {_clip(y, col) if n < len(b) else '<end>'}")


def _describe(entry) -> str:
    if entry is None:
        return "removed"
    if entry[0] == "file":
        return f"file mode {entry[1]:o}, {_clip(entry[3], width=80)!r}"
    return " ".join(str(part) for part in entry)


def compare_case(reference: str, candidate: str, case: dict, root: str) -> dict:
    name = case.get("name") or " ".join(case.get("argv", []))[:60] or "(no arguments)"
    unknown = set(case) - CASE_KEYS
    try:
        if unknown:
            raise ValueError(f"unknown case keys: {sorted(unknown)}")
        first = run_once(reference, case, root)
        got = run_once(candidate, case, root)
        channels = [c for c in ("exit", "stdout", "stderr", "files") if first[c] != got[c]]
        if not channels:
            return {"name": name, "status": "pass", "diffs": []}
        second = run_once(reference, case, root)
    except (ValueError, KeyError, OSError) as exc:
        return {"name": name, "status": "fail", "diffs": [f"case could not run: {exc}"]}
    finally:
        shutil.rmtree(root, ignore_errors=True)

    diffs, unstable = [], False
    for channel in ("exit", "stdout", "stderr", "files"):
        repeats = first[channel] == second[channel]
        unstable = unstable or not repeats
        if channel not in channels:
            continue
        if channel == "exit":
            if repeats:
                diffs.append(f"exit: want {first['exit']}, got {got['exit']}")
        elif channel == "files":
            for path in sorted(set(first["files"]) | set(second["files"]) | set(got["files"])):
                missing = "unchanged"
                a, b, c = (r["files"].get(path, missing) for r in (first, second, got))
                if a != b or a == c:
                    continue
                if a != missing and c != missing and a and c and a[0] == c[0] == "file" and a[1] == c[1]:
                    diffs.append(f"file {path}: {_text_diff(a[3], c[3])}")
                else:
                    want = a if a == missing else _describe(a)
                    have = c if c == missing else _describe(c)
                    diffs.append(f"file {path}: want {want}; got {have}")
        elif repeats or _stable(first[channel], second[channel], got[channel]) is False:
            diffs.append(f"{channel}: {_text_diff(first[channel], got[channel])}")
    status = "fail" if diffs else "unstable" if unstable else "pass"
    return {"name": name, "status": status, "diffs": diffs}


def compare(reference: str, candidate: str, cases: list[dict], jobs: int | None = None) -> list[dict]:
    reference, candidate = os.path.abspath(reference), os.path.abspath(candidate)
    for path in (reference, candidate):
        if not os.path.exists(path):
            raise FileNotFoundError(path)
    scratch = tempfile.mkdtemp(prefix="diff-")
    try:
        with ThreadPoolExecutor(max_workers=jobs or os.cpu_count() or 4) as pool:
            return list(pool.map(
                lambda item: compare_case(reference, candidate, item[1], os.path.join(scratch, f"c{item[0]:06d}")),
                enumerate(cases)))
    finally:
        shutil.rmtree(scratch, ignore_errors=True)


def load_cases(path: str) -> list[dict]:
    if os.path.isdir(path):
        names = sorted(n for n in os.listdir(path) if n.endswith((".json", ".jsonl")))
        return [case for n in names for case in load_cases(os.path.join(path, n))]
    with open(path, encoding="utf-8") as handle:
        if path.endswith(".jsonl"):
            return [json.loads(line) for line in handle if line.strip()]
        data = json.load(handle)
    return data if isinstance(data, list) else [data]


def main(argv: list[str] | None = None) -> int:
    parser = argparse.ArgumentParser(description=__doc__, formatter_class=argparse.RawDescriptionHelpFormatter)
    parser.add_argument("reference")
    parser.add_argument("candidate")
    parser.add_argument("cases", nargs="+")
    parser.add_argument("-j", "--jobs", type=int)
    parser.add_argument("--max-report", type=int, default=10, help="failing cases to print (default 10)")
    parser.add_argument("--json", help="also write every result to this file")
    args = parser.parse_args(argv)
    cases = [case for path in args.cases for case in load_cases(path)]
    results = compare(args.reference, args.candidate, cases, args.jobs)
    count = {s: sum(r["status"] == s for r in results) for s in ("pass", "fail", "unstable")}
    print(f"{count['pass']} pass, {count['fail']} fail, {count['unstable']} unstable, of {len(results)}")
    failures = [r for r in results if r["status"] == "fail"]
    for result in failures[: args.max_report]:
        print(f"\nFAIL {result['name']}")
        for diff in result["diffs"][:4]:
            print(diff)
    if len(failures) > args.max_report:
        print("\nalso failing: " + ", ".join(r["name"] for r in failures[args.max_report:][:50]))
    if args.json:
        with open(args.json, "w", encoding="utf-8") as handle:
            json.dump(results, handle)
    return 1 if failures or not results else 0


if __name__ == "__main__":
    sys.exit(main())
