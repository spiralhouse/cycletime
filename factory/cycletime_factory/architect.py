"""Turns a brief into a checked Blueprint: contracts, scaffold and parts."""
from __future__ import annotations

import re
from typing import Any, Callable

from .paths import overlaps, owned, path_error
from .prompts import render
from .types import AgentResult, Blueprint, Part

MAX_ROUNDS = 3
ACCEPTANCE_DIR = "tests/acceptance/"
MAX_FILE_CHARS = 200_000
_ID = re.compile(r"^[a-z0-9][a-z0-9_-]{0,39}$")
RESERVED_IDS = {"integrator", "repair"}      # used by the factory's own branches
ENVIRONMENTS = {
    "cycletime-box:1": "Ubuntu 24.04 with python3 3.12, node 18, go 1.22, gcc/g++ 13, make, sqlite3, git, jq, bash.",
}

_FILES = {"type": "array", "items": {"type": "object", "required": ["path", "text"], "properties": {
    "path": {"type": "string"}, "text": {"type": "string"}}}}
SCHEMA: dict[str, Any] = {
    "type": "object",
    "required": ["title", "image", "buildCommand", "runCommand", "contracts", "scaffold", "parts"],
    "properties": {
        "title": {"type": "string"}, "image": {"type": "string"},
        "buildCommand": {"type": "string"}, "runCommand": {"type": "string"},
        "contracts": _FILES, "scaffold": _FILES,
        "parts": {"type": "array", "items": {
            "type": "object", "required": ["id", "title", "description", "owns", "deps"],
            "properties": {"id": {"type": "string"}, "title": {"type": "string"},
                           "description": {"type": "string"},
                           "owns": {"type": "array", "items": {"type": "string"}},
                           "deps": {"type": "array", "items": {"type": "string"}}}}},
    },
}


class ArchitectError(RuntimeError):
    pass


def validate(data: Any, image: str, max_parts: int) -> list[str]:
    """Every reason the blueprint cannot be used; empty when it can."""
    errors: list[str] = []
    if not isinstance(data, dict):
        return ["the answer is not an object"]
    for key in SCHEMA["required"]:
        if key not in data:
            errors.append(f"`{key}` is missing")
    if errors:
        return errors
    if not isinstance(data["title"], str) or not data["title"].strip():
        errors.append("`title` is empty")
    if data["image"] != image:
        errors.append(f"`image` must be `{image}`")
    for key in ("buildCommand", "runCommand"):
        if not isinstance(data[key], str) or "\0" in data[key]:
            errors.append(f"`{key}` must be a string")
    if isinstance(data["runCommand"], str) and not data["runCommand"].strip():
        errors.append("`runCommand` is empty")

    files: list[str] = []
    for key in ("contracts", "scaffold"):
        entries = data[key]
        if not isinstance(entries, list) or not all(
                isinstance(e, dict) and isinstance(e.get("path"), str) and isinstance(e.get("text"), str)
                for e in entries):
            errors.append(f"`{key}` must be a list of {{path, text}}")
            continue
        for entry in entries:
            path = entry["path"]
            problem = path_error(path) or ("is a directory" if path.endswith("/") else None)
            if problem:
                errors.append(f"{key} path {path!r}: {problem}")
                continue
            if len(entry["text"]) > MAX_FILE_CHARS:
                errors.append(f"{path} is too large")
            if key == "contracts" and not path.startswith("contracts/"):
                errors.append(f"contract {path!r} must be under contracts/")
            if key == "scaffold" and (path.startswith("contracts/") or path.startswith(ACCEPTANCE_DIR)):
                errors.append(f"scaffold must not write {path!r}")
            files.append(path)
    if isinstance(data["contracts"], list) and not data["contracts"]:
        errors.append("at least one contract file is needed")
    for i, path in enumerate(files):
        for other in files[i + 1:]:
            if overlaps(path, other):
                errors.append(f"files {path!r} and {other!r} collide")

    parts = data["parts"]
    if not isinstance(parts, list) or not parts:
        return errors + ["`parts` must be a non-empty list"]
    if len(parts) > max_parts:
        errors.append(f"{len(parts)} parts; at most {max_parts} are allowed")
    ids: list[str] = []
    claims: list[tuple[str, str]] = []
    for part in parts:
        if not (isinstance(part, dict) and isinstance(part.get("id"), str) and _ID.match(part["id"])):
            errors.append("every part needs an `id` of lower-case letters, digits, `-` or `_`")
            continue
        ident = part["id"]
        if ident in RESERVED_IDS:
            errors.append(f"part id {ident!r} is reserved")
        if ident in ids:
            errors.append(f"part id {ident!r} is used twice")
        ids.append(ident)
        if not isinstance(part.get("title"), str) or not isinstance(part.get("description"), str):
            errors.append(f"part {ident}: `title` and `description` must be text")
        owns = part.get("owns")
        if not isinstance(owns, list) or not owns:
            errors.append(f"part {ident}: `owns` is empty")
            continue
        for entry in owns:
            problem = path_error(entry)
            if problem:
                errors.append(f"part {ident} owns {entry!r}: {problem}")
                continue
            if any(overlaps(entry, shared) for shared in ("contracts/", ACCEPTANCE_DIR)):
                errors.append(f"part {ident} must not own {entry!r} (contracts and acceptance tests are fixed)")
            for path in files:
                if owned(path, [entry]) or path.startswith(entry.rstrip("/") + "/") or entry.startswith(path + "/"):
                    errors.append(f"part {ident} owns {entry!r} which touches the shared file {path!r}")
            for other_entry, other in claims:
                if other != ident and overlaps(entry, other_entry):
                    errors.append(f"parts {other} and {ident} both own {entry!r}")
            claims.append((entry, ident))
    if errors:
        return errors

    deps: dict[str, list[str]] = {}
    for part in parts:
        listed = part.get("deps", [])
        if not isinstance(listed, list) or not all(isinstance(d, str) for d in listed):
            errors.append(f"part {part['id']}: `deps` must be a list of part ids")
            continue
        for dep in listed:
            if dep not in ids or dep == part["id"]:
                errors.append(f"part {part['id']}: unknown dependency {dep!r}")
        deps[part["id"]] = [d for d in listed if d in ids and d != part["id"]]
    if not errors and topological(deps) is None:
        errors.append("`deps` contain a cycle")
    return errors


def topological(deps: dict[str, list[str]]) -> list[str] | None:
    """Ids with every dependency before its dependents, or None if there is a cycle."""
    order: list[str] = []
    done: set[str] = set()
    while len(order) < len(deps):
        ready = [k for k, v in deps.items() if k not in done and all(d in done for d in v)]
        if not ready:
            return None
        order += ready
        done.update(ready)
    return order


def to_blueprint(data: dict[str, Any]) -> Blueprint:
    return Blueprint(
        title=data["title"].strip()[:200], image=data["image"], build_command=data["buildCommand"].strip(),
        run_command=data["runCommand"].strip(), contracts=data["contracts"], scaffold=data["scaffold"],
        parts=[Part(p["id"], p["title"], p["description"], list(dict.fromkeys(p["owns"])),
                    list(dict.fromkeys(p.get("deps", [])))) for p in data["parts"]])


def design(ask: Callable[[str, dict[str, Any]], AgentResult], brief: str, image: str, max_parts: int,
           note: Callable[[str], None] = lambda text: None, extra: str = "") -> Blueprint:
    """Ask for a blueprint, sending validation errors back, at most `MAX_ROUNDS` times."""
    errors: list[str] = []
    for round_no in range(1, MAX_ROUNDS + 1):
        feedback = ""
        if errors:
            feedback = ("\n# Your previous answer was rejected\nFix these and return the whole answer again:\n"
                        + "\n".join(f"- {e}" for e in errors[:30]))
        prompt = render("architect", brief=brief, image=image,
                        environment=ENVIRONMENTS.get(image, f"the image `{image}`"),
                        max_parts=max_parts, errors=feedback) + extra
        result = ask(prompt, SCHEMA)
        if result.data is None:
            errors = [result.error or "no structured answer"]
        else:
            errors = validate(result.data, image, max_parts)
            if not errors:
                return to_blueprint(result.data)
        note(f"blueprint round {round_no} rejected: " + "; ".join(errors[:5]))
    raise ArchitectError("no usable blueprint after %d rounds: %s" % (MAX_ROUNDS, "; ".join(errors[:5])))
