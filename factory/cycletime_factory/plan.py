"""The plan: CycleTime over MCP, or an in-memory stand-in for unit tests."""
from __future__ import annotations

import itertools
import json
import threading
import urllib.error
import urllib.request
from typing import Any, Protocol

PROTOCOL = "2025-06-18"
REQUIRED_TOOLS = ("create_project", "create_issue", "update_issue", "list_issues", "get_next_task")


class PlanError(RuntimeError):
    pass


class Plan(Protocol):
    def create_project(self, name: str, description: str) -> str: ...
    def add_task(self, title: str, description: str, deps: list[str]) -> str: ...
    def claim_next(self, project_id: str, worker: str) -> dict[str, Any] | None: ...
    def set_status(self, task_id: str, status: str) -> None: ...
    def snapshot(self, project_id: str) -> list[dict[str, Any]]: ...


class McpClient:
    """Minimal MCP Streamable HTTP client. One session, reused: the server limits new ones."""

    def __init__(self, url: str, timeout: float = 30):
        self.url, self.timeout = url, timeout
        self.session: str | None = None
        self._ids = itertools.count(1)
        self._lock = threading.Lock()
        # the server is local; never send it through an outbound proxy
        self._opener = urllib.request.build_opener(urllib.request.ProxyHandler({}))

    def request(self, method: str, params: dict[str, Any] | None = None) -> dict[str, Any]:
        with self._lock:
            if self.session is None and method != "initialize":
                self._send("initialize", {"protocolVersion": PROTOCOL, "capabilities": {},
                                          "clientInfo": {"name": "cycletime-factory", "version": "1"}})
            return self._send(method, params or {})

    def _send(self, method: str, params: dict[str, Any]) -> dict[str, Any]:
        body = json.dumps({"jsonrpc": "2.0", "id": next(self._ids), "method": method, "params": params}).encode()
        headers = {"Content-Type": "application/json", "Accept": "application/json, text/event-stream",
                   "MCP-Protocol-Version": PROTOCOL}
        if self.session:
            headers["Mcp-Session-Id"] = self.session
        request = urllib.request.Request(self.url, data=body, headers=headers, method="POST")
        try:
            with self._opener.open(request, timeout=self.timeout) as response:
                self.session = response.headers.get("Mcp-Session-Id") or self.session
                raw = response.read().decode()
                content_type = response.headers.get("Content-Type", "")
        except urllib.error.HTTPError as exc:
            raise PlanError(f"CycleTime {method}: HTTP {exc.code} {exc.read().decode(errors='replace')[:300]}") from exc
        except (urllib.error.URLError, OSError) as exc:
            raise PlanError(f"CycleTime {method}: {exc}") from exc
        if content_type.startswith("text/event-stream"):
            data = [line[5:].strip() for line in raw.splitlines() if line.startswith("data:")]
            raw = data[-1] if data else ""
        try:
            reply = json.loads(raw)
        except ValueError as exc:
            raise PlanError(f"CycleTime {method}: not JSON: {raw[:200]}") from exc
        if "error" in reply:
            raise PlanError(f"CycleTime {method}: {reply['error'].get('message')}")
        return reply.get("result") or {}


class CycleTimePlan:
    def __init__(self, url: str):
        self.client = McpClient(url)
        self.project_id = ""
        names = [t["name"] for t in self.client.request("tools/list").get("tools", [])]
        self.tools: dict[str, str] = {}
        for wanted in REQUIRED_TOOLS:
            # the server prefixes a namespace: `issue_create_issue`, `session_get_next_task`
            matches = [n for n in names if n == wanted or n.endswith("_" + wanted)]
            if not matches:
                raise PlanError(f"the CycleTime server has no `{wanted}` tool")
            self.tools[wanted] = matches[0]

    def call(self, tool: str, arguments: dict[str, Any]) -> dict[str, Any]:
        result = self.client.request("tools/call", {"name": self.tools[tool], "arguments": arguments})
        text = "".join(c.get("text", "") for c in result.get("content", []) if c.get("type") == "text")
        if result.get("isError"):
            raise PlanError(f"CycleTime {tool}: {text[:500]}")
        try:
            return json.loads(text)
        except ValueError as exc:
            raise PlanError(f"CycleTime {tool}: unexpected answer {text[:200]}") from exc

    def create_project(self, name: str, description: str) -> str:
        self.project_id = self.call("create_project", {"name": name[:200], "description": description})["id"]
        return self.project_id

    def add_task(self, title: str, description: str, deps: list[str]) -> str:
        return self.call("create_issue", {
            "title": title[:200], "description": description, "projectId": self.project_id,
            "type": "STORY", "status": "TODO", "dependencies": list(deps)})["id"]

    def claim_next(self, project_id: str, worker: str) -> dict[str, Any] | None:
        reply = self.call("get_next_task", {"projectId": project_id, "assigneeId": worker, "claim": True})
        if "task" not in reply:
            raise PlanError("get_next_task did not answer with a `task` field; the server is too old")
        return reply["task"] or None

    def set_status(self, task_id: str, status: str) -> None:
        self.call("update_issue", {"id": task_id, "status": status})

    def snapshot(self, project_id: str) -> list[dict[str, Any]]:
        return self.call("list_issues", {"projectId": project_id}).get("issues", [])


_ALLOWED = {
    "BACKLOG": {"TODO", "CANCELED"}, "TODO": {"IN_PROGRESS", "CANCELED"},
    "IN_PROGRESS": {"IN_REVIEW", "TODO", "CANCELED"}, "IN_REVIEW": {"DONE", "IN_PROGRESS", "CANCELED"},
    "DONE": set(), "CANCELED": {"BACKLOG"},
}


class MemoryPlan:
    """Same rules as CycleTime, for unit tests only. The CLI never uses it."""

    def __init__(self) -> None:
        self.tasks: dict[str, dict[str, Any]] = {}
        self.history: list[tuple[str, str]] = []
        self._ids = itertools.count(1)
        self._lock = threading.Lock()

    def create_project(self, name: str, description: str) -> str:
        return "project-1"

    def add_task(self, title: str, description: str, deps: list[str]) -> str:
        with self._lock:
            unknown = [d for d in deps if d not in self.tasks]
            if unknown:
                raise PlanError(f"unknown dependency {unknown}")
            ident = f"task-{next(self._ids)}"
            self.tasks[ident] = {"id": ident, "title": title, "description": description,
                                 "status": "TODO", "dependencies": list(deps), "assigneeId": None}
            return ident

    def claim_next(self, project_id: str, worker: str) -> dict[str, Any] | None:
        with self._lock:
            def dependents(ident: str, seen: set[str]) -> set[str]:
                for other in self.tasks.values():
                    if ident in other["dependencies"] and other["id"] not in seen:
                        seen.add(other["id"])
                        dependents(other["id"], seen)
                return seen

            ready = [t for t in self.tasks.values() if t["status"] in ("BACKLOG", "TODO")
                     and all(self.tasks[d]["status"] == "DONE" for d in t["dependencies"])]
            if not ready:
                return None
            ready.sort(key=lambda t: -len(dependents(t["id"], set())))  # stable: oldest first
            task = ready[0]
            task.update(status="IN_PROGRESS", assigneeId=worker)
            self.history.append((task["id"], "IN_PROGRESS"))
            return dict(task)

    def set_status(self, task_id: str, status: str) -> None:
        with self._lock:
            task = self.tasks[task_id]
            if status not in _ALLOWED[task["status"]]:      # setting the same status again is an error too
                raise PlanError(f"illegal transition {task['status']} -> {status}")
            task["status"] = status
            self.history.append((task_id, status))

    def snapshot(self, project_id: str) -> list[dict[str, Any]]:
        with self._lock:
            return [dict(t) for t in self.tasks.values()]
