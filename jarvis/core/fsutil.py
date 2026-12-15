"""File helpers that behave well on Windows (antivirus and indexers briefly lock freshly written files)."""

from __future__ import annotations

import contextlib
import os
import time
from collections.abc import Callable
from pathlib import Path
from typing import TypeVar

T = TypeVar("T")

_RETRIES = 10


def retry_on_lock(action: Callable[[], T], *, retries: int = _RETRIES, delay_s: float = 0.05) -> T:
    """Run ``action``, retrying on ``PermissionError`` (Windows sharing violations are usually transient)."""
    for attempt in range(retries):
        try:
            return action()
        except PermissionError:
            if attempt == retries - 1:
                raise
            time.sleep(delay_s * (attempt + 1))
    raise AssertionError("unreachable")  # pragma: no cover


def atomic_write_text(path: Path, text: str) -> None:
    """Write ``text`` to ``path`` so readers see either the old or the new content, never a partial file."""
    path.parent.mkdir(parents=True, exist_ok=True)
    tmp = path.with_name(f".{path.name}.{os.getpid()}.tmp")
    try:
        with open(tmp, "w", encoding="utf-8", newline="\n") as handle:
            handle.write(text)
            handle.flush()
            os.fsync(handle.fileno())
        retry_on_lock(lambda: os.replace(tmp, path))
    finally:
        with contextlib.suppress(OSError):
            tmp.unlink(missing_ok=True)


def read_text(path: Path) -> str:
    """Read a UTF-8 text file (a byte-order mark, as Notepad writes it, is accepted)."""
    data = retry_on_lock(path.read_bytes)
    return data.decode("utf-8-sig")


def timestamp_suffix() -> str:
    return time.strftime("%Y%m%d-%H%M%S")


def backup_copy(path: Path, label: str) -> Path:
    """Copy ``config.json`` to ``config.<label>-<timestamp>.json`` next to it and return the copy's path."""
    target = path.with_name(f"{path.stem}.{label}-{timestamp_suffix()}{path.suffix}")
    counter = 2
    while target.exists():
        target = path.with_name(f"{path.stem}.{label}-{timestamp_suffix()}-{counter}{path.suffix}")
        counter += 1
    target.write_bytes(retry_on_lock(path.read_bytes))
    return target


def dir_size(path: Path) -> int:
    """Total size in bytes of the files directly inside ``path`` (0 if it does not exist)."""
    total = 0
    try:
        with os.scandir(path) as entries:
            for entry in entries:
                with contextlib.suppress(OSError):
                    if entry.is_file(follow_symlinks=False):
                        total += entry.stat(follow_symlinks=False).st_size
    except FileNotFoundError:
        return 0
    return total


def free_disk_bytes(path: Path) -> int | None:
    """Free space on the drive holding ``path`` (or its nearest existing parent)."""
    import shutil

    probe = path
    while not probe.exists():
        if probe.parent == probe:
            return None
        probe = probe.parent
    try:
        return shutil.disk_usage(probe).free
    except OSError:
        return None
