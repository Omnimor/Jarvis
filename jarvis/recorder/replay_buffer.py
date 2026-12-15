"""The replay buffer: keeps an FFmpeg recorder running and its segments trimmed to the buffer length.

A supervisor thread owns the recorder process. It starts a new *session* (fresh folder, fresh timestamp
anchor) whenever FFmpeg (re)starts, falls back to other encoders/capture methods when one fails, restarts
with backoff after crashes, and deletes segments older than the buffer length unless a clip job pinned them.
"""

from __future__ import annotations

import collections
import contextlib
import itertools
import logging
import sys
import threading
import time
from collections.abc import Callable, Sequence
from dataclasses import dataclass, field
from enum import StrEnum
from pathlib import Path

from jarvis.config.schema import CaptureMode, CaptureTarget, VideoSettings
from jarvis.core.clock import ClockJumpDetector, monotonic, wall_time
from jarvis.core.errors import RecorderError
from jarvis.core.events import EventBus, Notice, RecorderStateChanged, Severity
from jarvis.core.logging_setup import SHOWN_TO_USER, ffmpeg_logger
from jarvis.platform import MonitorInfo, WindowInfo
from jarvis.recorder.capabilities import CapabilityProbe
from jarvis.recorder.capture import CaptureSpec, CaptureUnavailableError, build_capture, capture_chain
from jarvis.recorder.command import RecorderCommand, build_recorder_command
from jarvis.recorder.diagnostics import FailureKind, classify_failure, summarize
from jarvis.recorder.encoders import EncoderSpec, resolve_encoders
from jarvis.recorder.ffmpeg import FFmpegInfo
from jarvis.recorder.process import FFmpegProcess, Progress
from jarvis.recorder.segments import (
    SESSION_PREFIX,
    PinSet,
    Segment,
    SegmentList,
    cleanup_stale_sessions,
    delete_files,
    disk_free,
    expired,
    remove_session_dir,
)

log = logging.getLogger(__name__)

BACKOFF_S = (1.0, 2.0, 5.0, 10.0, 30.0)
CRASH_WINDOW_S = 120.0
CRASH_LIMIT = 5
ERROR_RETRY_S = 30.0
FIRST_SEGMENT_TIMEOUT_S = 25.0
STALL_TIMEOUT_S = 12.0
STABLE_AFTER_S = 60.0
WINDOW_RECHECK_S = 5.0
LOW_DISK_BYTES = 2 * 1024**3


class RecorderState(StrEnum):
    STOPPED = "stopped"
    STARTING = "starting"
    RECORDING = "recording"
    PAUSED = "paused"
    ERROR = "error"


@dataclass
class _Session:
    id: str
    directory: Path
    command: RecorderCommand
    process: FFmpegProcess
    segments: SegmentList
    started: float
    window_fallback: bool = False
    last_segment: float | None = None
    ended: bool = False
    first_segment_seen: bool = False
    notes: list[str] = field(default_factory=list)


def _default_monitors() -> list[MonitorInfo]:
    if sys.platform == "win32":
        from jarvis.platform import win32

        return win32.list_monitors()
    return []


def _default_window_finder(target: CaptureTarget) -> WindowInfo | None:
    if sys.platform == "win32" and (target.window_exe or target.window_title):
        from jarvis.platform import win32

        return win32.find_window(title=target.window_title, exe=target.window_exe)
    return None


class ReplayBuffer:
    """Thread-safe. ``start()`` returns immediately; recording state is reported through the event bus."""

    def __init__(
        self,
        *,
        ffmpeg: FFmpegInfo,
        probe: CapabilityProbe,
        bus: EventBus,
        buffer_dir: Path,
        logs_dir: Path | None,
        video: VideoSettings,
        buffer_seconds: float,
        recorder_priority: str = "above_normal",
        monitors: Callable[[], list[MonitorInfo]] = _default_monitors,
        window_finder: Callable[[CaptureTarget], WindowInfo | None] = _default_window_finder,
        clock: Callable[[], float] = wall_time,
    ) -> None:
        self._ffmpeg = ffmpeg
        self._probe = probe
        self._bus = bus
        self._buffer_dir = buffer_dir
        self._logs_dir = logs_dir
        self._video = video
        self._buffer_seconds = buffer_seconds
        self._priority = recorder_priority
        self._monitors_provider = monitors
        self._window_finder = window_finder
        self._clock = clock

        self._lock = threading.RLock()
        self._cond = threading.Condition(self._lock)
        self._wake = threading.Event()
        self._stop = threading.Event()
        self._thread: threading.Thread | None = None
        self._sessions: list[_Session] = []
        self._current: _Session | None = None
        self._state = RecorderState.STOPPED
        self._state_detail = ""
        self._paused = False
        self._restart_requested = False
        self._pins = PinSet()
        self._session_counter = itertools.count(1)
        self._capture_index = 0
        self._encoder_index = 0
        self._encoders: list[EncoderSpec] | None = None
        self._backoff_step = 0
        self._next_start = 0.0
        self._crashes: collections.deque[float] = collections.deque()
        self._last_janitor = 0.0
        self._last_disk_check = -1e9
        self._last_window_check = 0.0
        self._warned: set[str] = set()
        self._clock_jumps = ClockJumpDetector(wall=clock)
        self._recorder_log = ffmpeg_logger(logs_dir, "recorder")

    # ------------------------------------------------------------------ public API

    @property
    def state(self) -> RecorderState:
        with self._lock:
            return self._state

    @property
    def state_detail(self) -> str:
        with self._lock:
            return self._state_detail

    @property
    def paused(self) -> bool:
        with self._lock:
            return self._paused

    @property
    def video(self) -> VideoSettings:
        with self._lock:
            return self._video

    def current_encoder(self) -> EncoderSpec | None:
        with self._lock:
            return self._current.command.encoder if self._current else None

    def current_capture(self) -> CaptureSpec | None:
        with self._lock:
            return self._current.command.capture if self._current else None

    def recorder_pid(self) -> int | None:
        with self._lock:
            return self._current.process.pid if self._current else None

    def progress(self) -> Progress | None:
        with self._lock:
            return self._current.process.progress if self._current else None

    def start(self) -> None:
        with self._lock:
            if self._thread is not None:
                return
            self._buffer_dir.mkdir(parents=True, exist_ok=True)
            removed = cleanup_stale_sessions(self._buffer_dir)
            if removed:
                log.info("Removed %d leftover buffer folder(s) from a previous run", removed)
            self._stop.clear()
            self._thread = threading.Thread(target=self._run, name="recorder-supervisor", daemon=True)
            self._thread.start()
        if sys.platform == "win32":
            from jarvis.platform import win32

            win32.begin_timer_resolution()

    def stop(self, timeout: float = 10.0) -> None:
        thread = self._thread
        if thread is None:
            return
        self._stop.set()
        self._wake.set()
        thread.join(timeout)
        with self._lock:
            self._thread = None
        if sys.platform == "win32":
            from jarvis.platform import win32

            win32.end_timer_resolution()

    def set_paused(self, paused: bool) -> None:
        with self._lock:
            if self._paused == paused:
                return
            self._paused = paused
            if not paused:
                self._next_start = 0.0
        log.info("Replay buffer %s", "paused" if paused else "resumed")
        self._wake.set()

    def toggle_paused(self) -> bool:
        with self._lock:
            paused = not self._paused
        self.set_paused(paused)
        return paused

    def update_settings(self, video: VideoSettings, buffer_seconds: float, recorder_priority: str) -> None:
        with self._lock:
            restart = video != self._video or recorder_priority != self._priority
            self._video = video
            self._buffer_seconds = buffer_seconds
            self._priority = recorder_priority
            if restart:
                self._capture_index = 0
                self._encoder_index = 0
                self._encoders = None
                self._restart_requested = True
                self._next_start = 0.0
        if restart:
            log.info("Video settings changed: restarting the recorder")
        self._wake.set()

    def pin(self, start: float, end: float) -> int:
        return self._pins.pin(start, end)

    def unpin(self, token: int) -> None:
        self._pins.unpin(token)

    def is_live(self) -> bool:
        """True while recording (or about to), i.e. a trigger now can produce a clip."""
        with self._lock:
            return not self._paused and self._state in (RecorderState.RECORDING, RecorderState.STARTING)

    def segments_snapshot(self) -> list[list[Segment]]:
        with self._lock:
            return [s.segments.segments() for s in self._sessions]

    def wait_for_coverage(self, t_end: float, timeout: float) -> list[Segment] | None:
        """Segments of the session that recorded ``t_end``, once a finished segment reaches it.

        If recording stops before reaching ``t_end`` (paused, crashed, timeout), the footage recorded up
        to that point is returned so the clip can still be saved (shorter); ``None`` if there is none.
        """
        deadline = monotonic() + timeout
        with self._cond:
            while True:
                segments, final = self._coverage(t_end)
                remaining = deadline - monotonic()
                if final or remaining <= 0 or self._stop.is_set():
                    return segments
                self._cond.wait(min(0.5, remaining))

    def _coverage(self, t_end: float) -> tuple[list[Segment] | None, bool]:
        """(segments, final): ``final`` is False while a running session may still reach ``t_end``."""
        now = self._clock()
        for session in reversed(self._sessions):
            segments = session.segments.segments()
            live = session is self._current and not session.ended
            if not segments or segments[0].start > t_end:
                if live and not segments and t_end > now:
                    return None, False  # just (re)started: its footage may still reach t_end
                continue
            if segments[-1].end >= t_end - 1e-3:
                return segments, True
            return segments, not live  # stopped before t_end: best effort, shorter clip
        return None, True

    # ------------------------------------------------------------------ supervisor

    def _run(self) -> None:
        try:
            while not self._stop.is_set():
                try:
                    self._tick()
                except Exception:
                    log.exception("Recorder supervisor error")
                    self._set_state(RecorderState.ERROR, "internal error (see log)")
                    with self._lock:
                        self._next_start = monotonic() + ERROR_RETRY_S
                self._wake.wait(0.2)
                self._wake.clear()
        finally:
            with self._lock:
                current = self._current
            if current is not None:
                self._end_session(current)
            self._janitor(final=True)
            self._set_state(RecorderState.STOPPED)

    def _tick(self) -> None:
        now = monotonic()
        with self._lock:
            current = self._current
            paused = self._paused
            restart = self._restart_requested
        if current is not None and (paused or restart):
            self._end_session(current)
            with self._lock:
                self._restart_requested = False
            current = None
        if current is None:
            if paused:
                self._set_state(RecorderState.PAUSED)
            elif now >= self._next_start:
                self._try_start()
                with self._lock:
                    current = self._current
        if current is not None:
            self._poll_session(current, now)
        jump = self._clock_jumps.check()
        if jump is not None and current is not None:
            log.warning("System clock jumped by %+.3f s; starting a new recording session", jump)
            with self._lock:
                self._restart_requested = True
        if now - self._last_janitor >= 1.0:
            self._last_janitor = now
            self._janitor()

    def _poll_session(self, session: _Session, now: float) -> None:
        added = session.segments.poll()
        if added:
            session.last_segment = now
            if not session.first_segment_seen:
                session.first_segment_seen = True
                capture, encoder = session.command.capture, session.command.encoder
                self._set_state(RecorderState.RECORDING, f"{capture.description} | {encoder.label}")
            with self._cond:
                self._cond.notify_all()
        if session.process.running:
            if session.first_segment_seen and now - session.started > STABLE_AFTER_S:
                self._backoff_step = 0
            last = session.last_segment if session.last_segment is not None else session.started
            limit = STALL_TIMEOUT_S if session.first_segment_seen else FIRST_SEGMENT_TIMEOUT_S
            if now - last > limit:
                log.warning("Recorder produced no video for %.0f s; restarting it", now - last)
                self._recorder_log.warning("stalled: no segment for %.0f s", now - last)
                session.process.kill()
            elif session.window_fallback and now - self._last_window_check > WINDOW_RECHECK_S:
                self._last_window_check = now
                if self._window_finder(self._video.capture) is not None:
                    log.info("The window to capture appeared; switching to window capture")
                    with self._lock:
                        self._restart_requested = True
            return
        session.segments.poll()
        self._handle_exit(session, now)

    def _try_start(self) -> None:
        with self._lock:
            video = self._video
        try:
            capture, window_fallback = self._build_capture(video)
            encoder = self._pick_encoder(video, capture)
        except CaptureUnavailableError as exc:
            log.warning("Capture method unavailable: %s", exc)
            with self._lock:
                self._capture_index += 1
            self._wake.set()
            return
        except RecorderError as exc:
            self._fail(exc.user_message, retry_s=ERROR_RETRY_S)
            return

        session_id = f"{SESSION_PREFIX}{time.strftime('%Y%m%d-%H%M%S')}-{next(self._session_counter)}"
        directory = self._buffer_dir / session_id
        try:
            directory.mkdir(parents=True, exist_ok=False)
        except OSError as exc:
            self._fail(f"Cannot create the buffer folder {directory}: {exc}", retry_s=ERROR_RETRY_S)
            return
        anchor = int(self._clock())
        command = build_recorder_command(
            self._ffmpeg.ffmpeg, capture, encoder, video, session_dir=directory, anchor=anchor
        )
        process = FFmpegProcess(command.argv, name="recorder", output_log=self._recorder_log, priority=self._priority)
        session = _Session(
            id=session_id,
            directory=directory,
            command=command,
            process=process,
            segments=SegmentList(session_id, directory, command.list_file, anchor),
            started=monotonic(),
            window_fallback=window_fallback,
        )
        try:
            process.start()
        except OSError as exc:
            remove_session_dir(directory)
            self._fail(f"Could not start FFmpeg: {exc}", retry_s=ERROR_RETRY_S)
            return
        with self._lock:
            self._sessions.append(session)
            self._current = session
        log.info("Recording session %s: %s -> %s", session_id, capture.description, encoder.label)
        self._set_state(RecorderState.STARTING, f"{capture.description} | {encoder.label}")
        self._startup_warnings(capture, directory)

    def _build_capture(self, video: VideoSettings) -> tuple[CaptureSpec, bool]:
        methods = capture_chain(video, self._probe)
        if not methods:
            raise RecorderError(
                "No screen capture method is available.",
                hint="Windows: use an FFmpeg build with ddagrab (FFmpeg 6 or newer). Elsewhere: use --source test.",
            )
        with self._lock:
            index = self._capture_index
        if index >= len(methods):
            with self._lock:
                self._capture_index = 0
            raise RecorderError("Every screen capture method failed. See ffmpeg-recorder.log in the logs folder.")
        method = methods[index]
        window = None
        window_fallback = False
        if video.capture.mode is CaptureMode.WINDOW:
            window = self._window_finder(video.capture)
            if window is None:
                window_fallback = True
                video = video.model_copy(
                    update={"capture": video.capture.model_copy(update={"mode": CaptureMode.MONITOR})}
                )
                self._warn_once(
                    "window-missing",
                    "The window to record was not found, so the whole monitor is recorded until it appears.",
                )
                methods = capture_chain(video, self._probe)
                method = methods[min(index, len(methods) - 1)]
        capture = build_capture(method, video, monitors=self._monitors_provider(), window=window)
        return capture, window_fallback

    def _pick_encoder(self, video: VideoSettings, capture: CaptureSpec) -> EncoderSpec:
        with self._lock:
            encoders = self._encoders
        if encoders is None:
            vendor = capture.monitor.vendor if capture.monitor else None
            if vendor is None:
                monitors = self._monitors_provider()
                vendor = monitors[0].vendor if monitors else None
            encoders = resolve_encoders(video.encoder, video.codec, self._probe, vendor)
            with self._lock:
                self._encoders = encoders
        if not encoders:
            raise RecorderError(
                "No working video encoder was found.",
                hint="Update your graphics driver, or install an FFmpeg build that includes libx264.",
            )
        with self._lock:
            index = self._encoder_index
        if index >= len(encoders):
            with self._lock:
                self._encoder_index = 0
            raise RecorderError("Every video encoder failed. See ffmpeg-recorder.log in the logs folder.")
        chosen = encoders[index]
        if index == 0 and video.encoder.value not in ("auto", chosen.family.value):
            self._warn_once(
                f"encoder-{chosen.name}", f"The selected encoder is not available; using {chosen.label} instead."
            )
        return chosen

    def _startup_warnings(self, capture: CaptureSpec, directory: Path) -> None:
        monitor = capture.monitor
        if monitor is not None and monitor.hdr:
            self._warn_once(
                f"hdr-{monitor.device_name}",
                f"HDR is turned on for {monitor.device_name}. Clips are recorded in SDR and may look washed out "
                "or dim. Turn HDR off in Windows display settings for accurate colours.",
            )
        now = monotonic()
        if now - self._last_disk_check > 600:
            self._last_disk_check = now
            free = disk_free(directory)
            if free is not None and free < LOW_DISK_BYTES:
                self._bus.publish(
                    Notice(
                        Severity.WARNING,
                        f"Low disk space on the replay buffer drive ({free / 1024**3:.1f} GB free).",
                        "Free some space or move the buffer folder (Advanced settings).",
                    )
                )

    def _handle_exit(self, session: _Session, now: float) -> None:
        code = session.process.returncode
        tail = session.process.stderr_tail()
        self._finish_session(session)
        if session.process.stopping:
            return  # we asked it to stop (stall, restart, pause)
        kind = classify_failure(tail)
        detail = summarize(tail) or f"exit code {code}"
        log.warning("Recorder exited (code %s, %s): %s", code, kind.value, detail, extra=SHOWN_TO_USER)
        if kind is FailureKind.OUTPUT_CHANGED:
            self._schedule_start(0.5)
            return
        if kind is FailureKind.ACCESS_LOST:
            self._schedule_start(2.0)
            return
        if kind is FailureKind.DISK_FULL:
            self._fail("The disk with the replay buffer is full.", retry_s=ERROR_RETRY_S, hint="Free some disk space.")
            return
        if not session.first_segment_seen:
            # Failed during startup: try the next encoder/capture method before backing off.
            if kind is FailureKind.ENCODER or (kind is FailureKind.UNKNOWN and session.command.encoder.hardware):
                self._probe.mark_failed(session.command.encoder.name)
                with self._lock:
                    self._encoder_index += 1
                self._warn_once(
                    f"encoder-failed-{session.command.encoder.name}",
                    f"{session.command.encoder.label} failed to start ({detail}); trying the next encoder.",
                )
                self._schedule_start(0.0)
                return
            if kind is FailureKind.CAPTURE:
                with self._lock:
                    self._capture_index += 1
                self._warn_once(
                    f"capture-failed-{session.command.capture.method.value}",
                    f"{session.command.capture.description} failed ({detail}); trying another capture method.",
                )
                self._schedule_start(0.0)
                return
        self._crashes.append(now)
        while self._crashes and now - self._crashes[0] > CRASH_WINDOW_S:
            self._crashes.popleft()
        if len(self._crashes) >= CRASH_LIMIT:
            self._fail(
                f"The recorder keeps crashing ({detail}).",
                retry_s=ERROR_RETRY_S,
                hint="See ffmpeg-recorder.log in the logs folder. Jarvis retries every 30 seconds.",
            )
            self._crashes.clear()
            return
        delay = BACKOFF_S[min(self._backoff_step, len(BACKOFF_S) - 1)]
        self._backoff_step += 1
        self._schedule_start(delay)
        self._set_state(RecorderState.STARTING, f"restarting in {delay:.0f} s after a recorder error: {detail}")

    def _schedule_start(self, delay: float) -> None:
        with self._lock:
            self._next_start = monotonic() + delay
        self._wake.set()

    def _fail(self, message: str, *, retry_s: float, hint: str | None = None) -> None:
        log.error("%s", message, extra=SHOWN_TO_USER)
        self._set_state(RecorderState.ERROR, message)
        self._bus.publish(Notice(Severity.ERROR, message, hint))
        with self._lock:
            self._next_start = monotonic() + retry_s

    def _warn_once(self, key: str, message: str) -> None:
        if key in self._warned:
            return
        self._warned.add(key)
        log.warning("%s", message, extra=SHOWN_TO_USER)
        self._bus.publish(Notice(Severity.WARNING, message))

    def _end_session(self, session: _Session) -> None:
        session.process.stop()
        session.segments.poll()
        self._finish_session(session)

    def _finish_session(self, session: _Session) -> None:
        with self._cond:
            session.ended = True
            if self._current is session:
                self._current = None
            self._cond.notify_all()

    def _janitor(self, *, final: bool = False) -> None:
        keep_from = self._clock() - self._buffer_seconds
        with self._lock:
            sessions = list(self._sessions)
            current = self._current
        for session in sessions:
            old = expired(session.segments.segments(), float("inf") if final else keep_from, self._pins)
            if old:
                session.segments.forget(delete_files(old))
            finished = session is not current and session.ended and not session.segments.segments()
            if finished and (remove_session_dir(session.directory) or not session.directory.exists()):
                with self._lock, contextlib.suppress(ValueError):
                    self._sessions.remove(session)

    def _set_state(self, state: RecorderState, detail: str = "") -> None:
        with self._lock:
            if state == self._state and detail == self._state_detail:
                return
            self._state = state
            self._state_detail = detail
        self._bus.publish(RecorderStateChanged(state.value, detail))


def session_ids(sessions: Sequence[list[Segment]]) -> list[str]:
    return [segments[0].session_id for segments in sessions if segments]
