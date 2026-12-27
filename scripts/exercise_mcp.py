#!/usr/bin/env python3
"""Calls every MCP tool and resource of a CycleTime build once and fails on errors that come from the build.

A native binary can start fine and still lack a class it only looks up when a certain tool runs. This walks
the whole surface to find that. Refusals ("not found", "invalid status") are fine here; missing classes are not.

    scripts/exercise_mcp.py --stdio plugin/bin/cycletime mcp
    scripts/exercise_mcp.py --http http://127.0.0.1:8080/mcp
"""
import json, re, subprocess, sys, threading, urllib.error, urllib.request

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


def example(name, schema, ids):
    if "enum" in schema:
        return schema["enum"][0]
    kind = schema.get("type", "string")
    kind = kind[0] if isinstance(kind, list) else kind
    if kind == "object":
        return build(schema, ids, everything=True)
    if kind == "array":
        return [example(name, schema.get("items", {}), ids)]
    if kind in ("integer", "number"):
        return max(1, schema.get("minimum", 1))
    if kind == "boolean":
        return False
    for hint, value in ids.items():
        if hint in name.lower():
            return value
    return ids.get("issue", "x") if name.lower() in ("id", "task") else f"Example {name}"


def build(schema, ids, everything):
    wanted = schema.get("required", [])
    return {k: example(k, v, ids) for k, v in schema.get("properties", {}).items() if everything or k in wanted}


def main():
    if len(sys.argv) < 3 or sys.argv[1] not in ("--http", "--stdio"):
        sys.exit(__doc__)
    server = Http(sys.argv[2]) if sys.argv[1] == "--http" else Stdio(sys.argv[2:])
    count, faults, ids, outcome = 0, [], {}, {}

    def call(method, params=None, label=None):
        nonlocal count
        count += 1
        reply = server.send({"jsonrpc": "2.0", "id": count, "method": method, "params": params or {}})
        text = json.dumps(reply)
        failed = "error" in reply or reply.get("result", {}).get("isError")
        outcome[label or method] = "refused" if failed else "ok"
        if BUILD_FAULTS.search(text):
            faults.append(f"{label or method}: {text[:400]}")
        return reply

    hello = call("initialize", {"protocolVersion": "2025-06-18", "capabilities": {},
                                "clientInfo": {"name": "exercise", "version": "1"}})
    if "result" not in hello:
        sys.exit(f"initialize failed: {hello}")
    server.send({"jsonrpc": "2.0", "method": "notifications/initialized"})
    tools = call("tools/list")["result"]["tools"]
    # Create first, delete last, so the calls in between have something to work on
    order = lambda t: (0 if re.search("create_project|plan", t["name"]) else 1 if "create" in t["name"] else
                       4 if re.search("delete|unlink|remove", t["name"]) else 5 if "restore" in t["name"] else 2)
    for everything in (False, True):
        for tool in sorted(tools, key=order):
            arguments = build(tool["inputSchema"], ids, everything)
            reply = call("tools/call", {"name": tool["name"], "arguments": arguments}, tool["name"])
            found = re.search(r"[0-9a-f]{8}-[0-9a-f-]{27}", json.dumps(reply))
            if found and "create" in tool["name"] and outcome[tool["name"]] == "ok":
                ids.setdefault(tool["name"].rsplit("_", 1)[-1], found.group())
    resources = call("resources/list").get("result", {}).get("resources", [])
    for resource in resources:
        if "{" not in resource["uri"]:
            call("resources/read", {"uri": resource["uri"]}, resource["uri"])

    for label, result in outcome.items():
        print(f"{result:8} {label}")
    print(f"\n{len(tools)} tools, {len(resources)} resources, {len(faults)} build faults")
    for fault in faults:
        print("FAULT", fault)
    if faults or "ok" not in {outcome[t["name"]] for t in tools}:
        sys.exit(1)


main()
