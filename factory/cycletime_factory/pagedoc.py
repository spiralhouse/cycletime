"""Turns a run directory into the two documents the page reads, each within the page database's size limit.

    python3 -m cycletime_factory.pagedoc RUN_DIR OUT_DIR   # writes run.json and, once finished, files.json
"""
from __future__ import annotations

import json
import sys
from pathlib import Path
from typing import Any

LIMIT = 220_000          # bytes; the database allows 256 KiB a document
EVENTS = 40


def _size(doc: Any) -> int:
    return len(json.dumps(doc, ensure_ascii=False).encode())


def _short(text: str, limit: int) -> str:
    return text if len(text) <= limit else text[:limit] + "\n… shortened"


def run_document(state: dict[str, Any]) -> dict[str, Any]:
    doc = {**state, "events": state.get("events", [])[-EVENTS:]}
    contracts, cases = state.get("contracts", []), state.get("tests", {}).get("cases", [])
    for limit in (20_000, 8_000, 3_000, 1_000, 200):
        doc["contracts"] = [{**c, "text": _short(c.get("text", ""), limit)} for c in contracts]
        doc["tests"] = {**state.get("tests", {}),
                        "cases": [{**c, "detail": _short(str(c.get("detail") or ""), limit // 10)} for c in cases]}
        if _size(doc) <= LIMIT:
            return doc
    raise ValueError("the run is too large for the page")


def files_document(program: Path) -> dict[str, Any]:
    """Text files that fit, smallest first. The page says when some are missing."""
    files: list[dict[str, str]] = []
    used = 0
    paths = [p for p in program.rglob("*") if p.is_file() and not p.is_symlink()]
    for path in sorted(paths, key=lambda p: (p.stat().st_size, str(p))):
        try:
            entry = {"path": str(path.relative_to(program)), "text": path.read_text("utf-8")}
        except UnicodeDecodeError:
            continue
        used += _size(entry) + 2
        if used > LIMIT:
            break
        files.append(entry)
    return {"files": sorted(files, key=lambda f: f["path"])}


def main(run_dir: str, out_dir: str) -> None:
    source, target = Path(run_dir), Path(out_dir)
    target.mkdir(parents=True, exist_ok=True)
    state = json.loads((source / "state.json").read_text())
    (target / "run.json").write_text(json.dumps(run_document(state), ensure_ascii=False))
    if state.get("finishedAt") and (source / "program").is_dir():
        (target / "files.json").write_text(json.dumps(files_document(source / "program"), ensure_ascii=False))
    print(state["runId"], state["phase"], f"${state['spentUsd']}")


if __name__ == "__main__":
    main(*sys.argv[1:3])
