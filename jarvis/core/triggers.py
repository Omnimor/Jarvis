"""Clip triggers and the cooldown gate shared by every trigger source (hotkeys, voice, tray, console)."""

from __future__ import annotations

import threading
from collections.abc import Callable
from dataclasses import dataclass
from enum import StrEnum

from jarvis.core.clock import monotonic


class TriggerSource(StrEnum):
    HOTKEY = "hotkey"
    HOTKEY_ALT = "hotkey-alt"
    VOICE = "voice"
    TRAY = "tray"
    CONSOLE = "console"
    AUTO = "auto"


@dataclass(frozen=True)
class MuteSpan:
    """A wall-clock interval to silence in the microphone track (e.g. where the trigger phrase was spoken)."""

    start: float
    end: float


@dataclass(frozen=True)
class TriggerRequest:
    """A request to save the last ``clip_seconds`` seconds, ending at wall-clock time ``t_trigger``.

    For voice triggers ``t_trigger`` is the end of the spoken phrase (not the later detection time), so the
    clip ends exactly where the user finished speaking (plus any post-trigger time).
    """

    source: TriggerSource
    clip_seconds: float
    t_trigger: float
    phrase: str | None = None
    mute_spans: tuple[MuteSpan, ...] = ()


@dataclass(frozen=True)
class GateDecision:
    accepted: bool
    reason: str = ""
    retry_in: float = 0.0


class TriggerGate:
    """Rejects triggers that arrive within ``cooldown_s`` of the last accepted one.

    This de-duplicates e.g. a hotkey press and a spoken phrase for the same moment, and keyboard bounce.
    """

    def __init__(self, cooldown_s: float, clock: Callable[[], float] = monotonic) -> None:
        if cooldown_s < 0:
            raise ValueError("cooldown must be >= 0")
        self._cooldown = cooldown_s
        self._clock = clock
        self._lock = threading.Lock()
        self._last_accepted: float | None = None

    @property
    def cooldown_s(self) -> float:
        return self._cooldown

    @cooldown_s.setter
    def cooldown_s(self, value: float) -> None:
        if value < 0:
            raise ValueError("cooldown must be >= 0")
        with self._lock:
            self._cooldown = value

    def try_accept(self) -> GateDecision:
        with self._lock:
            now = self._clock()
            if self._last_accepted is not None:
                elapsed = now - self._last_accepted
                if elapsed < self._cooldown:
                    remaining = self._cooldown - elapsed
                    return GateDecision(False, f"cooldown active ({remaining:.1f} s left)", remaining)
            self._last_accepted = now
            return GateDecision(True)

    def reset(self) -> None:
        with self._lock:
            self._last_accepted = None
