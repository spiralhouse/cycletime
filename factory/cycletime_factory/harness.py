"""Black-box acceptance test harness. Copied to tests/acceptance/ct_harness.py; do not edit there.

In a test_*.py file:

    from ct_harness import case, run

    @case("adds two numbers")
    def _():
        r = run("add", "2", "3")          # arguments to the program
        assert r.code == 0 and r.stdout == "5\n", r

Run all:  python3 tests/acceptance/ct_harness.py        one:  python3 tests/acceptance/ct_harness.py "adds two numbers"
"""
import json
import os
import select
import signal
import subprocess
import sys
import tempfile
import time
import traceback
from pathlib import Path

CASE_TIMEOUT = 30
_HERE = Path(__file__).resolve().parent
_CASES = []
_LOG = []


class Result:
    def __init__(self, args, code, stdout, stderr):
        self.args, self.code, self.stdout, self.stderr = args, code, stdout, stderr

    def __repr__(self):
        return f"program {' '.join(map(repr, self.args))} -> exit {self.code}\nstdout={self.stdout[:800]!r}\nstderr={self.stderr[:800]!r}"


def case(name):
    def register(function):
        _CASES.append((str(name), function))
        return function
    return register


def _argv(args):
    command = os.environ.get("CT_RUN", "")
    return ["sh", "-c", command + ' "$@"', "program", *[str(a) for a in args]]


def _env(extra):
    root = os.environ.get("ROOT") or str(_HERE.parent.parent)
    return {**os.environ, "ROOT": root, **(extra or {})}


def run(*args, stdin="", env=None, cwd=None, timeout=10):
    """Run the program with these arguments in the case's own empty directory."""
    try:
        p = subprocess.run(_argv(args), input=stdin.encode(), capture_output=True, env=_env(env), cwd=cwd,
                           timeout=timeout)
        result = Result(list(args), p.returncode, p.stdout.decode(errors="replace"), p.stderr.decode(errors="replace"))
    except subprocess.TimeoutExpired:
        result = Result(list(args), -1, "", f"timed out after {timeout}s")
    _LOG.append(repr(result) + (f"\nstdin={stdin[:400]!r}" if stdin else ""))
    return result


def start(*args, env=None, cwd=None, **popen):
    """Start a long-running program (a server, an interactive session). It is killed when the case ends."""
    popen.setdefault("stdin", subprocess.PIPE)
    popen.setdefault("stdout", subprocess.PIPE)
    popen.setdefault("stderr", subprocess.PIPE)
    return subprocess.Popen(_argv(args), env=_env(env), cwd=cwd, **popen)


def _load():
    sys.modules["ct_harness"] = sys.modules[__name__]
    for path in sorted(_HERE.glob("test_*.py")):
        try:
            exec(compile(path.read_text(encoding="utf-8"), str(path), "exec"), {"__name__": path.stem, "__file__": str(path),
                                                                                "case": case, "run": run, "start": start})
        except BaseException:
            error = traceback.format_exc(limit=3)

            def broken(error=error):
                raise AssertionError(error)

            _CASES.append((f"load:{path.name}", broken))


def _child(function, pipe):
    os.setsid()
    devnull = os.open(os.devnull, os.O_RDWR)
    os.dup2(devnull, 0)
    os.dup2(devnull, 1)
    os.dup2(devnull, 2)
    status, detail = "pass", ""
    try:
        with tempfile.TemporaryDirectory() as directory:
            os.chdir(directory)
            function()
    except BaseException as exc:
        status = "fail"
        frames = [f for f in traceback.extract_tb(exc.__traceback__) if f.filename != str(_HERE / "ct_harness.py")]
        where = f"{Path(frames[-1].filename).name}:{frames[-1].lineno}: {frames[-1].line}" if frames else ""
        detail = f"{where}\n{type(exc).__name__}: {str(exc)[:1500]}"
        if _LOG:
            detail += "\nlast run:\n" + "\n".join(_LOG[-2:])[-1800:]
    with os.fdopen(pipe, "w") as out:
        out.write(json.dumps({"status": status, "detail": detail[:4000]}))
    os._exit(0)


def _run_case(function):
    read, write = os.pipe()
    pid = os.fork()
    if pid == 0:
        os.close(read)
        _child(function, write)
    os.close(write)
    data, deadline = b"", time.monotonic() + CASE_TIMEOUT
    while True:
        left = deadline - time.monotonic()
        if left <= 0 or not select.select([read], [], [], left)[0]:
            break
        chunk = os.read(read, 65536)
        if not chunk:
            break
        data += chunk
    os.close(read)
    try:
        os.killpg(pid, signal.SIGKILL)
    except (ProcessLookupError, PermissionError):
        pass
    os.waitpid(pid, 0)
    try:
        return json.loads(data)
    except ValueError:
        return {"status": "fail", "detail": f"the case did not finish within {CASE_TIMEOUT}s or crashed"}


def main(argv):
    nonce = "-" if sys.stdin is None or sys.stdin.isatty() else (sys.stdin.readline().strip() or "-")
    _load()
    seen = {}
    for name, function in _CASES:
        seen[name] = seen.get(name, 0) + 1
        unique = name if seen[name] == 1 else f"{name} #{seen[name]}"
        if argv and unique not in argv:
            continue
        print(f"CASE {nonce} " + json.dumps({"name": unique, **_run_case(function)}), flush=True)
    print(f"END {nonce}", flush=True)


if __name__ == "__main__":
    main(sys.argv[1:])
