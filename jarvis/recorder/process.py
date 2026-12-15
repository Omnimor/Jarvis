"""Running a long-lived FFmpeg child process: progress parsing, stderr logging, graceful stop."""

from __future__ import annotations

import collections
import contextlib
import logging
import subprocess
import sys
import threading
from collections.abc import Callable
from dataclasses import dataclass, replace
from typing import IO

from jarvis.core.clock import monotonic
from jarvis.core.subproc import creation_flags

log = logging.getLogger(__name__)


@dataclass(frozen=True)
class Progress:
    """Latest ``-progress`` block from FFmpeg."""

    frame: int = 0
    fps: float = 0.0
    drop_frames: int = 0
    dup_frames: int = 0
    speed: float | None = None
    out_time_s: float | None = None
    updated: float = 0.0  # monotonic time of the last update


def _to_float(value: str) -> float | None:
    try:
        return float(value.rstrip("x"))
    except ValueError:
        return None


def _to_int(value: str) -> int:
    try:
        return int(value)
    except ValueError:
        return 0


def apply_progress_block(previous: Progress, block: dict[str, str], now: float) -> Progress:
    out_time_us = block.get("out_time_us") or block.get("out_time_ms")  # out_time_ms is µs too (FFmpeg quirk)
    out_time = _to_float(out_time_us) if out_time_us not in (None, "N/A") else None
    return replace(
        previous,
        frame=_to_int(block.get("frame", "0")),
        fps=_to_float(block.get("fps", "0")) or 0.0,
        drop_frames=_to_int(block.get("drop_frames", "0")),
        dup_frames=_to_int(block.get("dup_frames", "0")),
        speed=_to_float(block.get("speed", "")),
        out_time_s=out_time / 1_000_000 if out_time is not None else None,
        updated=now,
    )


class FFmpegProcess:
    """One FFmpeg process. On Windows it is tied to Jarvis with a Job Object, so it never outlives it."""

    def __init__(
        self,
        argv: list[str],
        *,
        name: str,
        output_log: logging.Logger | None = None,
        priority: str | None = None,
        on_exit: Callable[[int], None] | None = None,
        tail_lines: int = 60,
    ) -> None:
        self.argv = argv
        self.name = name
        self._output_log = output_log or logging.getLogger(f"jarvis.ffmpeg.{name}")
        self._priority = priority
        self._on_exit = on_exit
        self._proc: subprocess.Popen[bytes] | None = None
        self._lock = threading.Lock()
        self._progress = Progress()
        self._tail: collections.deque[str] = collections.deque(maxlen=tail_lines)
        self._threads: list[threading.Thread] = []
        self._stopping = False
        self._exited = threading.Event()
        self.returncode: int | None = None

    # ------------------------------------------------------------------ lifecycle

    def start(self) -> None:
        self._output_log.info("start: %s", subprocess.list2cmdline(self.argv))
        self._proc = subprocess.Popen(
            self.argv,
            stdin=subprocess.PIPE,
            stdout=subprocess.PIPE,
            stderr=subprocess.PIPE,
            creationflags=creation_flags(self._priority),
            start_new_session=sys.platform != "win32",  # keep Ctrl+C in a terminal from reaching FFmpeg
        )
        if sys.platform == "win32":
            from jarvis.platform import win32

            win32.kill_with_jarvis(self._proc.pid)
        assert self._proc.stdout is not None and self._proc.stderr is not None
        self._threads = [
            threading.Thread(
                target=self._pump_progress, args=(self._proc.stdout,), name=f"{self.name}-progress", daemon=True
            ),
            threading.Thread(
                target=self._pump_stderr, args=(self._proc.stderr,), name=f"{self.name}-stderr", daemon=True
            ),
            threading.Thread(target=self._wait, name=f"{self.name}-wait", daemon=True),
        ]
        for thread in self._threads:
            thread.start()

    @property
    def pid(self) -> int | None:
        return self._proc.pid if self._proc else None

    @property
    def running(self) -> bool:
        return self._proc is not None and not self._exited.is_set()

    @property
    def stopping(self) -> bool:
        return self._stopping

    @property
    def progress(self) -> Progress:
        with self._lock:
            return self._progress

    def stderr_tail(self) -> list[str]:
        with self._lock:
            return list(self._tail)

    def wait(self, timeout: float | None = None) -> int | None:
        self._exited.wait(timeout)
        return self.returncode

    def stop(self, timeout: float = 6.0) -> int | None:
        """Ask FFmpeg to finish (``q``), so the last segment is closed properly; kill it if it hangs."""
        proc = self._proc
        if proc is None:
            return None
        self._stopping = True
        if not self._exited.is_set():
            try:
                if proc.stdin:
                    proc.stdin.write(b"q")
                    proc.stdin.flush()
                    proc.stdin.close()
            except OSError:
                pass
            if not self._exited.wait(timeout):
                log.warning("%s did not stop in %.0f s; terminating it", self.name, timeout)
                self.kill()
        return self.returncode

    def kill(self) -> None:
        proc = self._proc
        if proc is None or self._exited.is_set():
            return
        self._stopping = True
        with contextlib.suppress(OSError):
            proc.kill()
        self._exited.wait(5)

    # ------------------------------------------------------------------ pumps

    def _pump_progress(self, stream: IO[bytes]) -> None:
        block: dict[str, str] = {}
        for raw in iter(stream.readline, b""):
            line = raw.decode("utf-8", errors="replace").strip()
            key, sep, value = line.partition("=")
            if not sep:
                continue
            block[key] = value
            if key == "progress":
                with self._lock:
                    self._progress = apply_progress_block(self._progress, block, monotonic())
                block = {}

    def _pump_stderr(self, stream: IO[bytes]) -> None:
        for raw in iter(stream.readline, b""):
            line = raw.decode("utf-8", errors="replace").rstrip()
            if not line:
                continue
            with self._lock:
                self._tail.append(line)
            self._output_log.info("%s", line)

    def _wait(self) -> None:
        assert self._proc is not None
        code = self._proc.wait()
        for thread in self._threads[:2]:
            thread.join(timeout=2)
        self.returncode = code
        self._output_log.info("exit code %s", code)
        self._exited.set()
        if self._on_exit is not None:
            try:
                self._on_exit(code)
            except Exception:
                log.exception("on_exit handler of %s failed", self.name)


def run_ffmpeg(
    argv: list[str],
    *,
    name: str,
    timeout: float,
    priority: str | None = None,
    output_log: logging.Logger | None = None,
) -> tuple[int, list[str]]:
    """Run a short FFmpeg job (e.g. an export) to completion; returns (exit code, last stderr lines)."""
    process = FFmpegProcess(argv, name=name, output_log=output_log, priority=priority)
    process.start()
    code = process.wait(timeout)
    if code is None:
        process.kill()
        return -1, [*process.stderr_tail(), f"timed out after {timeout:.0f} s"]
    return code, process.stderr_tail()
