"""`state.json` and `events.jsonl`: what a run is doing, readable at any time."""
from __future__ import annotations

import copy
import json
import os
import sys
import threading
from datetime import datetime, timezone
from pathlib import Path
from typing import Any

MAX_EVENTS_IN_STATE = 500


def now() -> str:
    return datetime.now(timezone.utc).strftime("%Y-%m-%dT%H:%M:%SZ")


class State:
    def __init__(self, directory: Path, initial: dict[str, Any], echo: bool = False):
        directory.mkdir(parents=True, exist_ok=True)
        self.path = directory / "state.json"
        self.events_path = directory / "events.jsonl"
        self.echo = echo
        self._lock = threading.RLock()
        self.data: dict[str, Any] = {**initial, "events": [], "startedAt": now(), "finishedAt": None}
        self._write()

    def emit(self, kind: str, text: str, **changes: Any) -> None:
        with self._lock:
            event = {"t": now(), "kind": kind, "text": text}
            self.data.update(changes)
            self.data["events"] = (self.data["events"] + [event])[-MAX_EVENTS_IN_STATE:]
            with self.events_path.open("a", encoding="utf-8") as f:
                f.write(json.dumps(event) + "\n")
            self._write()
            if self.echo:
                print(f"{event['t']} {kind}: {text}", file=sys.stderr, flush=True)

    def part(self, part_id: str, **fields: Any) -> None:
        with self._lock:
            for part in self.data.get("parts", []):
                if part["id"] == part_id:
                    part.update(fields)
            self._write()

    def update(self, **changes: Any) -> None:
        with self._lock:
            self.data.update(changes)
            self._write()

    def snapshot(self) -> dict[str, Any]:
        with self._lock:
            return copy.deepcopy(self.data)

    def _write(self) -> None:
        self.data["updatedAt"] = now()
        tmp = self.path.with_suffix(".json.tmp")
        tmp.write_text(json.dumps(self.data, indent=1), encoding="utf-8")
        os.replace(tmp, self.path)
