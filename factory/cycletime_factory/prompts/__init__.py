"""Prompts live in this directory as files; `$name` marks what is filled in."""
from __future__ import annotations

from pathlib import Path
from string import Template


def render(name: str, /, **values: object) -> str:
    text = Path(__file__).with_name(f"{name}.md").read_text(encoding="utf-8")
    return Template(text).substitute({k: str(v) for k, v in values.items()})
