"""The sandbox against a real container."""
import json
import subprocess
import sys
import tempfile
import time
import unittest
from pathlib import Path

from cycletime_factory.box import Box, BoxServer, Limits, remove_run_containers
from cycletime_factory.images import BOX_IMAGE, image_exists

RUN = "unittest-box"


@unittest.skipUnless(image_exists(BOX_IMAGE), "the box image is not built")
class Sandbox(unittest.TestCase):
    @classmethod
    def setUpClass(cls):
        cls.tmp = tempfile.TemporaryDirectory()
        cls.work = Path(cls.tmp.name) / "work"
        (cls.work / "contracts").mkdir(parents=True)
        (cls.work / "contracts" / "a.md").write_text("fixed")
        (cls.work / "shared.py").write_text("fixed")
        cls.box = Box.start(BOX_IMAGE, cls.work, RUN, ("contracts/", "shared.py"), Limits(memory_mb=512))
        requests = Path(cls.tmp.name) / "requests.jsonl"
        cls.server = BoxServer({"container": cls.box.name, "readonly": ["contracts", "shared.py"],
                                "requests": str(requests), "slotDir": f"{cls.tmp.name}/slots", "slots": 2})
        cls.requests = requests

    @classmethod
    def tearDownClass(cls):
        remove_run_containers(RUN)
        cls.tmp.cleanup()

    def tool(self, name, **args):
        reply = self.server.handle({"jsonrpc": "2.0", "id": 1, "method": "tools/call",
                                    "params": {"name": name, "arguments": args}})["result"]
        return reply["content"][0]["text"], reply["isError"]

    def test_isolation(self):
        text, _ = self.tool("exec", command="id -u; cat /proc/net/route | wc -l; touch /etc/x; echo y > shared.py")
        lines = text.splitlines()
        self.assertNotEqual(lines[1], "0", "must not be root")
        self.assertEqual(lines[2].strip(), "1", "must have no network routes")
        self.assertEqual(text.count("Read-only file system"), 2, text)
        self.assertEqual((self.work / "shared.py").read_text(), "fixed")

    def test_files_stay_inside_and_readonly_holds(self):
        self.assertEqual(self.tool("write_file", path="d/x.py", content="a\nb\nb\n"), ("wrote d/x.py", False))
        self.assertEqual(self.tool("read_file", path="/work/d/x.py", offset=2, limit=1)[0].split("\n")[0], "b")
        self.assertTrue(self.tool("edit_file", path="d/x.py", old_string="b", new_string="c")[1])
        self.assertFalse(self.tool("edit_file", path="d/x.py", old_string="a", new_string="z")[1])
        self.tool("exec", command="ln -sf /etc/passwd pw; ln -sfn /tmp out; ln -sfn contracts c2")
        for name, args in [("read_file", {"path": "pw"}), ("read_file", {"path": "../x"}),
                           ("write_file", {"path": "out/x", "content": ""}),
                           ("write_file", {"path": "contracts/a.md", "content": ""}),
                           ("write_file", {"path": "c2/a.md", "content": ""}),
                           ("edit_file", {"path": "d/../shared.py", "old_string": "f", "new_string": ""})]:
            text, error = self.tool(name, **args)
            self.assertTrue(error, (name, args, text))
        self.assertEqual((self.work / "contracts" / "a.md").read_text(), "fixed")

    def test_timeout_kills_everything_and_output_is_bounded(self):
        started = time.monotonic()
        result = self.box.exec("setsid sleep 7771 & sleep 7772", 1)
        self.assertTrue(result.timed_out)
        self.assertLess(time.monotonic() - started, 10)
        left = self.box.exec("cat /proc/[0-9]*/cmdline 2>/dev/null | tr '\\0' ' '").output
        self.assertNotRegex(left, r"sleep 777[12]")
        text, _ = self.tool("exec", command="yes | head -c 5000000; echo END")
        self.assertLess(len(text), 30_000)
        self.assertIn("left out", text)
        self.assertIn("END", text)

    def test_requests_and_protocol_over_stdio(self):
        config = Path(self.tmp.name) / "box.json"
        config.write_text(json.dumps({"container": self.box.name, "requests": str(self.requests),
                                      "canDispute": True}))
        messages = [
            {"jsonrpc": "2.0", "id": 1, "method": "initialize", "params": {"protocolVersion": "2025-06-18"}},
            {"jsonrpc": "2.0", "method": "notifications/initialized"},
            {"jsonrpc": "2.0", "id": 2, "method": "tools/list"},
            {"jsonrpc": "2.0", "id": 3, "method": "tools/call", "params": {
                "name": "request_change", "arguments": {"path": "shared.py", "reason": "r"}}},
            {"jsonrpc": "2.0", "id": 4, "method": "tools/call", "params": {
                "name": "dispute_test", "arguments": {"name": "n", "reason": "r"}}},
        ]
        out = subprocess.run([sys.executable, "-m", "cycletime_factory.box", str(config)],
                             input="".join(json.dumps(m) + "\n" for m in messages), capture_output=True,
                             text=True, timeout=30, cwd=Path(__file__).resolve().parents[1]).stdout
        replies = [json.loads(line) for line in out.splitlines()]
        self.assertEqual([r["id"] for r in replies], [1, 2, 3, 4])
        self.assertEqual(len(replies[1]["result"]["tools"]), 6)
        kinds = [json.loads(line)["kind"] for line in self.requests.read_text().splitlines()]
        self.assertEqual(kinds, ["change", "dispute"])


if __name__ == "__main__":
    unittest.main()
