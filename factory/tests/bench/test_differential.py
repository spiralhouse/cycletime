import json
import subprocess
import tempfile
import unittest
from pathlib import Path

from cycletime_factory.bench import differential
from support import BASE_IMAGE, needs_docker, write_executable

REFERENCE = """#!/usr/bin/env python3
import os, random, sys, time
args = sys.argv[1:]
cmd = args[0] if args else ""
if cmd == "echo":
    print(*args[1:])
elif cmd == "upper":
    sys.stdout.write(sys.stdin.read().upper())
elif cmd == "write":
    open(args[1], "w").write("one\\ntwo\\n")
elif cmd == "rm":
    os.remove(args[1])
elif cmd == "stamp":
    print("took", random.randrange(10**12), "ns")
elif cmd == "random-lines":
    print("x\\n" * random.randrange(1, 10**5), end="")
elif cmd == "tty":
    print(sys.stdin.isatty(), sys.stdout.isatty(), flush=True)
    if sys.stdin.isatty():
        fd = os.open("/dev/tty", os.O_RDWR)
        print(os.get_terminal_size(fd).columns, flush=True)
        print("key", sys.stdin.readline().strip(), flush=True)
elif cmd == "hang":
    print("started", flush=True)
    time.sleep(60)
elif cmd == "flood":
    while True:
        print("y" * 1000)
elif cmd == "env":
    print(os.environ.get("GREETING"), sys.argv[0])
else:
    print("usage: tool CMD", file=sys.stderr)
    sys.exit(2)
"""

# Same program with four deliberate bugs.
CANDIDATE = (REFERENCE
             .replace("print(*args[1:])", "print(','.join(args[1:]))")
             .replace('"one\\ntwo\\n"', '"one\\nTWO\\n"')
             .replace('"took"', '"Took"')
             .replace("sys.exit(2)", "sys.exit(1)"))

CASES = [
    {"name": "echo-one", "argv": ["echo", "a"]},
    {"name": "echo-two", "argv": ["echo", "a", "b"]},
    {"name": "stdin", "argv": ["upper"], "stdin": "abc\n"},
    {"name": "stdin-b64", "argv": ["upper"], "stdin": {"b64": "aGkK"}},
    {"name": "write", "argv": ["write", "out.txt"]},
    {"name": "remove", "argv": ["rm", "gone.txt"], "files": {"gone.txt": "x", "sub/keep": "y"}},
    {"name": "usage", "argv": []},
    {"name": "stamp-wrong-word", "argv": ["stamp"]},
    {"name": "unstable", "argv": ["random-lines"]},
    {"name": "tty", "argv": ["tty"], "tty": True, "cols": 100, "stdin": ["q", "\n"], "stdin_delay": 0.3},
    {"name": "hang", "argv": ["hang"], "timeout": 0.5},
    {"name": "flood", "argv": ["flood"]},
    {"name": "env", "argv": ["env"], "env": {"GREETING": "hi"}},
    {"name": "typo", "argv": ["echo"], "stdn": "x"},
    {"name": "escape", "argv": ["echo"], "files": {"../x": "y"}},
]


class StableMaskTest(unittest.TestCase):
    def test_only_what_the_reference_repeats_is_required(self):
        stable = differential._stable
        self.assertTrue(stable(b"id 41 ok\n", b"id 97 ok\n", b"id 5 ok\n"))
        self.assertFalse(stable(b"id 41 ok\n", b"id 97 ok\n", b"id 5 no\n"))
        self.assertFalse(stable(b"a\nid 41\n", b"a\nid 97\n", b"b\nid 41\n"))
        self.assertIsNone(stable(b"a\n", b"a\nb\n", b"a\n"))


@needs_docker
class DifferentialInBoxTest(unittest.TestCase):
    @classmethod
    def setUpClass(cls):
        with tempfile.TemporaryDirectory() as tmp:
            box = Path(tmp)
            write_executable(box / "reference", REFERENCE)
            write_executable(box / "candidate", CANDIDATE)
            (box / "cases.jsonl").write_text("".join(json.dumps(c) + "\n" for c in CASES))
            (box / "differential.py").write_text(Path(differential.__file__).read_text())
            # The image's Python 3.10, as in ProgramBench, with no network.
            done = subprocess.run(
                ["docker", "run", "--rm", "--network", "none", "-v", f"{box}:/work", "-w", "/work", BASE_IMAGE,
                 "python3", "differential.py", "reference", "candidate", "cases.jsonl", "-j", "8",
                 "--json", "results.json"], capture_output=True, text=True, timeout=60)
            cls.code, cls.out = done.returncode, done.stdout + done.stderr
            cls.results = {r["name"]: r for r in json.loads((box / "results.json").read_text())}

    def status(self, name):
        return self.results[name]["status"], "\n".join(self.results[name]["diffs"])

    def test_matching_behaviour_passes(self):
        for name in ("echo-one", "stdin", "stdin-b64", "remove", "tty", "hang", "flood", "env"):
            self.assertEqual(self.status(name)[0], "pass", f"{name}: {self.status(name)[1]}")

    def test_differences_are_reported(self):
        assert CANDIDATE.count("TWO") == 1
        for name, part in (("echo-two", "want: a b"), ("write", "file w/out.txt: first difference at line 2"),
                           ("usage", "exit: want 2, got 1"), ("stamp-wrong-word", "got:  Took")):
            status, text = self.status(name)
            self.assertEqual(status, "fail", name)
            self.assertIn(part, text)

    def test_nondeterminism_is_not_held_against_the_candidate(self):
        self.assertEqual(self.status("unstable")[0], "unstable")

    def test_bad_cases_fail_loudly(self):
        self.assertIn("unknown case keys", self.status("typo")[1])
        self.assertIn("stay inside", self.status("escape")[1])
        self.assertEqual(self.code, 1)
        self.assertIn("of 15", self.out)


if __name__ == "__main__":
    unittest.main()
