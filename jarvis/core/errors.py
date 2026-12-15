"""Exception types. Every error carries a message that is safe to show to the user, plus an optional hint."""

from __future__ import annotations


class JarvisError(Exception):
    """Base class for errors Jarvis reports to the user instead of crashing."""

    def __init__(self, message: str, *, hint: str | None = None) -> None:
        super().__init__(message)
        self.hint = hint

    @property
    def user_message(self) -> str:
        return f"{self}\n{self.hint}" if self.hint else str(self)


class ConfigError(JarvisError):
    """The configuration could not be read or written."""


class FFmpegNotFoundError(JarvisError):
    """No usable FFmpeg executable was found."""


class FFmpegError(JarvisError):
    """FFmpeg failed (bad arguments, missing feature, crashed)."""


class RecorderError(JarvisError):
    """The replay buffer could not be started or kept running."""


class ExportError(JarvisError):
    """A clip could not be written."""


class HotkeyError(JarvisError):
    """A global hotkey could not be registered."""


class HotkeyParseError(HotkeyError, ValueError):
    """A hotkey string such as ``Ctrl+Alt+F8`` is malformed."""


class HotkeyConflictError(HotkeyError):
    """The hotkey is already taken (by another Jarvis action or another application)."""
