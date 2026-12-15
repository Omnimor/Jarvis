"""Clocks.

All media timestamps in Jarvis are *wall-clock seconds* (Unix epoch, as float). That is the clock
FFmpeg's ``av_gettime()`` reads when it re-stamps captured frames (``-use_wallclock_as_timestamps``),
so video segments and audio chunks land on one shared timeline.

On Windows we read ``GetSystemTimePreciseAsFileTime`` (sub-microsecond) instead of relying on
``time.time()``, which only became precise on Windows in Python 3.13.
"""

from __future__ import annotations

import ctypes
import sys
import threading
import time
from collections.abc import Callable

_FILETIME_UNIX_EPOCH = 116_444_736_000_000_000  # 100 ns ticks between 1601-01-01 and 1970-01-01


def _make_wall_time() -> Callable[[], float]:
    if sys.platform == "win32":
        try:
            kernel32 = ctypes.WinDLL("kernel32")
            precise = kernel32.GetSystemTimePreciseAsFileTime
            precise.argtypes = [ctypes.POINTER(ctypes.c_uint64)]
            precise.restype = None

            def wall_time_windows() -> float:
                ticks = ctypes.c_uint64()
                precise(ctypes.byref(ticks))
                return (ticks.value - _FILETIME_UNIX_EPOCH) / 10_000_000

            return wall_time_windows
        except (AttributeError, OSError):  # pre-Windows 8: fall back to time.time()
            pass
    return time.time


wall_time: Callable[[], float] = _make_wall_time()
"""Current wall-clock time in seconds since the Unix epoch (high resolution)."""


def monotonic() -> float:
    """Monotonic clock for measuring intervals (never jumps)."""
    return time.perf_counter()


class ClockJumpDetector:
    """Detects sudden steps of the wall clock (e.g. an NTP correction) relative to the monotonic clock.

    A step would misalign video (stamped by FFmpeg) and audio (stamped by Jarvis) that straddle it, so the
    recorder starts a fresh session when this reports a jump.
    """

    def __init__(
        self,
        threshold_s: float = 0.25,
        wall: Callable[[], float] = wall_time,
        mono: Callable[[], float] = monotonic,
    ) -> None:
        self._threshold = threshold_s
        self._wall = wall
        self._mono = mono
        self._lock = threading.Lock()
        self._offset = wall() - mono()

    def check(self) -> float | None:
        """Return the size of a jump (seconds, signed) since the last check, or ``None``."""
        with self._lock:
            offset = self._wall() - self._mono()
            delta = offset - self._offset
            self._offset = offset
        return delta if abs(delta) >= self._threshold else None
