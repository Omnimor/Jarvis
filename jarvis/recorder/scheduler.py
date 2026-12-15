"""Turning accepted triggers into saved clips, one at a time, on a worker thread.

For each trigger the window ``[t_end - length, t_end]`` (``t_end = trigger time + post-trigger seconds``)
is pinned immediately, so the janitor cannot delete that footage while the job waits. The worker then waits
until the recorder has finished the segment containing ``t_end``, picks the segments and exports them.
Recording continues untouched in its own process the whole time.
"""

from __future__ import annotations

import itertools
import logging
import queue
import threading
import time
from collections.abc import Callable
from dataclasses import dataclass
from datetime import datetime
from pathlib import Path

from jarvis.clips.naming import NamingContext, render_stem, unique_path
from jarvis.config.schema import AppConfig, Codec, EncoderChoice
from jarvis.core.clock import monotonic, wall_time
from jarvis.core.errors import JarvisError
from jarvis.core.events import ClipFailed, ClipQueued, ClipSaved, EventBus
from jarvis.core.logging_setup import SHOWN_TO_USER
from jarvis.core.triggers import TriggerRequest
from jarvis.recorder.command import gop_frames
from jarvis.recorder.encoders import encoder_args, spec
from jarvis.recorder.exporter import Exporter, ExportRequest
from jarvis.recorder.replay_buffer import ReplayBuffer
from jarvis.recorder.segments import select_segments

log = logging.getLogger(__name__)

COVERAGE_GRACE_S = 20.0


@dataclass(frozen=True)
class ClipJob:
    id: int
    request: TriggerRequest
    t_start: float
    t_end: float
    pin: int
    game: str
    profile: str
    output_dir: Path
    template: str
    config: AppConfig


class SaveScheduler:
    def __init__(
        self,
        buffer: ReplayBuffer,
        exporter: Exporter,
        bus: EventBus,
        *,
        clock: Callable[[], float] = wall_time,
    ) -> None:
        self._buffer = buffer
        self._exporter = exporter
        self._bus = bus
        self._clock = clock
        self._queue: queue.Queue[ClipJob | None] = queue.Queue()
        self._ids = itertools.count(1)
        self._closing = threading.Event()
        self._pending = 0
        self._lock = threading.Lock()
        self._thread = threading.Thread(target=self._run, name="clip-saver", daemon=True)
        self._thread.start()

    @property
    def pending(self) -> int:
        with self._lock:
            return self._pending

    def submit(
        self, request: TriggerRequest, *, config: AppConfig, output_dir: Path, game: str, profile: str
    ) -> ClipJob:
        if self._closing.is_set():
            raise JarvisError("Jarvis is shutting down; the clip was not saved.")
        t_end = request.t_trigger + config.clip.post_trigger_seconds
        t_start = t_end - request.clip_seconds
        margin = config.video.keyframe_interval_s + 1.0
        job = ClipJob(
            id=next(self._ids),
            request=request,
            t_start=t_start,
            t_end=t_end,
            pin=self._buffer.pin(t_start - margin, t_end + margin),
            game=game,
            profile=profile,
            output_dir=output_dir,
            template=config.clip.filename_template,
            config=config,
        )
        with self._lock:
            self._pending += 1
        self._queue.put(job)
        self._bus.publish(ClipQueued(job.id, request.source.value, request.clip_seconds))
        log.info(
            "Clip %d queued: %s, %.0f s, window %.3f..%.3f",
            job.id,
            request.source.value,
            request.clip_seconds,
            t_start,
            t_end,
        )
        return job

    def shutdown(self, timeout: float = 15.0) -> None:
        """Finish queued clips (up to ``timeout`` seconds), then stop the worker."""
        self._closing.set()
        self._queue.put(None)
        self._thread.join(timeout)

    # ------------------------------------------------------------------ worker

    def _run(self) -> None:
        while True:
            job = self._queue.get()
            if job is None:
                return
            try:
                self._process(job)
            except JarvisError as exc:
                log.warning("Clip %d failed: %s", job.id, exc, extra=SHOWN_TO_USER)
                self._bus.publish(ClipFailed(job.id, job.request.source.value, exc.user_message))
            except Exception as exc:
                log.exception("Clip %d failed unexpectedly", job.id)
                self._bus.publish(ClipFailed(job.id, job.request.source.value, f"Unexpected error: {exc}"))
            finally:
                self._buffer.unpin(job.pin)
                with self._lock:
                    self._pending -= 1

    def _process(self, job: ClipJob) -> None:
        # 1. wait for the post-trigger time to pass (recording continues meanwhile)
        while (delay := job.t_end - self._clock()) > 0:
            if not self._closing.is_set():
                self._closing.wait(min(delay, 0.25))
            elif delay > 5:
                raise JarvisError("Jarvis was closed before the post-trigger time ended.")
            else:
                time.sleep(min(delay, 0.25))
        # 2. wait until the recorder has written the segment that contains t_end
        timeout = job.config.video.keyframe_interval_s * 3 + COVERAGE_GRACE_S
        started = monotonic()
        segments = self._buffer.wait_for_coverage(job.t_end, timeout)
        log.debug("Clip %d: coverage after %.2f s", job.id, monotonic() - started)
        if not segments:
            raise JarvisError(
                "Nothing was recorded at that moment.",
                hint="The replay buffer was paused, starting or restarting. Check the tray icon / log.",
            )
        selection = select_segments(segments, job.t_start, job.t_end)
        if selection is None:
            raise JarvisError("The recording does not cover that moment (the buffer may have restarted).")
        if selection.truncated_start:
            log.info(
                "Clip %d starts %.1f s late: the buffer did not reach back far enough",
                job.id,
                selection.video_start - job.t_start,
            )
        # 3. export
        when = datetime.fromtimestamp(job.request.t_trigger).astimezone()
        context = NamingContext(
            game=job.game,
            when=when,
            length_s=selection.t_end - max(selection.requested_start, selection.video_start),
            trigger=job.request.source.value,
            profile=job.profile,
            counter=job.id,
        )
        container = job.config.clip.container
        output = unique_path(job.output_dir, render_stem(job.template, context), container.value)
        request = ExportRequest(
            selection=selection,
            output=output,
            container=container,
            title=f"{job.game} clip",
            created=when,
            reencode_args=self._reencode_args(job) if job.config.clip.exact_trim else None,
        )
        result = self._exporter.export(request, job.id)
        self._bus.publish(
            ClipSaved(
                job.id,
                result.path,
                result.duration,
                job.request.source.value,
                truncated=selection.truncated_start or selection.truncated_end,
            )
        )

    def _reencode_args(self, job: ClipJob) -> list[str]:
        """Encoder arguments for frame-exact trimming: the recorder's encoder (GPU) or x264."""
        video = job.config.video
        encoder = self._buffer.current_encoder() or spec(EncoderChoice.X264, Codec.H264)
        pixel_format = "yuv420p" if encoder.family is EncoderChoice.X264 else "nv12"
        return ["-vf", f"format={pixel_format}", *encoder_args(encoder, video, gop_frames(video))]
