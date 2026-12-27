"""`python -m cycletime_factory run brief.md --out DIR --budget USD --agents N --model M`"""
from __future__ import annotations

import argparse
import signal
import sys
import uuid
from pathlib import Path

from .box import Limits
from .images import BOX_IMAGE, ensure_image
from .orchestrate import MAX_AGENTS, Factory
from .plan import CycleTimePlan, PlanError
from .runner import ClaudeRunner
from .server import PrivateServer

MAX_BRIEF_BYTES = 40_000


def parser() -> argparse.ArgumentParser:
    top = argparse.ArgumentParser(prog="python -m cycletime_factory")
    commands = top.add_subparsers(dest="command", required=True)
    run = commands.add_parser("run", help="turn a brief into a tested program")
    run.add_argument("brief", type=Path)
    run.add_argument("--out", type=Path, required=True, help="new or empty directory for the result")
    run.add_argument("--budget", type=float, required=True, help="hard spending limit in US dollars")
    run.add_argument("--agents", type=int, default=8, help=f"agents at once, up to {MAX_AGENTS}")
    run.add_argument("--model", required=True)
    run.add_argument("--image", default=BOX_IMAGE)
    run.add_argument("--effort", default="", choices=["", "low", "medium", "high", "xhigh", "max"])
    run.add_argument("--cycletime-url", help="use this CycleTime MCP URL instead of starting a private server")
    run.add_argument("--quiet", action="store_true")
    return top


def _stop(signum: int, frame: object) -> None:
    # later signals are ignored so that cleanup finishes
    signal.signal(signal.SIGTERM, signal.SIG_IGN)
    signal.signal(signal.SIGINT, signal.SIG_IGN)
    raise KeyboardInterrupt


def main(argv: list[str] | None = None) -> int:
    args = parser().parse_args(argv)
    try:
        if args.brief.stat().st_size > MAX_BRIEF_BYTES:
            raise ValueError("the brief is longer than one page (40,000 bytes at most)")
        brief = args.brief.read_text(encoding="utf-8")
        if not brief.strip():
            raise ValueError("the brief is empty")
        if not 0 < args.budget < float("inf"):
            raise ValueError("--budget must be a positive number")
        if not 1 <= args.agents <= MAX_AGENTS:
            raise ValueError(f"--agents must be between 1 and {MAX_AGENTS}")
        out = args.out.resolve()
        if ":" in str(out):
            raise ValueError("--out must not contain `:`")
        if out.exists() and any(out.iterdir()):
            raise ValueError(f"{out} is not empty")
        ensure_image(args.image)
    except (OSError, ValueError, RuntimeError) as exc:
        print(f"error: {exc}", file=sys.stderr)
        return 2

    signal.signal(signal.SIGTERM, _stop)
    signal.signal(signal.SIGINT, _stop)
    run_id = uuid.uuid4().hex[:12]
    server = None
    try:
        url = args.cycletime_url
        if not url:
            server = PrivateServer(out / ".factory" / "server")
            url = server.start()
        limits = Limits.for_host()
        runner = ClaudeRunner(run_id, out / ".factory" / "slots", limits, effort=args.effort)
        factory = Factory(brief, out, args.budget, args.agents, args.model, runner, CycleTimePlan(url),
                          image=args.image, run_id=run_id, limits=limits, echo=not args.quiet)
        state = factory.run()
    except PlanError as exc:
        print(f"error: {exc}", file=sys.stderr)
        return 2
    except KeyboardInterrupt:
        print("stopped", file=sys.stderr)
        return 130
    finally:
        if server:
            server.stop()
    tests = state["tests"]
    print(f"{'SOLVED' if state['result']['solved'] else 'NOT SOLVED'}: {tests['passed']}/{tests['total']} "
          f"acceptance cases, ${state['spentUsd']:.4f}, program in {out / 'program'}")
    return 0 if state["result"]["solved"] else 1
