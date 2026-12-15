"""The FFmpeg command line of the replay-buffer recorder.

Timestamps: ``-use_wallclock_as_timestamps 1`` re-stamps every captured frame with the wall clock and
``-itsoffset -<anchor>`` subtracts a whole-second anchor, so with ``-copyts`` each segment's times in the
CSV list are "seconds since the anchor". ``-r <fps>`` without an explicit ``-fps_mode`` makes FFmpeg emit
constant-frame-rate output that starts at the first frame (with ``-fps_mode cfr`` it would try to fill the
gap from 0 and drop everything). The segment muxer starts a new ``.ts`` file at every keyframe.
"""

from __future__ import annotations

import os
import re
from dataclasses import dataclass
from pathlib import Path

from jarvis.config.schema import EncoderChoice, VideoSettings
from jarvis.recorder.capture import CaptureSpec
from jarvis.recorder.encoders import EncoderSpec, encoder_args

SEGMENT_PATTERN = "seg_%06d.ts"
LIST_FILE = "segments.csv"
_RESOLUTION = re.compile(r"^(\d+)x(\d+)$")

BT709_TAGS = ["-colorspace", "bt709", "-color_primaries", "bt709", "-color_trc", "bt709", "-color_range", "tv"]
# NVENC converts RGB input to YUV itself and FFmpeg writes the matching matrix/range (BT.601, limited) into
# the stream; only primaries and transfer are left to us (desktop content is sRGB, i.e. BT.709 primaries).
NVENC_RGB_TAGS = ["-color_primaries", "bt709", "-color_trc", "bt709"]


@dataclass(frozen=True)
class RecorderCommand:
    argv: list[str]
    session_dir: Path
    list_file: Path
    anchor: int
    fps: int
    gop: int
    segment_time: float
    capture: CaptureSpec
    encoder: EncoderSpec


def parse_resolution(text: str) -> tuple[int, int] | None:
    match = _RESOLUTION.match(text)
    return (int(match.group(1)), int(match.group(2))) if match else None


def gop_frames(video: VideoSettings) -> int:
    return max(1, round(video.fps * video.keyframe_interval_s))


def video_filter(capture: CaptureSpec, encoder: EncoderSpec, video: VideoSettings) -> tuple[str | None, bool]:
    """The ``-vf`` chain between capture and encoder, and whether it converts colours to BT.709 itself.

    GPU frames (D3D11 textures from ddagrab/gfxcapture) go straight into NVENC/AMF when no scaling is
    needed: zero copies, the encoder converts RGB to YUV. Every other combination converts on the CPU
    with an explicit BT.709 matrix.
    """
    target = parse_resolution(video.resolution)
    if target and capture.width and capture.height and target == (capture.width, capture.height):
        target = None
    gpu_encoder = encoder.family in (EncoderChoice.NVENC, EncoderChoice.AMF)
    if capture.gpu_frames and gpu_encoder and target is None:
        return None, False

    steps: list[str] = []
    if capture.gpu_frames:
        steps += ["hwdownload", "format=bgra"]
    scale = ["out_color_matrix=bt709", "out_range=tv"]
    if target:
        width, height = target
        scale = [f"w={width}", f"h={height}", "force_original_aspect_ratio=decrease", "force_divisible_by=2", *scale]
    steps.append("scale=" + ":".join(scale))
    pixel_format = "yuv420p" if encoder.family is EncoderChoice.X264 else "nv12"
    steps.append(f"format={pixel_format}")
    return ",".join(steps), True


def segment_pattern(session_dir: Path) -> str:
    """Output pattern for the segment muxer; ``%`` in folder names must be doubled (``100%`` -> ``100%%``)."""
    return str(session_dir).replace("%", "%%") + os.sep + SEGMENT_PATTERN


def build_recorder_command(
    ffmpeg: Path,
    capture: CaptureSpec,
    encoder: EncoderSpec,
    video: VideoSettings,
    *,
    session_dir: Path,
    anchor: int,
    loglevel: str = "warning",
) -> RecorderCommand:
    gop = gop_frames(video)
    keyframe_interval = gop / video.fps
    segment_time = keyframe_interval / 2  # every keyframe crosses a boundary, so every keyframe starts a segment
    list_file = session_dir / LIST_FILE

    argv = [str(ffmpeg), "-hide_banner", "-loglevel", f"level+{loglevel}", "-nostats"]
    argv += ["-progress", "pipe:1", "-stats_period", "1"]
    argv += ["-use_wallclock_as_timestamps", "1", "-itsoffset", f"-{anchor}"]
    argv += capture.input_args
    argv += ["-map", "0:v:0", "-copyts", "-r", str(video.fps)]
    vf, converted = video_filter(capture, encoder, video)
    if vf:
        argv += ["-vf", vf]
    argv += encoder_args(encoder, video, gop)
    if converted:
        argv += BT709_TAGS
    elif encoder.family is EncoderChoice.NVENC:
        argv += NVENC_RGB_TAGS
    argv += [
        "-f", "segment",
        "-segment_time", f"{segment_time:.6f}",
        "-segment_format", "mpegts",
        "-segment_format_options", "mpegts_copyts=1",
        "-reset_timestamps", "0",
        "-segment_list", str(list_file),
        "-segment_list_type", "csv",
        segment_pattern(session_dir),
    ]  # fmt: skip
    return RecorderCommand(
        argv=argv,
        session_dir=session_dir,
        list_file=list_file,
        anchor=anchor,
        fps=video.fps,
        gop=gop,
        segment_time=segment_time,
        capture=capture,
        encoder=encoder,
    )
