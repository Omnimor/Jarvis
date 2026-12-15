"""Clip file names from a user template such as ``{game}_{date}_{time}``.

Tokens: ``{game}`` foreground app (friendly name), ``{date}`` 2026-12-15, ``{time}`` 21-04-05,
``{datetime}`` 2026-12-15_21-04-05, ``{length}`` 30s, ``{trigger}`` hotkey/voice/..., ``{profile}``,
``{counter}`` 1, 2, 3...  Results are sanitised for Windows (reserved names, illegal characters).
"""

from __future__ import annotations

import re
import string
from dataclasses import dataclass
from datetime import datetime
from pathlib import Path

TEMPLATE_TOKENS: frozenset[str] = frozenset(
    {"game", "date", "time", "datetime", "length", "trigger", "profile", "counter"}
)
DEFAULT_TEMPLATE = "{game}_{date}_{time}"
MAX_STEM_LENGTH = 150

_ILLEGAL = re.compile(r'[<>:"/\\|?*\x00-\x1f]')
_WHITESPACE = re.compile(r"\s+")
_RESERVED = frozenset(
    {"CON", "PRN", "AUX", "NUL"} | {f"COM{i}" for i in range(1, 10)} | {f"LPT{i}" for i in range(1, 10)}
)


@dataclass(frozen=True)
class NamingContext:
    game: str
    when: datetime
    length_s: float
    trigger: str
    profile: str = "Default"
    counter: int = 1

    def values(self) -> dict[str, str]:
        return {
            "game": self.game,
            "date": self.when.strftime("%Y-%m-%d"),
            "time": self.when.strftime("%H-%M-%S"),
            "datetime": self.when.strftime("%Y-%m-%d_%H-%M-%S"),
            "length": f"{round(self.length_s)}s",
            "trigger": self.trigger,
            "profile": self.profile,
            "counter": str(self.counter),
        }


def validate_template(template: str) -> str:
    """Return the template unchanged, or raise ``ValueError`` naming the problem."""
    if not template.strip():
        raise ValueError("The filename template is empty")
    try:
        parsed = list(string.Formatter().parse(template))
    except ValueError as exc:
        raise ValueError(f"Invalid filename template {template!r}: {exc}") from exc
    for _literal, field, spec, conversion in parsed:
        if field is None:
            continue
        if field not in TEMPLATE_TOKENS:
            allowed = ", ".join("{" + t + "}" for t in sorted(TEMPLATE_TOKENS))
            raise ValueError(f"Unknown token {{{field}}} in filename template. Allowed: {allowed}")
        if spec or conversion:
            raise ValueError(f"Formatting options are not supported in token {{{field}}}")
    return template


def render_stem(template: str, ctx: NamingContext) -> str:
    """Render ``template`` with ``ctx`` into a safe file name stem (no extension)."""
    validate_template(template)
    values = {key: sanitize_component(value) for key, value in ctx.values().items()}
    return sanitize_component(template.format(**values)) or "clip"


def sanitize_component(text: str) -> str:
    """Make ``text`` safe as a single Windows path component."""
    cleaned = _ILLEGAL.sub("_", text)
    cleaned = _WHITESPACE.sub(" ", cleaned).strip()
    cleaned = cleaned.rstrip(". ")
    if cleaned.split(".")[0].upper() in _RESERVED:
        cleaned = f"_{cleaned}"
    return cleaned[:MAX_STEM_LENGTH].rstrip(". ")


def unique_path(directory: Path, stem: str, extension: str) -> Path:
    """``directory/stem.ext``, or ``stem (2).ext``, ``stem (3).ext``... if that already exists."""
    extension = extension.lstrip(".")
    candidate = directory / f"{stem}.{extension}"
    counter = 2
    while candidate.exists() or partial_path(candidate).exists():
        candidate = directory / f"{stem} ({counter}).{extension}"
        counter += 1
    return candidate


def partial_path(path: Path) -> Path:
    """Where a clip is written before it is complete: ``name.partial.mp4`` next to ``name.mp4``."""
    return path.with_name(f"{path.stem}.partial{path.suffix}")
