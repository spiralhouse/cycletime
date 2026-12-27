"""Shared data types. See CONTRACTS.md: change the contract there first."""
from __future__ import annotations

from dataclasses import dataclass, field
from pathlib import Path
from typing import Any, Protocol


@dataclass(frozen=True)
class AgentTask:
    role: str                       # architect | tester | worker | integrator | solo
    prompt: str
    workdir: Path                   # mounted read-write at /work in the box
    image: str
    model: str
    budget_usd: float
    timeout_s: int = 3600
    schema: dict[str, Any] | None = None  # JSON Schema for a structured answer
    readonly: tuple[str, ...] = ()        # paths under workdir the agent may not write
    system: str = ""                      # system prompt; empty keeps the runner's default
    tools: bool = True                    # False: answer only, no box and no container
    can_dispute: bool = False             # offer `dispute_test`


@dataclass
class AgentResult:
    ok: bool
    text: str = ""
    data: Any = None
    cost_usd: float = 0.0
    seconds: float = 0.0
    turns: int = 0
    error: str | None = None
    change_requests: list[dict[str, str]] = field(default_factory=list)


class Runner(Protocol):
    def run(self, task: AgentTask) -> AgentResult: ...


@dataclass
class Part:
    id: str
    title: str
    description: str
    owns: list[str]
    deps: list[str] = field(default_factory=list)
    issue_id: str = ""


@dataclass
class Blueprint:
    title: str
    image: str
    build_command: str
    run_command: str
    contracts: list[dict[str, str]]   # {path, text}
    scaffold: list[dict[str, str]]    # {path, text}
    parts: list[Part]


@dataclass
class JoinResult:
    ok: bool
    commit: str = ""
    conflicts: list[str] = field(default_factory=list)
    rejected: list[str] = field(default_factory=list)
