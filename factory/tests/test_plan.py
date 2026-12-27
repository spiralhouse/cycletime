"""CycleTimePlan against a fake MCP Streamable HTTP server shaped like the Kotlin one."""
import json
import threading
import unittest
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer

from cycletime_factory.plan import CycleTimePlan, MemoryPlan, PlanError

NAMES = ["project_create_project", "issue_create_issue", "issue_update_issue", "issue_list_issues",
         "session_get_next_task"]


class Fake(BaseHTTPRequestHandler):
    calls: list = []
    sessions: list = []
    tools = NAMES

    def log_message(self, *args):
        pass

    def do_POST(self):
        request = json.loads(self.rfile.read(int(self.headers["Content-Length"])))
        session = self.headers.get("Mcp-Session-Id")
        if session is None:
            session = f"s{len(self.sessions) + 1}"
            self.sessions.append(session)
        method, params = request["method"], request.get("params", {})
        reply = {"jsonrpc": "2.0", "id": request["id"]}
        if method == "initialize":
            reply["result"] = {}
        elif method == "tools/list":
            reply["result"] = {"tools": [{"name": n} for n in self.tools]}
        else:
            name, args = params["name"], params["arguments"]
            self.calls.append((name, args))
            if args.get("status") == "DONE":
                reply["error"] = {"code": -32000, "message": "Tool handler error: illegal transition"}
            elif name == "session_get_next_task":
                task = {"id": "i1", "title": "t"} if len(self.calls) < 4 else None
                reply["result"] = text({"task": task, "remaining": 0, "inProgress": 0, "blocked": 0})
            elif name == "issue_list_issues":
                reply["result"] = text({"issues": [{"id": "i1"}], "totalCount": 1})
            else:
                reply["result"] = text({"id": "p1" if name.startswith("project") else "i1"})
        body = json.dumps(reply).encode()
        self.send_response(200)
        self.send_header("Content-Type", "application/json")
        self.send_header("Mcp-Session-Id", session)
        self.send_header("Content-Length", str(len(body)))
        self.end_headers()
        self.wfile.write(body)


def text(value):
    return {"content": [{"type": "text", "text": json.dumps(value)}]}


class ClientTest(unittest.TestCase):
    def setUp(self):
        Fake.calls, Fake.sessions, Fake.tools = [], [], NAMES
        self.server = ThreadingHTTPServer(("127.0.0.1", 0), Fake)
        threading.Thread(target=self.server.serve_forever, daemon=True).start()
        self.url = f"http://127.0.0.1:{self.server.server_address[1]}/mcp"

    def tearDown(self):
        self.server.shutdown()
        self.server.server_close()

    def test_calls_follow_the_contract_and_reuse_one_session(self):
        plan = CycleTimePlan(self.url)
        project = plan.create_project("calc", "brief")
        issue = plan.add_task("x" * 400, "d", ["i0"])
        self.assertEqual((project, issue), ("p1", "i1"))
        create = Fake.calls[1][1]
        self.assertEqual(create["status"], "TODO")
        self.assertEqual(create["dependencies"], ["i0"])
        self.assertLessEqual(len(create["title"]), 255)
        self.assertEqual(plan.claim_next(project, "w1")["id"], "i1")
        self.assertEqual(Fake.calls[-1], ("session_get_next_task",
                                          {"projectId": "p1", "assigneeId": "w1", "claim": True}))
        self.assertIsNone(plan.claim_next(project, "w2"))
        self.assertEqual(plan.snapshot(project), [{"id": "i1"}])
        self.assertEqual(Fake.sessions, ["s1"])

    def test_errors_are_raised(self):
        plan = CycleTimePlan(self.url)
        with self.assertRaisesRegex(PlanError, "illegal transition"):
            plan.set_status("i1", "DONE")

    def test_a_server_without_the_tools_is_refused(self):
        Fake.tools = ["project_create_project"]
        with self.assertRaisesRegex(PlanError, "create_issue"):
            CycleTimePlan(self.url)


class MemoryPlanTest(unittest.TestCase):
    def test_claims_are_unique_and_follow_dependencies(self):
        plan = MemoryPlan()
        base = plan.add_task("base", "", [])
        for i in range(30):
            plan.add_task(f"t{i}", "", [base])
        self.assertEqual(plan.claim_next("p", "w")["id"], base)
        self.assertIsNone(plan.claim_next("p", "w"))
        plan.set_status(base, "IN_REVIEW")
        plan.set_status(base, "DONE")
        claimed = []
        threads = [threading.Thread(target=lambda: claimed.append(plan.claim_next("p", "w"))) for _ in range(40)]
        for t in threads:
            t.start()
        for t in threads:
            t.join()
        ids = [c["id"] for c in claimed if c]
        self.assertEqual((len(ids), len(set(ids))), (30, 30))
        with self.assertRaises(PlanError):
            plan.set_status(ids[0], "DONE")


if __name__ == "__main__":
    unittest.main()
