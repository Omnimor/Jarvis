"""Segment bookkeeping: reading FFmpeg's live segment list, choosing segments for a clip, retention.

All times are wall-clock seconds (see :mod:`jarvis.core.clock`).
"""

from __future__ import annotations

import contextlib
import csv
import logging
import re
import shutil
import threading
from collections.abc import Iterable, Sequence
from dataclasses import dataclass
from pathlib import Path

log = logging.getLogger(__name__)

SESSION_PREFIX = "jarvis-session-"
OWNED_SUFFIXES = (".ts", ".csv", ".tmp", ".txt")
_INDEX_RE = re.compile(r"(\d+)\.ts$")
GAP_TOLERANCE_S = 0.25


@dataclass(frozen=True)
class Segment:
    session_id: str
    index: int
    path: Path
    start: float
    end: float

    @property
    def duration(self) -> float:
        return self.end - self.start


def parse_list_line(line: str) -> tuple[str, float, float] | None:
    """One line of the segment muxer's CSV list: ``seg_000003.ts,3.000000,4.000000``."""
    line = line.strip()
    if not line:
        return None
    try:
        row = next(csv.reader([line]))
        name, start, end = row[0], float(row[1]), float(row[2])
    except (StopIteration, IndexError, ValueError):
        log.warning("Ignoring unreadable segment list line %r", line)
        return None
    return name, start, end


def segment_index(name: str) -> int | None:
    match = _INDEX_RE.search(name)
    return int(match.group(1)) if match else None


class SegmentList:
    """Follows one recording session's CSV list as FFmpeg appends to it.

    The segment muxer reports 0.0 as the start of the very first segment of a session, so that segment
    is never used (it would make the clip start look a few seconds early).
    """

    def __init__(self, session_id: str, session_dir: Path, list_file: Path, anchor: float) -> None:
        self.session_id = session_id
        self.session_dir = session_dir
        self.list_file = list_file
        self.anchor = anchor
        self._offset = 0
        self._pending = b""
        self._first_seen = False
        self._segments: list[Segment] = []
        self._lock = threading.Lock()

    def poll(self) -> list[Segment]:
        """Read lines FFmpeg added since the last call; return the new segments."""
        try:
            with open(self.list_file, "rb") as handle:
                handle.seek(self._offset)
                data = handle.read()
        except FileNotFoundError:
            return []
        except OSError as exc:
            log.debug("Could not read %s: %s", self.list_file, exc)
            return []
        if not data:
            return []
        self._offset += len(data)
        data = self._pending + data
        *lines, self._pending = data.split(b"\n")
        added: list[Segment] = []
        for raw in lines:
            parsed = parse_list_line(raw.decode("utf-8", errors="replace"))
            if parsed is None:
                continue
            if not self._first_seen:
                self._first_seen = True
                continue
            name, start, end = parsed
            index = segment_index(name)
            if index is None or end <= start:
                continue
            added.append(
                Segment(self.session_id, index, self.session_dir / name, self.anchor + start, self.anchor + end)
            )
        if added:
            with self._lock:
                self._segments.extend(added)
        return added

    def segments(self) -> list[Segment]:
        with self._lock:
            return list(self._segments)

    def latest_end(self) -> float | None:
        with self._lock:
            return self._segments[-1].end if self._segments else None

    def earliest_start(self) -> float | None:
        with self._lock:
            return self._segments[0].start if self._segments else None

    def forget(self, removed: Iterable[Segment]) -> None:
        gone = {s.index for s in removed}
        with self._lock:
            self._segments = [s for s in self._segments if s.index not in gone]


# --------------------------------------------------------------------------- selection (pure)


@dataclass(frozen=True)
class Selection:
    segments: tuple[Segment, ...]
    video_start: float
    requested_start: float
    t_end: float
    truncated_start: bool
    truncated_end: bool

    @property
    def duration(self) -> float:
        """Length of the clip that will be written: from the first keyframe to ``t_end``."""
        return self.t_end - self.video_start

    @property
    def lead(self) -> float:
        """Extra seconds before the requested start (stream copy must start at a keyframe)."""
        return max(0.0, self.requested_start - self.video_start)


def contiguous(previous: Segment, following: Segment, tolerance: float = GAP_TOLERANCE_S) -> bool:
    return previous.session_id == following.session_id and abs(following.start - previous.end) <= tolerance


def select_segments(
    segments: Sequence[Segment], t_start: float, t_end: float, *, tolerance: float = GAP_TOLERANCE_S
) -> Selection | None:
    """Pick the segments for a clip covering ``[t_start, t_end]``.

    ``segments`` must be sorted by start time. The clip starts at the last keyframe at or before
    ``t_start`` (segments start on keyframes); if the buffer does not reach back that far, or there is a
    gap, it starts at the earliest segment that connects without gaps to the end (``truncated_start``).
    ``t_end`` is clamped to the end of the available footage (``truncated_end``).
    """
    if t_end <= t_start:
        raise ValueError("t_end must be after t_start")
    last = None
    for i in range(len(segments) - 1, -1, -1):
        if segments[i].start < t_end:
            last = i
            break
    if last is None or segments[last].end <= t_start:
        return None
    first = last
    while first > 0 and segments[first].start > t_start and contiguous(segments[first - 1], segments[first], tolerance):
        first -= 1
    end = min(t_end, segments[last].end)
    chosen = tuple(segments[first : last + 1])
    return Selection(
        segments=chosen,
        video_start=chosen[0].start,
        requested_start=t_start,
        t_end=end,
        truncated_start=chosen[0].start > t_start + 1e-6,
        truncated_end=end < t_end - 1e-3,
    )


# --------------------------------------------------------------------------- pins and retention


class PinSet:
    """Time ranges that in-flight clip jobs still need; the janitor never deletes segments inside them."""

    def __init__(self) -> None:
        self._lock = threading.Lock()
        self._pins: dict[int, tuple[float, float]] = {}
        self._next = 1

    def pin(self, start: float, end: float) -> int:
        with self._lock:
            token = self._next
            self._next += 1
            self._pins[token] = (start, end)
            return token

    def unpin(self, token: int) -> None:
        with self._lock:
            self._pins.pop(token, None)

    def covers(self, start: float, end: float) -> bool:
        with self._lock:
            return any(end > p_start and start < p_end for p_start, p_end in self._pins.values())

    def __len__(self) -> int:
        with self._lock:
            return len(self._pins)


def expired(segments: Iterable[Segment], keep_from: float, pins: PinSet) -> list[Segment]:
    """Segments that ended before ``keep_from`` and are not needed by any clip job."""
    return [s for s in segments if s.end < keep_from and not pins.covers(s.start, s.end)]


def delete_files(segments: Iterable[Segment]) -> list[Segment]:
    """Delete segment files; returns the ones that are gone (files still locked are retried later)."""
    deleted: list[Segment] = []
    for segment in segments:
        try:
            segment.path.unlink(missing_ok=True)
            deleted.append(segment)
        except OSError as exc:
            log.debug("Could not delete %s yet: %s", segment.path, exc)
    return deleted


def remove_session_dir(directory: Path) -> bool:
    """Delete a session folder: only files Jarvis creates there, then the folder if it is empty."""
    if not directory.name.startswith(SESSION_PREFIX) or not directory.is_dir():
        return False
    for child in directory.iterdir():
        if child.is_file() and child.suffix.lower() in OWNED_SUFFIXES:
            with contextlib.suppress(OSError):
                child.unlink()
    try:
        directory.rmdir()
        return True
    except OSError:
        return False


def cleanup_stale_sessions(buffer_dir: Path, keep: Iterable[str] = ()) -> int:
    """Remove session folders left behind by a previous run (e.g. after a crash or power loss)."""
    if not buffer_dir.is_dir():
        return 0
    keep_names = set(keep)
    removed = 0
    for child in buffer_dir.iterdir():
        if child.name.startswith(SESSION_PREFIX) and child.name not in keep_names and remove_session_dir(child):
            removed += 1
    return removed


def disk_free(path: Path) -> int | None:
    try:
        return shutil.disk_usage(path).free
    except OSError:
        return None
