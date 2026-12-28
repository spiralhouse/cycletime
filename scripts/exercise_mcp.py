#!/usr/bin/env python3
"""Takes a CycleTime build through a small project and calls every MCP tool and resource at least once.

A native binary can start fine and still lack a class it only looks up when a certain tool runs. This walks
the whole surface to find that. The steps of the walk must succeed; tools it does not know are called with
made-up arguments, and may refuse them, but may not fail for want of a class.

With --stdio and CYCLETIME_HOME set it also kills the server half way and expects nothing to be lost.

    CYCLETIME_HOME=$(mktemp -d) scripts/exercise_mcp.py --stdio plugin/bin/cycletime mcp
    scripts/exercise_mcp.py --http http://127.0.0.1:47821/mcp
"""
import contextlib, json, os, pathlib, re, signal, socket, subprocess, sys, threading, time, urllib.error, urllib.request

BUILD_FAULTS = re.compile(
    r"Serializer for class|MissingReflection|ClassNotFound|NoClassDefFound|NoSuchMethod|NoSuchField|"
    r"InstantiationException|UnsatisfiedLink|MissingResource|native.image|NullPointerException|ExceptionInInitializer",
    re.I)


class Http:
    def __init__(self, url):
        self.url, self.session = url, None
        self.open = urllib.request.build_opener(urllib.request.ProxyHandler({})).open

    def send(self, message):
        headers = {"Content-Type": "application/json", "Accept": "application/json, text/event-stream"}
        if self.session:
            headers["Mcp-Session-Id"] = self.session
        try:
            reply = self.open(urllib.request.Request(self.url, json.dumps(message).encode(), headers), timeout=30)
        except urllib.error.HTTPError as e:
            reply = e
        self.session = reply.headers.get("Mcp-Session-Id") or self.session
        body = reply.read().decode()
        if "id" not in message:
            return None
        data = [line[5:].strip() for line in body.splitlines() if line.startswith("data:")]
        return json.loads(data[-1] if data else body)


class Stdio:
    def __init__(self, command):
        self.process = subprocess.Popen(command, stdin=subprocess.PIPE, stdout=subprocess.PIPE, text=True, bufsize=1)

    def send(self, message):
        self.process.stdin.write(json.dumps(message, separators=(",", ":")) + "\n")
        self.process.stdin.flush()
        timer = threading.Timer(120, self.process.kill)
        timer.start()
        try:
            while "id" in message:
                line = self.process.stdout.readline()
                if not line:
                    sys.exit(f"the server closed the connection during {message['method']}")
                reply = json.loads(line)
                if reply.get("id") == message["id"]:
                    return reply
        finally:
            timer.cancel()


def example(schema):
    if "enum" in schema:
        return schema["enum"][0]
    return {"integer": 1, "number": 1, "boolean": False, "array": [], "object": {}}.get(schema.get("type"), "example")


def walk(use):
    """A project with three linked tasks, from plan to the first one done. Returns the keys of the other two."""
    use("project_create_project", {"name": "Exercise", "description": "d", "key": "EXE"}, "EXE")
    plan = use("issue_create_issue_hierarchy", {"items": [
        {"ref": "a", "title": "First", "priority": "low", "estimate": 2, "labels": ["x"]},
        {"ref": "b", "title": "Second", "blockedBy": ["a"], "priority": "urgent"},
        {"ref": "c", "title": "Third", "blockedBy": ["b"], "description": "last"}]})
    first, second, third = list(dict.fromkeys(re.findall(r"EXE-\d+", plan)))[:3]
    extra = re.search(r"EXE-\d+", use("issue_create_issue", {"title": "Extra", "type": "story", "priority": "none"})).group()
    use("project_list_projects", {}, "EXE")
    use("project_get_project", {}, "Exercise")
    use("project_update_project", {"project": "EXE", "description": "changed"})
    use("issue_get_issue", {"id": second}, "Second")
    use("issue_list_issues", {"text": "Third"}, third)
    use("issue_list_issues", {"ready": True}, first)
    use("issue_update_issue", {"id": third, "title": "Last", "labels": ["y"], "estimate": 3})
    use("issue_set_priority", {"id": extra, "priority": "low"})
    use("session_get_next_task", {}, first)
    use("issue_block_issue", {"id": first, "reason": "waiting"})
    use("issue_unblock_issue", {"id": first})
    use("issue_start_issue", {"id": first})
    use("issue_delete_issue", {"id": extra})
    use("issue_list_deleted_issues", {}, extra)
    use("issue_restore_issue", {"id": extra})
    use("issue_delete_issue", {"id": extra})
    use("project_get_status", {}, first)
    use("issue_complete_issue", {"id": first}, second)
    return second, third


def main():
    if len(sys.argv) < 3 or sys.argv[1] not in ("--http", "--stdio"):
        sys.exit(__doc__)
    server = Http(sys.argv[2]) if sys.argv[1] == "--http" else Stdio(sys.argv[2:])
    count, problems, called = 0, [], set()

    def call(method, params=None):
        nonlocal count
        count += 1
        reply = server.send({"jsonrpc": "2.0", "id": count, "method": method, "params": params or {}})
        if BUILD_FAULTS.search(json.dumps(reply)):
            problems.append(f"{method} {params}: {json.dumps(reply)[:400]}")
        return reply

    def use(tool, arguments, expected=""):
        called.add(tool)
        reply = call("tools/call", {"name": tool, "arguments": arguments})
        text = json.dumps(reply)
        if "error" in reply or reply["result"].get("isError") or expected not in text:
            sys.exit(f"FAIL {tool} {arguments}: expected {expected!r} in {text[:600]}")
        return text

    hello = call("initialize", {"protocolVersion": "2025-06-18", "capabilities": {},
                                "clientInfo": {"name": "exercise", "version": "1"}})
    if "result" not in hello:
        sys.exit(f"initialize failed: {hello}")
    server.send({"jsonrpc": "2.0", "method": "notifications/initialized"})
    tools = call("tools/list")["result"]["tools"]

    second, third = walk(use)
    if sys.argv[1] == "--stdio":
        use("project_link_folder", {"project": "EXE"}, "EXE")
    state = pathlib.Path(os.environ.get("CYCLETIME_HOME", "/nonexistent"), "server.json")
    if sys.argv[1] == "--stdio" and state.exists():
        info = json.loads(state.read_text())
        os.kill(info["pid"], signal.SIGKILL)
        with contextlib.suppress(OSError):
            while True:
                socket.create_connection(("127.0.0.1", info["port"]), 1).close()
                time.sleep(0.05)
        print("killed the server; going on with the next task")
    use("session_get_next_task", {}, second)
    use("issue_complete_issue", {"id": second}, third)
    use("session_get_next_task", {}, third)
    use("issue_complete_issue", {"id": third})
    use("project_delete_project", {"project": "EXE"})
    use("project_restore_project", {"project": "EXE"})

    others = [t for t in tools if t["name"] not in called]
    for tool in others:
        schema = tool["inputSchema"]
        for wanted in (schema.get("required") or [], schema.get("properties", {})):
            arguments = {k: example(schema["properties"][k]) for k in wanted}
            call("tools/call", {"name": tool["name"], "arguments": arguments})
    resources = call("resources/list").get("result", {}).get("resources", [])
    for resource in resources:
        if "{" not in resource["uri"]:
            call("resources/read", {"uri": resource["uri"]})

    print(f"{len(called)} tools worked, {len(resources)} resources read, {len(problems)} build faults")
    if others:
        print("called with made-up arguments:", ", ".join(t["name"] for t in others))
    if problems:
        sys.exit("\n".join(problems))


main()
