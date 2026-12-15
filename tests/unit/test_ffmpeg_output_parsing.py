"""Parsing FFmpeg's text output: capability listings, progress blocks and error classification."""

from __future__ import annotations

import pytest

from jarvis.recorder.capabilities import parse_encoders, parse_filters, parse_input_devices, parse_input_protocols
from jarvis.recorder.diagnostics import FailureKind, classify_failure, summarize
from jarvis.recorder.ffmpeg import parse_version
from jarvis.recorder.process import Progress, apply_progress_block

FILTERS = """Filters:
  T.. = Timeline support
  .S. = Slice threading
  | = Source or sink filter
 ... abench            A->A       Benchmark part of a filtergraph.
 ..C realtime          V->V       Slow down filtering to match realtime.
 ... ddagrab           |->V       Grab Windows Desktop images using Desktop Duplication API
 ... gfxcapture        |->V       Capture a window or monitor using Windows.Graphics.Capture.
"""

ENCODERS = """Encoders:
 V..... = Video
 A..... = Audio
 ------
 V....D libx264              libx264 H.264 / AVC / MPEG-4 AVC / MPEG-4 part 10 (codec h264)
 V....D h264_nvenc           NVIDIA NVENC H.264 encoder (codec h264)
 A....D aac                  AAC (Advanced Audio Coding)
"""

PROTOCOLS = """Supported file protocols:
Input:
  async
  concat
  concatf
Output:
  file
  pipe
"""

DEVICES = """Devices:
 D. = Demuxing supported
 .E = Muxing supported
 ---
 D  dshow           DirectShow capture
 D  gdigrab         GDI API Windows frame grabber
 D  lavfi           Libavfilter virtual input device
  E sdl,sdl2        SDL2 output device
"""


def test_capability_parsers() -> None:
    assert parse_filters(FILTERS) == {"abench", "realtime", "ddagrab", "gfxcapture"}
    assert parse_encoders(ENCODERS) == {"libx264", "h264_nvenc", "aac"}
    assert parse_input_protocols(PROTOCOLS) == {"async", "concat", "concatf"}
    assert parse_input_devices(DEVICES) == {"dshow", "gdigrab", "lavfi"}


@pytest.mark.parametrize(
    ("version", "expected"),
    [
        ("7.1-essentials_build-www.gyan.dev", (7, 1)),
        ("6.1.1-3ubuntu5", (6, 1)),
        ("n8.0", (8, 0)),
        ("N-118000-gabc", None),
    ],
)
def test_parse_version(version: str, expected: tuple[int, int] | None) -> None:
    assert parse_version(version) == expected


def test_progress_block() -> None:
    block = {
        "frame": "600",
        "fps": "59.94",
        "drop_frames": "2",
        "dup_frames": "5",
        "speed": "1.00x",
        "out_time_us": "10000000",
        "progress": "continue",
    }
    progress = apply_progress_block(Progress(), block, now=12.0)
    assert (progress.frame, progress.fps, progress.drop_frames, progress.dup_frames) == (600, 59.94, 2, 5)
    assert progress.speed == 1.0 and progress.out_time_s == 10.0 and progress.updated == 12.0
    empty = apply_progress_block(progress, {"out_time_us": "N/A", "speed": "N/A"}, now=13.0)
    assert empty.out_time_s is None and empty.speed is None


@pytest.mark.parametrize(
    ("lines", "kind"),
    [
        (["[h264_nvenc @ 000001] [error] OpenEncodeSessionEx failed: unsupported device (2)"], FailureKind.ENCODER),
        (["[error] No NVENC capable devices found"], FailureKind.ENCODER),
        (["[Parsed_ddagrab_0 @ 0000] [error] DuplicateOutput failed: 887a0004"], FailureKind.CAPTURE),
        (["[gdigrab @ 0000] [error] Can't find window 'Game'"], FailureKind.CAPTURE),
        (["[segment @ 0x1] [error] Failed to open segment: No space left on device"], FailureKind.DISK_FULL),
        (["[Parsed_ddagrab_0 @ 0] [error] AcquireNextFrame failed: DXGI_ERROR_ACCESS_LOST"], FailureKind.ACCESS_LOST),
        (["[error] Error while filtering: Output changed"], FailureKind.OUTPUT_CHANGED),
        (["[error] Something unexpected"], FailureKind.UNKNOWN),
    ],
)
def test_classify_failure(lines: list[str], kind: FailureKind) -> None:
    assert classify_failure(lines) is kind


def test_summarize_prefers_error_lines() -> None:
    lines = ["[warning] slow", "[h264_nvenc @ 1] [error] No capable devices found", "[fatal] Conversion failed!"]
    assert summarize(lines) == "[h264_nvenc @ 1] [error] No capable devices found | Conversion failed!"
