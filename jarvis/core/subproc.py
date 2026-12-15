"""Running helper processes (ffmpeg/ffprobe) without flashing console windows on Windows."""

from __future__ import annotations

import subprocess
import sys
from collections.abc import Sequence
from pathlib import Path

PRIORITY_NAMES = ("below_normal", "normal", "above_normal", "high")


def creation_flags(priority: str | None = None) -> int:
    """``creationflags`` for ``subprocess.Popen``: hidden console window plus a priority class."""
    if sys.platform != "win32":
        return 0
    flags: int = subprocess.CREATE_NO_WINDOW
    if priority == "below_normal":
        flags |= subprocess.BELOW_NORMAL_PRIORITY_CLASS
    elif priority == "above_normal":
        flags |= subprocess.ABOVE_NORMAL_PRIORITY_CLASS
    elif priority == "high":
        flags |= subprocess.HIGH_PRIORITY_CLASS
    elif priority == "normal":
        flags |= subprocess.NORMAL_PRIORITY_CLASS
    return flags


def run_hidden(
    argv: Sequence[str | Path],
    *,
    timeout: float,
    priority: str | None = None,
    cwd: Path | None = None,
) -> subprocess.CompletedProcess[str]:
    """Run a short-lived command and capture its output as text (UTF-8, errors replaced)."""
    return subprocess.run(
        [str(a) for a in argv],
        stdin=subprocess.DEVNULL,
        capture_output=True,
        text=True,
        encoding="utf-8",
        errors="replace",
        timeout=timeout,
        cwd=cwd,
        creationflags=creation_flags(priority),
        check=False,
    )
