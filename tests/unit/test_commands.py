"""Golden tests for the FFmpeg command lines (no FFmpeg needed)."""

from __future__ import annotations

from pathlib import Path
from typing import Any

import pytest

from jarvis.config.schema import (
    CaptureMethod,
    CaptureMode,
    Codec,
    EncoderChoice,
    RateControl,
    VideoSettings,
)
from jarvis.platform import MonitorInfo, WindowInfo
from jarvis.recorder.capture import CaptureUnavailableError, build_capture, capture_chain, select_monitor
from jarvis.recorder.command import build_recorder_command, gop_frames, video_filter
from jarvis.recorder.encoders import EncoderSpec, candidate_encoders, encoder_args, resolve_encoders, spec


class FakeProbe:
    def __init__(
        self,
        filters: set[str] = frozenset(),  # type: ignore[assignment]
        devices: set[str] = frozenset(),  # type: ignore[assignment]
        working: set[str] = frozenset(),  # type: ignore[assignment]
    ) -> None:
        self.filters, self.devices, self.working = set(filters), set(devices), set(working)

    def has_filter(self, name: str) -> bool:
        return name in self.filters

    def has_input_device(self, name: str) -> bool:
        return name in self.devices

    def encoder_works(self, name: str, *, retest: bool = False) -> bool:
        return name in self.working


def video(**changes: Any) -> VideoSettings:
    return VideoSettings.model_validate(changes)


PRIMARY = MonitorInfo(0, 0, 0, r"\\.\DISPLAY1", "NVIDIA GeForce RTX 4070", 0x10DE, 0, 0, 2560, 1440)
SECOND = MonitorInfo(1, 0, 1, r"\\.\DISPLAY2", "NVIDIA GeForce RTX 4070", 0x10DE, 2560, 0, 4480, 1080)
OTHER_GPU = MonitorInfo(2, 1, 0, r"\\.\DISPLAY3", "Intel UHD 770", 0x8086, -1920, 0, 0, 1080)

# --------------------------------------------------------------------------- encoders


def test_auto_prefers_the_capture_gpu_vendor_and_ends_with_x264() -> None:
    names = [c.name for c in candidate_encoders(EncoderChoice.AUTO, Codec.H264, "nvidia")]
    assert names == ["h264_nvenc", "h264_amf", "h264_qsv", "libx264"]
    names = [c.name for c in candidate_encoders(EncoderChoice.AUTO, Codec.H264, "intel")]
    assert names[0] == "h264_qsv"


def test_unavailable_codec_falls_back_to_gpu_h264_before_cpu() -> None:
    names = [c.name for c in candidate_encoders(EncoderChoice.NVENC, Codec.AV1, "nvidia")]
    assert names == ["av1_nvenc", "h264_nvenc", "libx264"]
    probe = FakeProbe(working={"h264_nvenc", "libx264"})
    resolved = resolve_encoders(EncoderChoice.NVENC, Codec.AV1, probe, "nvidia")  # type: ignore[arg-type]
    assert [c.name for c in resolved] == ["h264_nvenc", "libx264"]


def test_explicit_x264_with_hevc_uses_x265_then_x264() -> None:
    assert [c.name for c in candidate_encoders(EncoderChoice.X264, Codec.HEVC)] == ["libx265", "libx264"]


@pytest.mark.parametrize(
    ("rc", "expected"),
    [
        (RateControl.CQP, ["-rc", "constqp", "-qp", "23"]),
        (RateControl.CBR, ["-rc", "cbr", "-b:v", "40000k", "-maxrate", "40000k", "-bufsize", "80000k"]),
        (RateControl.VBR, ["-rc", "vbr", "-b:v", "40000k", "-maxrate", "60000k", "-bufsize", "120000k"]),
    ],
)
def test_nvenc_arguments(rc: RateControl, expected: list[str]) -> None:
    args = encoder_args(spec(EncoderChoice.NVENC, Codec.H264), video(rate_control=rc), gop=60)
    assert args[:2] == ["-c:v", "h264_nvenc"]
    assert args[2:14] == [
        "-preset",
        "p5",
        "-tune",
        "hq",
        "-bf",
        "0",
        "-g",
        "60",
        "-forced-idr",
        "1",
        "-no-scenecut",
        "1",
    ]
    assert args[14:] == expected


def test_x264_arguments_fix_the_gop() -> None:
    args = encoder_args(spec(EncoderChoice.X264, Codec.H264), video(rate_control=RateControl.CQP, quality=20), gop=120)
    joined = " ".join(args)
    assert "-g 120 -keyint_min 120 -sc_threshold 0" in joined
    assert "-bf 0" in joined
    assert args[-2:] == ["-crf", "20"]


@pytest.mark.parametrize("family", [EncoderChoice.AMF, EncoderChoice.QSV])
def test_other_gpu_encoders_disable_b_frames(family: EncoderChoice) -> None:
    args = encoder_args(spec(family, Codec.HEVC), video(), gop=60)
    assert args[1].startswith("hevc_")
    assert "-bf" in args and args[args.index("-bf") + 1] == "0"
    assert args[args.index("-g") + 1] == "60"


def test_gop_follows_keyframe_interval() -> None:
    assert gop_frames(video(fps=144, keyframe_interval_s=1.0)) == 144
    assert gop_frames(video(fps=60, keyframe_interval_s=0.5)) == 30


# --------------------------------------------------------------------------- capture


def test_capture_chain_on_windows() -> None:
    probe = FakeProbe(filters={"ddagrab", "gfxcapture"}, devices={"gdigrab"})
    assert capture_chain(video(), probe, "win32") == [CaptureMethod.DDAGRAB, CaptureMethod.GDIGRAB]  # type: ignore[arg-type]
    window = video(capture={"mode": "window", "window_title": "Game"})
    assert capture_chain(window, probe, "win32") == [  # type: ignore[arg-type]
        CaptureMethod.GFXCAPTURE,
        CaptureMethod.DDAGRAB,
        CaptureMethod.GDIGRAB,
    ]
    old_ffmpeg = FakeProbe(filters=set(), devices={"gdigrab"})
    assert capture_chain(video(), old_ffmpeg, "win32") == [CaptureMethod.GDIGRAB]  # type: ignore[arg-type]
    assert capture_chain(video(capture_method="test"), probe, "win32") == [CaptureMethod.TEST]  # type: ignore[arg-type]


def test_capture_chain_elsewhere() -> None:
    probe = FakeProbe(devices={"x11grab"})
    assert capture_chain(video(), probe, "linux") == [CaptureMethod.X11GRAB]  # type: ignore[arg-type]
    assert capture_chain(video(), FakeProbe(), "linux") == []  # type: ignore[arg-type]


def test_select_monitor() -> None:
    monitors = [SECOND, PRIMARY]
    assert select_monitor(monitors, None) is PRIMARY
    assert select_monitor(monitors, r"\\.\display2") is SECOND
    assert select_monitor(monitors, r"\\.\DISPLAY9") is PRIMARY
    assert select_monitor([], None) is None


def test_ddagrab_monitor_and_region() -> None:
    spec_ = build_capture(
        CaptureMethod.DDAGRAB, video(capture={"monitor": r"\\.\DISPLAY2"}), monitors=[PRIMARY, SECOND]
    )
    assert spec_.input_args == ["-f", "lavfi", "-i", "ddagrab=output_idx=1:framerate=60:draw_mouse=1"]
    assert (spec_.width, spec_.height, spec_.gpu_frames) == (1920, 1080, True)
    region = video(
        capture={"mode": "region", "region": {"x": 100, "y": 50, "width": 1281, "height": 721}}, show_cursor=False
    )
    spec_ = build_capture(CaptureMethod.DDAGRAB, region, monitors=[PRIMARY])
    assert spec_.input_args[-1] == (
        "ddagrab=output_idx=0:framerate=60:draw_mouse=0:video_size=1280x720:offset_x=100:offset_y=50"
    )


def test_ddagrab_refuses_monitors_on_another_gpu() -> None:
    with pytest.raises(CaptureUnavailableError, match="secondary graphics adapter"):
        build_capture(CaptureMethod.DDAGRAB, video(capture={"monitor": r"\\.\DISPLAY3"}), monitors=[PRIMARY, OTHER_GPU])


def test_gdigrab_uses_desktop_coordinates() -> None:
    spec_ = build_capture(
        CaptureMethod.GDIGRAB, video(capture={"monitor": r"\\.\DISPLAY2"}), monitors=[PRIMARY, SECOND]
    )
    args = spec_.input_args
    assert args[args.index("-offset_x") + 1] == "2560"
    assert args[args.index("-video_size") + 1] == "1920x1080"
    assert args[-2:] == ["-i", "desktop"]


def test_window_capture() -> None:
    target = video(capture={"mode": CaptureMode.WINDOW.value, "window_exe": "game.exe"})
    window = WindowInfo(hwnd=0x1234, title="My Game", pid=10, exe="game.exe", left=0, top=0, right=1601, bottom=901)
    gfx = build_capture(CaptureMethod.GFXCAPTURE, target, window=window)
    assert gfx.input_args[-1] == "gfxcapture=hwnd=4660:max_framerate=60:capture_cursor=1"
    assert (gfx.width, gfx.height) == (1600, 900)
    gdi = build_capture(CaptureMethod.GDIGRAB, target, window=window)
    assert gdi.input_args[-2:] == ["-i", "title=My Game"]
    with pytest.raises(CaptureUnavailableError):
        build_capture(CaptureMethod.GFXCAPTURE, target, window=None)


# --------------------------------------------------------------------------- full command


def nvenc() -> EncoderSpec:
    return spec(EncoderChoice.NVENC, Codec.H264)


def test_gpu_frames_go_straight_into_nvenc() -> None:
    capture = build_capture(CaptureMethod.DDAGRAB, video(), monitors=[PRIMARY])
    assert video_filter(capture, nvenc(), video()) == (None, False)


def test_scaling_and_cpu_encoders_convert_with_bt709() -> None:
    capture = build_capture(CaptureMethod.DDAGRAB, video(), monitors=[PRIMARY])
    vf, converted = video_filter(capture, nvenc(), video(resolution="1920x1080"))
    assert converted
    assert vf == (
        "hwdownload,format=bgra,scale=w=1920:h=1080:force_original_aspect_ratio=decrease:force_divisible_by=2:"
        "out_color_matrix=bt709:out_range=tv,format=nv12"
    )
    x264 = spec(EncoderChoice.X264, Codec.H264)
    vf, _ = video_filter(capture, x264, video())
    assert vf == "hwdownload,format=bgra,scale=out_color_matrix=bt709:out_range=tv,format=yuv420p"
    same_size = video(resolution="2560x1440")
    assert video_filter(capture, nvenc(), same_size) == (None, False)


def test_recorder_command_layout(tmp_path: Path) -> None:
    settings = video()
    capture = build_capture(CaptureMethod.DDAGRAB, settings, monitors=[PRIMARY])
    command = build_recorder_command(
        Path("ffmpeg"), capture, nvenc(), settings, session_dir=tmp_path, anchor=1_800_000_000
    )
    argv = command.argv
    joined = " ".join(argv)
    # wall-clock timestamps, shifted by the anchor, applied to the capture input
    assert argv.index("-use_wallclock_as_timestamps") < argv.index("-itsoffset") < argv.index("-i")
    assert argv[argv.index("-itsoffset") + 1] == "-1800000000"
    # constant frame rate without an explicit -fps_mode (see command.py)
    assert "-copyts -r 60" in joined and "-fps_mode" not in argv
    assert "-segment_time 0.500000" in joined
    assert "-segment_format_options mpegts_copyts=1" in joined
    assert "-reset_timestamps 0" in joined
    assert "-color_primaries bt709" in joined and "-colorspace" not in argv
    assert argv[-1] == str(tmp_path / "seg_%06d.ts")
    assert command.list_file == tmp_path / "segments.csv"
    assert command.gop == 60
