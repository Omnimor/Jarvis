"""``jarvis selftest``: checks the parts of Jarvis that depend on this PC and writes a report.

It covers what automated tests on hosted CI machines cannot: the real GPU encoder (NVENC), capture of the
real monitor, saving a clip from it, and global hotkey delivery.
"""

from __future__ import annotations

import logging
import platform
import shutil
import sys
import threading
import time
from collections.abc import Callable
from dataclasses import dataclass
from enum import StrEnum
from pathlib import Path

from jarvis import __version__
from jarvis.config.schema import AppConfig
from jarvis.config.store import ConfigStore
from jarvis.core.clock import wall_time
from jarvis.core.controller import resolve_buffer_dir, resolve_clips_dir
from jarvis.core.errors import JarvisError
from jarvis.core.events import ClipFailed, ClipSaved, Event, EventBus, Notice
from jarvis.core.paths import AppPaths
from jarvis.core.triggers import TriggerRequest, TriggerSource
from jarvis.recorder.capabilities import CapabilityProbe
from jarvis.recorder.exporter import Exporter, probe_file
from jarvis.recorder.ffmpeg import FFmpegInfo, find_ffmpeg
from jarvis.recorder.replay_buffer import RecorderState, ReplayBuffer
from jarvis.recorder.scheduler import SaveScheduler
from jarvis.recorder.segments import disk_free

log = logging.getLogger(__name__)

TEST_HOTKEY = "Ctrl+Alt+Shift+F11"


class Status(StrEnum):
    PASS = "PASS"
    WARN = "WARN"
    FAIL = "FAIL"
    SKIP = "SKIP"
    INFO = "INFO"


@dataclass(frozen=True)
class Check:
    status: Status
    name: str
    detail: str = ""

    def line(self) -> str:
        return f"[{self.status.value}] {self.name}" + (f": {self.detail}" if self.detail else "")


class Report:
    def __init__(self, say: Callable[[str], None]) -> None:
        self.checks: list[Check] = []
        self._say = say

    def add(self, status: Status, name: str, detail: str = "") -> Check:
        check = Check(status, name, detail)
        self.checks.append(check)
        self._say(check.line())
        return check

    @property
    def failed(self) -> bool:
        return any(c.status is Status.FAIL for c in self.checks)


def run_selftest(
    paths: AppPaths, store: ConfigStore, report_path: Path, *, quick: bool = False, say: Callable[[str], None] = print
) -> int:
    report = Report(say)
    config = store.config
    report.add(Status.INFO, "Jarvis", f"{__version__} on Python {platform.python_version()} ({platform.platform()})")
    if sys.platform == "win32":
        from jarvis.platform import win32

        report.add(Status.INFO, "Running as administrator", "yes" if win32.is_elevated() else "no")
    report.add(Status.PASS, "Settings", str(store.path))

    info = _check_ffmpeg(report, config, paths)
    if info is not None:
        probe = CapabilityProbe(info, paths.cache_dir / "capabilities.json")
        _check_features(report, probe)
        _check_displays(report)
        _check_encoders(report, probe)
        if quick:
            report.add(Status.SKIP, "Recording test", "skipped (--quick)")
        else:
            _check_recording(report, config, paths, info, probe)
    _check_hotkeys(report, config)
    _check_disk(report, config, paths)

    passed = sum(c.status is Status.PASS for c in report.checks)
    warned = sum(c.status is Status.WARN for c in report.checks)
    failed = sum(c.status is Status.FAIL for c in report.checks)
    summary = f"Summary: {passed} passed, {warned} warnings, {failed} failed"
    say(summary)
    text = "\n".join(
        [f"Jarvis self-test {time.strftime('%Y-%m-%d %H:%M:%S')}", *(c.line() for c in report.checks), summary]
    )
    try:
        report_path.write_text(text + "\n", encoding="utf-8")
        say(f"Report written to {report_path}")
    except OSError as exc:
        say(f"Could not write the report to {report_path}: {exc}")
    return 1 if report.failed else 0


def _check_ffmpeg(report: Report, config: AppConfig, paths: AppPaths) -> FFmpegInfo | None:
    try:
        info = find_ffmpeg(config.advanced.ffmpeg_path, paths)
    except JarvisError as exc:
        report.add(Status.FAIL, "FFmpeg", exc.user_message.replace("\n", " "))
        return None
    report.add(Status.PASS, "FFmpeg", f"{info.version} ({info.source}) {info.ffmpeg}")
    if info.ffprobe is None:
        report.add(Status.WARN, "ffprobe", "not found: saved clips cannot be verified")
    return info


def _check_features(report: Report, probe: CapabilityProbe) -> None:
    windows = sys.platform == "win32"
    for name, ok, required in (
        ("ddagrab (Desktop Duplication)", probe.has_filter("ddagrab"), windows),
        ("gdigrab (GDI capture fallback)", probe.has_input_device("gdigrab"), windows),
        ("gfxcapture (window capture)", probe.has_filter("gfxcapture"), False),
        ("concatf (clip export)", probe.has_protocol("concatf"), True),
    ):
        status = Status.PASS if ok else (Status.FAIL if required else Status.WARN)
        report.add(status, f"FFmpeg feature {name}", "available" if ok else "missing")


def _check_displays(report: Report) -> None:
    if sys.platform != "win32":
        report.add(Status.SKIP, "Monitors", "only checked on Windows")
        return
    from jarvis.platform import win32

    try:
        adapters, monitors = win32.enumerate_dxgi()
    except OSError as exc:
        report.add(Status.FAIL, "Monitors", f"DXGI enumeration failed: {exc}")
        return
    for adapter in adapters:
        report.add(Status.INFO, f"GPU {adapter.index}", f"{adapter.name} ({adapter.vendor})")
    if not monitors:
        report.add(Status.WARN, "Monitors", "no monitor attached to the desktop was found")
    for monitor in monitors:
        status = Status.WARN if monitor.hdr else Status.PASS
        note = " - HDR is on: SDR recordings may look washed out" if monitor.hdr else ""
        report.add(status, f"Monitor {monitor.index}", monitor.describe() + note)


def _check_encoders(report: Report, probe: CapabilityProbe) -> None:
    any_hardware = False
    for name in ("h264_nvenc", "hevc_nvenc", "av1_nvenc", "h264_amf", "h264_qsv"):
        if not probe.has_encoder(name):
            continue
        ok = probe.encoder_works(name, retest=True)
        any_hardware |= ok
        detail = "works" if ok else f"not usable here ({probe.encoder_detail(name) or 'test encode failed'})"
        report.add(Status.PASS if ok else Status.INFO, f"Encoder {name}", detail)
    if probe.encoder_works("libx264"):
        report.add(Status.PASS, "Encoder libx264 (CPU fallback)", "works")
    else:
        report.add(Status.WARN, "Encoder libx264 (CPU fallback)", "missing from this FFmpeg build")
    if not any_hardware:
        report.add(
            Status.WARN, "GPU encoding", "no hardware encoder works: recording uses the CPU (higher load while gaming)"
        )


def _check_recording(
    report: Report, config: AppConfig, paths: AppPaths, info: FFmpegInfo, probe: CapabilityProbe
) -> None:
    work = paths.cache_dir / "selftest"
    shutil.rmtree(work, ignore_errors=True)
    buffer_dir, clips_dir = work / "buffer", work / "clips"
    bus = EventBus()
    results: list[Event] = []
    done = threading.Event()
    notices: list[str] = []

    def on_event(event: Event) -> None:
        if isinstance(event, ClipSaved | ClipFailed):
            results.append(event)
            done.set()
        elif isinstance(event, Notice):
            notices.append(event.message)

    bus.subscribe(Event, on_event)
    video = config.video
    buffer = ReplayBuffer(
        ffmpeg=info, probe=probe, bus=bus, buffer_dir=buffer_dir, logs_dir=paths.logs_dir,
        video=video, buffer_seconds=30.0, recorder_priority=config.advanced.recorder_priority.value,
    )  # fmt: skip
    scheduler = SaveScheduler(buffer, Exporter(info, paths.work_dir, paths.logs_dir), bus)
    buffer.start()
    try:
        deadline = time.monotonic() + 40
        while buffer.state is not RecorderState.RECORDING and time.monotonic() < deadline:
            if buffer.state is RecorderState.ERROR:
                break
            time.sleep(0.2)
        if buffer.state is not RecorderState.RECORDING:
            report.add(Status.FAIL, "Recording", f"did not start ({buffer.state_detail or buffer.state.value})")
            for message in notices:
                report.add(Status.INFO, "Recorder message", message)
            return
        capture, encoder = buffer.current_capture(), buffer.current_encoder()
        report.add(
            Status.PASS,
            "Recording started",
            f"{capture.description if capture else '?'} | {encoder.label if encoder else '?'}",
        )
        cpu = _sample_cpu(buffer, seconds=5.0)
        progress = buffer.progress()
        if progress is not None:
            dropped = progress.drop_frames
            status = Status.PASS if progress.fps >= video.fps * 0.9 and dropped <= video.fps else Status.WARN
            report.add(
                status,
                "Recording speed",
                f"{progress.fps:.1f} fps of {video.fps} requested, {progress.dup_frames} duplicated / {dropped} "
                f"dropped frames so far, FFmpeg CPU {cpu}",
            )
        triggered = wall_time()
        scheduler.submit(
            TriggerRequest(TriggerSource.CONSOLE, 4.0, triggered),
            config=config, output_dir=clips_dir, game="SelfTest", profile="Default",
        )  # fmt: skip
        if not done.wait(45):
            report.add(Status.FAIL, "Clip save", "no clip after 45 s")
            return
        result = results[0]
        if isinstance(result, ClipFailed):
            report.add(Status.FAIL, "Clip save", result.reason)
            return
        assert isinstance(result, ClipSaved)
        latency = wall_time() - triggered
        detail = f"{result.duration:.2f} s clip in {latency:.1f} s"
        if info.ffprobe:
            probed = probe_file(info.ffprobe, result.path)
            detail += f", {probed.video_codec} {probed.width}x{probed.height}"
        ok = 4.0 <= result.duration <= 4.0 + video.keyframe_interval_s + 0.2
        report.add(Status.PASS if ok else Status.WARN, "Clip save", detail)
    finally:
        scheduler.shutdown(10)
        buffer.stop()
        shutil.rmtree(work, ignore_errors=True)
    for message in notices:
        report.add(Status.INFO, "Recorder message", message)


def _sample_cpu(buffer: ReplayBuffer, seconds: float) -> str:
    """CPU use of the recorder FFmpeg process (100% = one core)."""
    import psutil

    time.sleep(1.0)
    pid = buffer.recorder_pid()
    if pid is None:
        time.sleep(seconds)
        return "unknown"
    try:
        proc = psutil.Process(pid)
        proc.cpu_percent(None)
        time.sleep(seconds)
        return f"{proc.cpu_percent(None):.0f}% of one core"
    except psutil.Error:
        return "unknown"


def _check_hotkeys(report: Report, config: AppConfig) -> None:
    if sys.platform != "win32":
        report.add(Status.SKIP, "Global hotkeys", "only available on Windows")
        return
    from jarvis.hotkeys.keys import MODIFIER_VKS, parse_hotkey
    from jarvis.hotkeys.win32_backend import Win32HotkeyBackend
    from jarvis.platform import win32

    fired = threading.Event()
    backend = Win32HotkeyBackend(lambda action: fired.set() if action == "test" else None)
    backend.start()
    try:
        test = parse_hotkey(TEST_HOTKEY)
        errors = backend.apply({"test": test})
        if errors:
            report.add(Status.WARN, "Hotkey delivery", f"{TEST_HOTKEY} could not be registered: {errors['test']}")
        else:
            modifiers = [MODIFIER_VKS[m][0] for m in sorted(test.modifiers)]
            win32.send_key_combo(test.vk, modifiers)
            ok = fired.wait(3)
            report.add(
                Status.PASS if ok else Status.FAIL,
                "Hotkey delivery",
                f"{TEST_HOTKEY} {'received' if ok else 'was not received'} (RegisterHotKey + simulated key press)",
            )
        configured = {a: parse_hotkey(t) for a, t in config.hotkeys.bindings().items() if t and a != "push_to_listen"}
        errors = backend.apply(configured)
        for action, hotkey in configured.items():
            if action in errors:
                report.add(Status.WARN, f"Hotkey {hotkey} ({action})", f"{errors[action]} (is Jarvis already running?)")
            else:
                report.add(Status.PASS, f"Hotkey {hotkey} ({action})", "available")
    finally:
        backend.stop()


def _check_disk(report: Report, config: AppConfig, paths: AppPaths) -> None:
    for label, folder in (
        ("Buffer folder", resolve_buffer_dir(config, paths)),
        ("Clips folder", resolve_clips_dir(config)),
    ):
        probe_dir = folder if folder.exists() else folder.parent
        free = disk_free(probe_dir) if probe_dir.exists() else None
        if free is None:
            report.add(Status.WARN, label, f"{folder} (free space unknown)")
            continue
        status = Status.PASS if free > 5 * 1024**3 else Status.WARN
        report.add(status, label, f"{folder} ({free / 1024**3:.1f} GB free)")
