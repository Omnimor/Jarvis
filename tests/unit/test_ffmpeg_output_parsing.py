"""Parsing FFmpeg's text output: capability listings, progress blocks and error classification."""

from __future__ import annotations

from pathlib import Path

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


# FFmpeg 9 dropped the "C" (command support) flag column
FILTERS_V9 = """Filters:
  T.. = Timeline support
  .S. = Slice threading
  A = Audio input/output
  V = Video input/output
  N = Dynamic number and/or type of input/output
  | = Source or sink filter
  ------
 .. abench            A->A       Benchmark part of a filtergraph.
 TS colorspace        V->V       Convert between colorspaces.
 .. ddagrab           |->V       Grab Windows Desktop images using Desktop Duplication API
 .. gfxcapture        |->V       Capture a window or monitor using Windows.Graphics.Capture.
 .. nullsink          V->|       Do absolutely nothing with the input video.
"""


def test_capability_parsers() -> None:
    assert parse_filters(FILTERS) == {"abench", "realtime", "ddagrab", "gfxcapture"}
    assert parse_filters(FILTERS_V9) == {"abench", "colorspace", "ddagrab", "gfxcapture", "nullsink"}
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
    assert summarize(lines) == "[h264_nvenc] No capable devices found"


def test_summarize_finds_the_root_cause_of_a_failed_test_encode() -> None:
    # FFmpeg 9 on a PC without an NVIDIA driver (-loglevel error, so no level tags)
    lines = [
        "[h264_nvenc @ 0000029a427425c0] Cannot load nvcuda.dll",
        "[vost#0:0/h264_nvenc @ 0000029a427425c0] Error while opening encoder - maybe incorrect parameters",
        "[vost#0:0/h264_nvenc @ 0000029a427425c0] Task finished with error: Invalid argument",
        "[vost#0:0/h264_nvenc @ 0000029a427425c0] Terminating thread with error: Invalid argument",
        "[out#0/null @ 0000029a42693d40] Nothing was written into output file, because at least one of its streams",
    ]
    assert summarize(lines, limit=2) == "[h264_nvenc] Cannot load nvcuda.dll"


def test_summarize_keeps_the_reason_an_input_could_not_be_opened() -> None:
    lines = [
        "[Parsed_ddagrab_0 @ 0x55] [error] DuplicateOutput failed: 0x887a0004",
        "[in#0 @ 0x56] [error] Error opening input: Function not implemented",
        "[error] Error opening input file ddagrab=output_idx=0.",
        "[fatal] Error opening input files: Function not implemented",
    ]
    assert summarize(lines) == (
        "[Parsed_ddagrab_0] DuplicateOutput failed: 0x887a0004 | [in#0] Error opening input: Function not implemented"
    )


def test_summarize_falls_back_to_the_last_lines() -> None:
    assert summarize(["[fatal] Conversion failed!"]) == "Conversion failed!"
    assert summarize([]) == ""


def test_probe_asks_ffmpeg_per_filter_when_the_listing_looks_wrong(
    monkeypatch: pytest.MonkeyPatch, tmp_path: Path
) -> None:
    from jarvis.recorder import capabilities
    from jarvis.recorder.ffmpeg import FFmpegInfo

    asked: list[str] = []
    empty = capabilities.Listing(frozenset(), frozenset(), frozenset(), frozenset())
    monkeypatch.setattr(capabilities, "read_listing", lambda _ffmpeg: empty)
    monkeypatch.setattr(capabilities, "filter_exists", lambda _ffmpeg, name: asked.append(name) or name == "ddagrab")
    probe = capabilities.CapabilityProbe(FFmpegInfo(tmp_path / "ffmpeg", None, "9.1", "test"))
    assert probe.has_filter("ddagrab") and probe.has_filter("ddagrab")
    assert not probe.has_filter("gfxcapture")
    assert asked == ["ddagrab", "gfxcapture"]  # answers are cached


def test_probe_uses_a_plausible_listing(monkeypatch: pytest.MonkeyPatch, tmp_path: Path) -> None:
    from jarvis.recorder import capabilities
    from jarvis.recorder.ffmpeg import FFmpegInfo

    names = frozenset({f"f{i}" for i in range(capabilities.MIN_PLAUSIBLE_FILTERS)} | {"ddagrab"})
    monkeypatch.setattr(
        capabilities, "read_listing", lambda _ffmpeg: capabilities.Listing(names, frozenset(), frozenset(), frozenset())
    )
    monkeypatch.setattr(capabilities, "filter_exists", lambda *_args: pytest.fail("should not be called"))
    probe = capabilities.CapabilityProbe(FFmpegInfo(tmp_path / "ffmpeg", None, "9.1", "test"))
    assert probe.has_filter("ddagrab") and not probe.has_filter("gfxcapture")
