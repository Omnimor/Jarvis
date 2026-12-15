"""A small thread-safe publish/subscribe bus (no Qt dependency).

Producers (recorder, scheduler, hotkeys, voice) publish typed events from their own threads. Handlers run
synchronously on the publishing thread and must be quick; the GUI subscribes through a bridge that
re-emits events as queued Qt signals on the main thread.
"""

from __future__ import annotations

import logging
import threading
from collections.abc import Callable
from dataclasses import dataclass
from enum import StrEnum
from pathlib import Path
from typing import Any, TypeVar

log = logging.getLogger(__name__)


class Severity(StrEnum):
    INFO = "info"
    WARNING = "warning"
    ERROR = "error"


@dataclass(frozen=True)
class Event:
    """Base class for all events."""


@dataclass(frozen=True)
class Notice(Event):
    """Something the user should be told about (shown as a toast/console line)."""

    severity: Severity
    message: str
    hint: str | None = None


@dataclass(frozen=True)
class RecorderStateChanged(Event):
    state: str
    detail: str = ""


@dataclass(frozen=True)
class ClipQueued(Event):
    job_id: int
    source: str
    clip_seconds: float


@dataclass(frozen=True)
class ClipSaved(Event):
    job_id: int
    path: Path
    duration: float
    source: str
    truncated: bool = False


@dataclass(frozen=True)
class ClipFailed(Event):
    job_id: int
    source: str
    reason: str


@dataclass(frozen=True)
class TriggerIgnored(Event):
    source: str
    reason: str


E = TypeVar("E", bound=Event)


class EventBus:
    def __init__(self) -> None:
        self._lock = threading.Lock()
        self._handlers: dict[type[Event], list[Callable[[Any], None]]] = {}

    def subscribe(self, event_type: type[E], handler: Callable[[E], None]) -> Callable[[], None]:
        """Register ``handler`` for ``event_type`` (and its subclasses). Returns an unsubscribe function."""
        with self._lock:
            self._handlers.setdefault(event_type, []).append(handler)

        def unsubscribe() -> None:
            with self._lock:
                handlers = self._handlers.get(event_type, [])
                if handler in handlers:
                    handlers.remove(handler)

        return unsubscribe

    def publish(self, event: Event) -> None:
        with self._lock:
            matching = [
                handler
                for event_type, handlers in self._handlers.items()
                if isinstance(event, event_type)
                for handler in handlers
            ]
        for handler in matching:
            try:
                handler(event)
            except Exception:  # a broken subscriber must never break the publisher
                log.exception("Event handler %r failed for %r", handler, event)
