"""FFmpeg input arguments for each screen-capture method.

* ddagrab     Desktop Duplication (Windows 8+): GPU frames, very low overhead. Default for monitors/regions.
* gfxcapture  Windows.Graphics.Capture (FFmpeg 8.1+): one window, GPU frames. Default for window capture.
* gdigrab     GDI (CPU copy): slower, but works almost everywhere. Fallback.
* x11grab     Linux/X11 (development and CI).
* test        Synthetic moving test pattern (development, CI, self-test).
"""

from __future__ import annotations

import os
import sys
from collections.abc import Sequence
from dataclasses import dataclass

from jarvis.config.schema import CaptureMethod, CaptureMode, VideoSettings
from jarvis.core.errors import RecorderError
from jarvis.platform import MonitorInfo, WindowInfo
from jarvis.recorder.capabilities import CapabilityProbe

TEST_SIZE = (1280, 720)


class CaptureUnavailableError(RecorderError):
    """This capture method cannot be used for the configured target (try the next one)."""


@dataclass(frozen=True)
class CaptureSpec:
    method: CaptureMethod
    input_args: list[str]
    gpu_frames: bool
    width: int | None
    height: int | None
    description: str
    monitor: MonitorInfo | None = None


def capture_chain(video: VideoSettings, probe: CapabilityProbe, platform: str = sys.platform) -> list[CaptureMethod]:
    """Capture methods to try, best first."""
    requested = video.capture_method
    mode = video.capture.mode
    if platform != "win32":
        if requested is CaptureMethod.TEST:
            return [CaptureMethod.TEST]
        return [CaptureMethod.X11GRAB] if probe.has_input_device("x11grab") else []
    chain: list[CaptureMethod] = []
    if requested is CaptureMethod.TEST:
        return [CaptureMethod.TEST]
    if requested is CaptureMethod.AUTO:
        if mode is CaptureMode.WINDOW and probe.has_filter("gfxcapture"):
            chain.append(CaptureMethod.GFXCAPTURE)
        if probe.has_filter("ddagrab"):
            chain.append(CaptureMethod.DDAGRAB)
    elif requested in (CaptureMethod.DDAGRAB, CaptureMethod.GFXCAPTURE):
        if probe.has_filter(requested.value):
            chain.append(requested)
    elif requested is CaptureMethod.X11GRAB:
        return []
    if probe.has_input_device("gdigrab"):
        chain.append(CaptureMethod.GDIGRAB)
    return chain


def select_monitor(monitors: Sequence[MonitorInfo], wanted: str | None) -> MonitorInfo | None:
    """The configured monitor (by device name such as ``\\\\.\\DISPLAY2``), else the primary one."""
    if wanted:
        for monitor in monitors:
            if monitor.device_name.lower() == wanted.lower():
                return monitor
    for monitor in monitors:
        if monitor.primary:
            return monitor
    return monitors[0] if monitors else None


def _even(value: int) -> int:
    return max(2, value - (value % 2))


def _region_in(monitor: MonitorInfo | None, video: VideoSettings) -> tuple[int, int, int, int]:
    """Region rectangle (x, y, w, h) relative to the monitor, clamped to it and rounded to even sizes."""
    region = video.capture.region
    x, y, w, h = region.x, region.y, region.width, region.height
    if monitor is not None:
        x = min(max(0, x), monitor.width - 16)
        y = min(max(0, y), monitor.height - 16)
        w = min(w, monitor.width - x)
        h = min(h, monitor.height - y)
    return x, y, _even(w), _even(h)


def build_capture(
    method: CaptureMethod,
    video: VideoSettings,
    *,
    monitors: Sequence[MonitorInfo] = (),
    window: WindowInfo | None = None,
    x11_display: str | None = None,
) -> CaptureSpec:
    """Input arguments (``-f ... -i ...``) for ``method``. Raises :class:`CaptureUnavailableError`."""
    fps = video.fps
    cursor = "1" if video.show_cursor else "0"
    mode = video.capture.mode
    monitor = select_monitor(monitors, video.capture.monitor)
    width: int | None
    height: int | None

    if method is CaptureMethod.TEST:
        width, height = TEST_SIZE
        source = f"testsrc2=size={width}x{height}:rate={fps},realtime"
        return CaptureSpec(
            method, ["-f", "lavfi", "-i", source], False, width, height, f"test pattern {width}x{height}"
        )

    if method is CaptureMethod.DDAGRAB:
        if monitor is not None and monitor.adapter_index != 0:
            raise CaptureUnavailableError(
                f"{monitor.device_name} is connected to a secondary graphics adapter ({monitor.adapter_name}); "
                "Desktop Duplication through FFmpeg only reaches monitors of the primary adapter."
            )
        if mode is CaptureMode.WINDOW:
            raise CaptureUnavailableError("Desktop Duplication captures monitors, not single windows.")
        options = [f"output_idx={monitor.output_index if monitor else 0}", f"framerate={fps}", f"draw_mouse={cursor}"]
        width = monitor.width if monitor else None
        height = monitor.height if monitor else None
        what = monitor.device_name if monitor else "primary monitor"
        if mode is CaptureMode.REGION:
            x, y, width, height = _region_in(monitor, video)
            options += [f"video_size={width}x{height}", f"offset_x={x}", f"offset_y={y}"]
            what += f" region {width}x{height}+{x}+{y}"
        source = "ddagrab=" + ":".join(options)
        return CaptureSpec(
            method, ["-f", "lavfi", "-i", source], True, width, height, f"Desktop Duplication: {what}", monitor
        )

    if method is CaptureMethod.GFXCAPTURE:
        if mode is not CaptureMode.WINDOW:
            raise CaptureUnavailableError("gfxcapture is only used for window capture.")
        if window is None:
            raise CaptureUnavailableError("The window to capture was not found (is the game running?).")
        options = [f"hwnd={window.hwnd}", f"max_framerate={fps}", f"capture_cursor={cursor}"]
        source = "gfxcapture=" + ":".join(options)
        return CaptureSpec(
            method,
            ["-f", "lavfi", "-i", source],
            True,
            _even(window.width),
            _even(window.height),
            f"Windows.Graphics.Capture: window '{window.title}'",
        )

    if method is CaptureMethod.GDIGRAB:
        args = ["-f", "gdigrab", "-framerate", str(fps), "-draw_mouse", cursor]
        if mode is CaptureMode.WINDOW:
            if window is None:
                raise CaptureUnavailableError("The window to capture was not found (is the game running?).")
            return CaptureSpec(
                method,
                [*args, "-i", f"title={window.title}"],
                False,
                _even(window.width),
                _even(window.height),
                f"GDI: window '{window.title}'",
            )
        if monitor is None:
            return CaptureSpec(method, [*args, "-i", "desktop"], False, None, None, "GDI: whole desktop")
        left, top, width, height = monitor.left, monitor.top, _even(monitor.width), _even(monitor.height)
        if mode is CaptureMode.REGION:
            x, y, width, height = _region_in(monitor, video)
            left, top = monitor.left + x, monitor.top + y
        args += ["-offset_x", str(left), "-offset_y", str(top), "-video_size", f"{width}x{height}", "-i", "desktop"]
        return CaptureSpec(method, args, False, width, height, f"GDI: {width}x{height} at ({left},{top})", monitor)

    if method is CaptureMethod.X11GRAB:
        display = x11_display or os.environ.get("DISPLAY")
        if not display:
            raise CaptureUnavailableError("No X11 display to capture (DISPLAY is not set).")
        args = ["-f", "x11grab", "-framerate", str(fps), "-draw_mouse", cursor]
        if mode is CaptureMode.REGION:
            region = video.capture.region
            width, height = _even(region.width), _even(region.height)
            return CaptureSpec(
                method,
                [*args, "-video_size", f"{width}x{height}", "-i", f"{display}+{region.x},{region.y}"],
                False,
                width,
                height,
                f"X11 {display} region {width}x{height}+{region.x}+{region.y}",
            )
        return CaptureSpec(method, [*args, "-i", display], False, None, None, f"X11 display {display}")

    raise CaptureUnavailableError(f"Capture method {method.value} is not available here.")
