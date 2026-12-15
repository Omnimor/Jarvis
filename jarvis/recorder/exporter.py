"""Writing a clip: join the selected segments without re-encoding and cut at the exact end time.

The segments are joined with FFmpeg's ``concatf`` protocol (a list file, so long folder names never hit
the Windows command-line limit). The result is written as ``name.partial.mp4``, checked with ffprobe and
only then renamed, so a half-written clip never shows up under its final name.
"""

from __future__ import annotations

import json
import logging
import os
from dataclasses import dataclass
from datetime import UTC, datetime
from pathlib import Path, PurePath, PureWindowsPath

from jarvis.clips.naming import partial_path
from jarvis.config.schema import Container
from jarvis.core.errors import ExportError
from jarvis.core.fsutil import retry_on_lock
from jarvis.core.logging_setup import ffmpeg_logger
from jarvis.core.subproc import run_hidden
from jarvis.recorder.diagnostics import summarize
from jarvis.recorder.ffmpeg import FFmpegInfo
from jarvis.recorder.process import run_ffmpeg
from jarvis.recorder.segments import Selection

log = logging.getLogger(__name__)


@dataclass(frozen=True)
class ExportRequest:
    selection: Selection
    output: Path
    container: Container
    title: str | None = None
    created: datetime | None = None
    reencode_args: list[str] | None = None  # set for frame-exact trimming (re-encode); None = stream copy


@dataclass(frozen=True)
class ExportResult:
    path: Path
    duration: float
    size: int
    video_start: float


@dataclass(frozen=True)
class ProbeResult:
    duration: float | None
    video_codec: str | None
    width: int | None
    height: int | None
    audio_streams: int


def concat_list_entry(path: PurePath) -> str:
    """One line of a ``concatf`` list file.

    FFmpeg reads each line with ``av_get_token``, where ``\\`` and ``'`` are escape characters: a Windows
    path such as ``C:\\Users\\me`` would arrive as ``C:Usersme``. Windows paths are therefore written with
    forward slashes (which Windows accepts) and both characters are escaped.
    """
    text = path.as_posix() if isinstance(path, PureWindowsPath) else str(path)
    return text.replace("\\", "\\\\").replace("'", "\\'")


def write_concat_list(list_file: Path, segments: list[Path]) -> None:
    list_file.write_text("".join(f"{concat_list_entry(p)}\n" for p in segments), encoding="utf-8", newline="\n")


def build_export_args(ffmpeg: Path, request: ExportRequest, list_file: Path, partial: Path) -> list[str]:
    selection = request.selection
    argv = [str(ffmpeg), "-hide_banner", "-nostdin", "-loglevel", "level+warning", "-y"]
    argv += ["-i", f"concatf:{list_file}", "-map", "0:v:0"]
    if request.reencode_args:
        argv += ["-ss", f"{selection.lead:.6f}", "-t", f"{selection.t_end - selection.requested_start:.6f}"]
        argv += request.reencode_args
    else:
        argv += ["-c", "copy", "-t", f"{selection.duration:.6f}"]
    created = request.created or datetime.now(UTC)
    argv += ["-metadata", f"creation_time={created.astimezone(UTC).strftime('%Y-%m-%dT%H:%M:%S.%fZ')}"]
    if request.title:
        argv += ["-metadata", f"title={request.title}"]
    argv += ["-metadata", "comment=Saved by Jarvis"]
    if request.container is Container.MP4:
        argv += ["-movflags", "+faststart", "-f", "mp4"]
    else:
        argv += ["-f", "matroska"]
    argv.append(str(partial))
    return argv


def probe_file(ffprobe: Path, path: Path) -> ProbeResult:
    result = run_hidden(
        [ffprobe, "-v", "error", "-show_entries", "format=duration:stream=codec_type,codec_name,width,height",
         "-of", "json", path],
        timeout=30,
    )  # fmt: skip
    if result.returncode != 0:
        raise ExportError(f"The saved clip could not be read back: {result.stderr.strip()[:300]}")
    data = json.loads(result.stdout or "{}")
    streams = data.get("streams", [])
    video = next((s for s in streams if s.get("codec_type") == "video"), None)
    duration = data.get("format", {}).get("duration")
    return ProbeResult(
        duration=float(duration) if duration not in (None, "N/A") else None,
        video_codec=video.get("codec_name") if video else None,
        width=video.get("width") if video else None,
        height=video.get("height") if video else None,
        audio_streams=sum(1 for s in streams if s.get("codec_type") == "audio"),
    )


class Exporter:
    def __init__(
        self, ffmpeg: FFmpegInfo, work_dir: Path, logs_dir: Path | None, priority: str = "below_normal"
    ) -> None:
        self._ffmpeg = ffmpeg
        self._work_dir = work_dir
        self._priority = priority
        self._log = ffmpeg_logger(logs_dir, "export")

    def export(self, request: ExportRequest, job_id: int) -> ExportResult:
        selection = request.selection
        missing = [s.path for s in selection.segments if not s.path.is_file()]
        if missing:
            raise ExportError(f"{len(missing)} recorded segment(s) are missing (first: {missing[0].name}).")
        request.output.parent.mkdir(parents=True, exist_ok=True)
        self._work_dir.mkdir(parents=True, exist_ok=True)
        list_file = self._work_dir / f"clip-{os.getpid()}-{job_id}.txt"
        write_concat_list(list_file, [s.path.resolve() for s in selection.segments])
        partial = partial_path(request.output)
        argv = build_export_args(self._ffmpeg.ffmpeg, request, list_file, partial)
        timeout = 120.0 + selection.duration * (3.0 if request.reencode_args else 0.5)
        try:
            code, tail = run_ffmpeg(argv, name="export", timeout=timeout, priority=self._priority, output_log=self._log)
            if code != 0 or not partial.is_file() or partial.stat().st_size == 0:
                raise ExportError(f"FFmpeg could not write the clip ({summarize(tail) or f'exit code {code}'}).")
            duration = selection.duration
            if self._ffmpeg.ffprobe is not None:
                probe = probe_file(self._ffmpeg.ffprobe, partial)
                if probe.video_codec is None:
                    raise ExportError("The saved clip has no video stream.")
                if probe.duration is not None:
                    duration = probe.duration
            final = request.output
            retry_on_lock(lambda: os.replace(partial, final))
            size = final.stat().st_size
            log.info("Saved clip %s (%.2f s, %.1f MB)", final, duration, size / 1e6)
            return ExportResult(path=final, duration=duration, size=size, video_start=selection.video_start)
        except BaseException:
            partial.unlink(missing_ok=True)
            raise
        finally:
            list_file.unlink(missing_ok=True)
