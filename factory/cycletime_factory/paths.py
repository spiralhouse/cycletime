"""Checks for relative paths that come from model output or from agent-written trees."""
from __future__ import annotations

import re

_CONTROL = re.compile(r"[\x00-\x1f\x7f\\]")


def path_error(path: object) -> str | None:
    """Why `path` is not a plain relative file path (a trailing `/` marks a directory), or None."""
    if not isinstance(path, str) or not path:
        return "path is empty"
    if len(path) > 240:
        return "path is too long"
    if _CONTROL.search(path):
        return "path has control characters or backslashes"
    if path.startswith("/") or path.startswith("~"):
        return "path must be relative"
    parts = path[:-1].split("/") if path.endswith("/") else path.split("/")
    for part in parts:
        if part in ("", ".", ".."):
            return "path must not contain empty, `.` or `..` components"
        if part.lower() == ".git":
            return "path must not be inside .git"
        if part.startswith("-"):
            return "path components must not start with `-`"
    return None


def overlaps(a: str, b: str) -> bool:
    """True when two ownership entries (exact path or `dir/` prefix) can name the same file."""
    a_base, b_base = a.rstrip("/"), b.rstrip("/")
    return a_base == b_base or a_base.startswith(b_base + "/") or b_base.startswith(a_base + "/")


def owned(path: str, owns: list[str] | tuple[str, ...]) -> bool:
    return any(path.startswith(o) if o.endswith("/") else path == o for o in owns)
