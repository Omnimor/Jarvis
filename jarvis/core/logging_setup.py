"""Logging: a rotating ``jarvis.log`` plus separate rotating FFmpeg logs, and hooks so no exception is silent."""

from __future__ import annotations

import logging
import logging.handlers
import sys
import threading
from collections.abc import Callable
from pathlib import Path
from types import TracebackType

LOG_FORMAT = "%(asctime)s.%(msecs)03d %(levelname)-7s [%(threadName)s] %(name)s: %(message)s"
DATE_FORMAT = "%Y-%m-%d %H:%M:%S"
CONSOLE_FORMAT = "%(levelname)s: %(message)s"
MAX_BYTES = 5 * 1024 * 1024
BACKUP_COUNT = 5

_MARKER = "_jarvis_handler"

# ``log.warning(..., extra=SHOWN_TO_USER)``: the user is told about this another way (a Notice event,
# printed by the CLI and later shown by the tray app), so the console log handler skips it.
SHOWN_TO_USER = {"jarvis_shown_to_user": True}


def _not_shown_to_user(record: logging.LogRecord) -> bool:
    return not getattr(record, "jarvis_shown_to_user", False)


def _tag(handler: logging.Handler) -> logging.Handler:
    setattr(handler, _MARKER, True)
    return handler


def setup_logging(
    logs_dir: Path | None,
    level: str = "INFO",
    *,
    console: bool = True,
    console_level: str = "WARNING",
) -> Path | None:
    """Configure the root logger. Safe to call more than once (replaces Jarvis' own handlers).

    Returns the path of the main log file, or ``None`` when file logging is disabled.
    """
    root = logging.getLogger()
    root.setLevel(logging.DEBUG)
    for handler in list(root.handlers):
        if getattr(handler, _MARKER, False):
            root.removeHandler(handler)
            handler.close()

    log_file: Path | None = None
    if logs_dir is not None:
        logs_dir.mkdir(parents=True, exist_ok=True)
        log_file = logs_dir / "jarvis.log"
        file_handler = logging.handlers.RotatingFileHandler(
            log_file, maxBytes=MAX_BYTES, backupCount=BACKUP_COUNT, encoding="utf-8", delay=True
        )
        file_handler.setLevel(_level(level))
        file_handler.setFormatter(logging.Formatter(LOG_FORMAT, DATE_FORMAT))
        root.addHandler(_tag(file_handler))

    if console:
        stream_handler = logging.StreamHandler(sys.stderr)
        stream_handler.setLevel(_level(console_level))
        stream_handler.setFormatter(logging.Formatter(CONSOLE_FORMAT))
        stream_handler.addFilter(_not_shown_to_user)
        root.addHandler(_tag(stream_handler))
    return log_file


def set_file_level(level: str) -> None:
    for handler in logging.getLogger().handlers:
        if getattr(handler, _MARKER, False) and isinstance(handler, logging.handlers.RotatingFileHandler):
            handler.setLevel(_level(level))


def ffmpeg_logger(logs_dir: Path | None, name: str) -> logging.Logger:
    """Logger whose records go only to ``ffmpeg-<name>.log`` (FFmpeg stderr is verbose)."""
    logger = logging.getLogger(f"jarvis.ffmpeg.{name}")
    logger.setLevel(logging.DEBUG)
    logger.propagate = False
    if logs_dir is not None and not any(getattr(h, _MARKER, False) for h in logger.handlers):
        logs_dir.mkdir(parents=True, exist_ok=True)
        handler = logging.handlers.RotatingFileHandler(
            logs_dir / f"ffmpeg-{name}.log",
            maxBytes=MAX_BYTES,
            backupCount=2,
            encoding="utf-8",
            delay=True,
        )
        handler.setFormatter(logging.Formatter("%(asctime)s.%(msecs)03d %(message)s", DATE_FORMAT))
        logger.addHandler(_tag(handler))
    return logger


def install_exception_hooks(on_error: Callable[[str], None] | None = None) -> None:
    """Log every uncaught exception (main thread and worker threads) and optionally tell the user."""
    log = logging.getLogger("jarvis.crash")

    def report(exc_type: type[BaseException], exc: BaseException, tb: TracebackType | None, where: str) -> None:
        if issubclass(exc_type, KeyboardInterrupt):
            return
        log.critical("Unhandled exception in %s", where, exc_info=(exc_type, exc, tb))
        if on_error is not None:
            try:
                on_error(f"Unexpected error in {where}: {exc}")
            except Exception:
                log.exception("Error callback failed")

    def excepthook(exc_type: type[BaseException], exc: BaseException, tb: TracebackType | None) -> None:
        if issubclass(exc_type, KeyboardInterrupt):
            sys.__excepthook__(exc_type, exc, tb)
            return
        report(exc_type, exc, tb, "main thread")

    def thread_excepthook(args: threading.ExceptHookArgs) -> None:
        if args.exc_value is None:
            return
        name = args.thread.name if args.thread is not None else "unknown thread"
        report(args.exc_type, args.exc_value, args.exc_traceback, f"thread {name!r}")

    sys.excepthook = excepthook
    threading.excepthook = thread_excepthook


def _level(name: str) -> int:
    value = logging.getLevelName(name.upper())
    return value if isinstance(value, int) else logging.INFO
