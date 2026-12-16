"""Command-line interface (phase 1). ``python -m jarvis --help`` lists the commands."""

from __future__ import annotations

import argparse
import contextlib
import json
import logging
import os
import platform
import queue
import sys
import threading
import time
from collections.abc import Sequence
from pathlib import Path
from typing import Any

from jarvis import __version__
from jarvis.config.schema import CaptureMethod, CaptureMode, Codec, EncoderChoice
from jarvis.config.store import ConfigStore, LoadReport, config_to_json, parse_cli_value
from jarvis.core.controller import Controller, resolve_buffer_dir, resolve_clips_dir
from jarvis.core.errors import FFmpegNotFoundError, JarvisError
from jarvis.core.events import (
    ClipFailed,
    ClipQueued,
    ClipSaved,
    Event,
    EventBus,
    Notice,
    RecorderStateChanged,
    TriggerIgnored,
)
from jarvis.core.logging_setup import install_exception_hooks, setup_logging
from jarvis.core.paths import AppPaths, default_paths
from jarvis.core.triggers import TriggerSource
from jarvis.recorder.capabilities import CapabilityProbe
from jarvis.recorder.ffmpeg import FFmpegInfo, download_ffmpeg, find_ffmpeg

log = logging.getLogger("jarvis.cli")

EXIT_OK = 0
EXIT_ERROR = 1
EXIT_USAGE = 2
EXIT_NO_CLIP = 3


class Console:
    """Thread-safe printing that never crashes on characters the console cannot show."""

    def __init__(self) -> None:
        self._lock = threading.Lock()
        for stream in (sys.stdout, sys.stderr):
            with contextlib.suppress(AttributeError, ValueError):
                stream.reconfigure(errors="replace")  # type: ignore[union-attr]

    def say(self, message: str = "") -> None:
        with self._lock:
            print(message, flush=True)

    def error(self, message: str) -> None:
        with self._lock:
            print(message, file=sys.stderr, flush=True)


console = Console()


# --------------------------------------------------------------------------- shared setup


def resolve_paths(args: argparse.Namespace) -> AppPaths:
    if args.home:
        os.environ["JARVIS_HOME"] = str(Path(args.home).expanduser().resolve())
    paths = default_paths()
    paths.ensure()
    return paths


def load_store(paths: AppPaths) -> tuple[ConfigStore, LoadReport]:
    store = ConfigStore(paths.config_file)
    report = store.load()
    for warning in report.warnings():
        console.error(f"Warning: {warning}")
    return store, report


def gpu_key() -> str:
    if sys.platform != "win32":
        return ""
    from jarvis.platform import win32

    return ";".join(f"{a.vendor_id:04x}:{a.name}" for a in win32.list_adapters())


def obtain_ffmpeg(store: ConfigStore, paths: AppPaths, *, allow_download_prompt: bool) -> FFmpegInfo:
    try:
        return find_ffmpeg(store.config.advanced.ffmpeg_path, paths)
    except FFmpegNotFoundError as exc:
        if not (allow_download_prompt and sys.platform == "win32" and sys.stdin.isatty()):
            raise
        console.error(exc.user_message)
        answer = input("Download FFmpeg now (about 100 MB, from gyan.dev)? [Y/n] ").strip().lower()
        if answer not in ("", "y", "yes"):
            raise
        return download_with_progress(paths)


def download_with_progress(paths: AppPaths) -> FFmpegInfo:
    last = [0.0]

    def progress(done: int, total: int | None) -> None:
        now = time.monotonic()
        if now - last[0] < 0.2 and (total is None or done < total):
            return
        last[0] = now
        if total:
            filled = int(30 * done / total)
            bar = "#" * filled + "." * (30 - filled)
            sys.stdout.write(f"\r  [{bar}] {100 * done / total:5.1f}%  {done / 1e6:6.1f} / {total / 1e6:.1f} MB")
        else:
            sys.stdout.write(f"\r  {done / 1e6:6.1f} MB")
        sys.stdout.flush()

    console.say("Downloading FFmpeg (release essentials build from gyan.dev) ...")
    info = download_ffmpeg(paths, progress=progress)
    console.say(f"\nFFmpeg {info.version} installed to {info.ffmpeg.parent}")
    return info


def setup_runtime(args: argparse.Namespace) -> tuple[AppPaths, ConfigStore]:
    paths = resolve_paths(args)
    store, _report = load_store(paths)
    level = args.log_level or store.config.advanced.log_level.value
    setup_logging(paths.logs_dir, level, console=True, console_level="DEBUG" if args.verbose else "WARNING")
    install_exception_hooks()
    if sys.platform == "win32":
        from jarvis.platform import win32

        win32.enable_dpi_awareness()
    log.info("Jarvis %s on Python %s, %s", __version__, platform.python_version(), platform.platform())
    return paths, store


# --------------------------------------------------------------------------- record


def record_overrides(args: argparse.Namespace) -> dict[str, Any]:
    """Command-line options that override settings for this run only (they are not saved)."""
    video: dict[str, Any] = {}
    clip: dict[str, Any] = {}
    hotkeys: dict[str, Any] = {}
    advanced: dict[str, Any] = {}
    if args.source:
        video["capture_method"] = args.source
    if args.monitor is not None:
        video["capture"] = {"mode": CaptureMode.MONITOR.value, "monitor": args.monitor}
    if args.window:
        video["capture"] = {"mode": CaptureMode.WINDOW.value, "window_title": args.window}
    if args.fps:
        video["fps"] = args.fps
    if args.encoder:
        video["encoder"] = args.encoder
    if args.codec:
        video["codec"] = args.codec
    if args.seconds:
        clip["clip_seconds"] = args.seconds
    if args.post is not None:
        clip["post_trigger_seconds"] = args.post
    if args.output:
        clip["output_dir"] = str(Path(args.output).expanduser().resolve())
    if args.hotkey:
        hotkeys["save_clip"] = args.hotkey
    if args.buffer_dir:
        advanced["buffer_dir"] = str(Path(args.buffer_dir).expanduser().resolve())
    patch: dict[str, Any] = {}
    for name, section in (("video", video), ("clip", clip), ("hotkeys", hotkeys), ("advanced", advanced)):
        if section:
            patch[name] = section
    return patch


def resolve_monitor_option(value: str | None) -> str | None:
    """``--monitor 1`` (index from ``jarvis devices``) or ``--monitor \\\\.\\DISPLAY2``."""
    if value is None or not value.isdigit():
        return value
    if sys.platform != "win32":
        return None
    from jarvis.platform import win32

    monitors = win32.list_monitors()
    index = int(value)
    if not 0 <= index < len(monitors):
        raise JarvisError(f"There is no monitor {index}. Run `jarvis devices` to list monitors.")
    return monitors[index].device_name


def cmd_record(args: argparse.Namespace) -> int:
    paths, store = setup_runtime(args)
    args.monitor = resolve_monitor_option(args.monitor)
    patch = record_overrides(args)
    if patch:
        store.update_from_dict(patch, save=False)
    config = store.config
    ffmpeg = obtain_ffmpeg(store, paths, allow_download_prompt=True)
    probe = CapabilityProbe(ffmpeg, paths.cache_dir / "capabilities.json", gpu_key())
    bus = EventBus()
    outcome: queue.Queue[Event] = queue.Queue()
    ready = threading.Event()

    def on_event(event: Event) -> None:
        if isinstance(event, RecorderStateChanged):
            detail = f": {event.detail}" if event.detail else ""
            console.say(f"[jarvis] {event.state}{detail}")
            if event.state == "recording":
                ready.set()
        elif isinstance(event, ClipQueued):
            console.say(f"[jarvis] saving clip #{event.job_id} ({event.clip_seconds:.0f} s, {event.source}) ...")
        elif isinstance(event, ClipSaved):
            note = " (shorter than requested: the buffer did not reach back that far)" if event.truncated else ""
            console.say(f"[jarvis] clip saved: {event.path} ({event.duration:.1f} s){note}")
            outcome.put(event)
        elif isinstance(event, ClipFailed):
            console.error(f"[jarvis] clip #{event.job_id} failed: {event.reason}")
            outcome.put(event)
        elif isinstance(event, TriggerIgnored):
            console.say(f"[jarvis] trigger ignored ({event.source}): {event.reason}")
        elif isinstance(event, Notice):
            hint = f"\n          {event.hint}" if event.hint else ""
            console.say(f"[jarvis] {event.severity.value}: {event.message}{hint}")

    bus.subscribe(Event, on_event)
    controller = Controller(store, paths, bus, ffmpeg, probe, enable_hotkeys=not args.no_hotkey)
    hotkey = config.hotkeys.save_clip if not args.no_hotkey else None
    console.say(f"Jarvis {__version__} - replay buffer, {config.clip.clip_seconds} s clips")
    console.say(f"Buffer folder: {resolve_buffer_dir(config, paths)}")
    console.say(f"Clips are saved to {resolve_clips_dir(config)}")
    controller.start()
    if controller.hotkeys is not None and hotkey:
        registered = controller.hotkeys.last_result.registered.get("save_clip")
        if registered and sys.platform == "win32":
            console.say(
                f"Press {registered} anywhere (also in fullscreen games) to save the last {config.clip.clip_seconds} s."
            )
    interactive = sys.stdin is not None and sys.stdin.isatty()
    if interactive:
        console.say("Console keys: S or Enter = save clip, P = pause/resume, Q = quit")
    started = time.monotonic()
    exit_code = EXIT_OK
    trigger_at: float | None = None
    try:
        keys = KeyReader() if interactive else None
        while True:
            if args.duration and time.monotonic() - started > args.duration:
                console.say("[jarvis] --duration reached")
                if args.exit_after_save:
                    exit_code = EXIT_NO_CLIP
                break
            if args.trigger_after is not None and ready.is_set() and trigger_at is None:
                trigger_at = time.monotonic() + args.trigger_after
            if trigger_at is not None and time.monotonic() >= trigger_at:
                trigger_at = float("inf")
                controller.trigger(TriggerSource.CONSOLE)
            if args.exit_after_save:
                try:
                    event = outcome.get_nowait()
                except queue.Empty:
                    pass
                else:
                    exit_code = EXIT_OK if isinstance(event, ClipSaved) else EXIT_ERROR
                    break
            key = keys.poll() if keys else None
            if key in ("s", "\r", "\n", ""):
                controller.trigger(TriggerSource.CONSOLE)
            elif key == "p":
                controller.toggle_buffer()
            elif key == "q":
                break
            time.sleep(0.05)
    except KeyboardInterrupt:
        console.say("\n[jarvis] stopping ...")
    finally:
        controller.shutdown()
    return exit_code


class KeyReader:
    """Non-blocking single-key reader: msvcrt on Windows, a line-reading thread elsewhere."""

    def __init__(self) -> None:
        self._queue: queue.Queue[str] = queue.Queue()
        if sys.platform != "win32":
            threading.Thread(target=self._read_lines, name="console-input", daemon=True).start()

    def _read_lines(self) -> None:
        for line in sys.stdin:
            self._queue.put(line.strip().lower()[:1])

    def poll(self) -> str | None:
        if sys.platform == "win32":
            import msvcrt

            if msvcrt.kbhit():
                return msvcrt.getwch().lower()
            return None
        try:
            return self._queue.get_nowait()
        except queue.Empty:
            return None


# --------------------------------------------------------------------------- other commands


def cmd_devices(args: argparse.Namespace) -> int:
    setup_runtime(args)
    if sys.platform != "win32":
        console.say("Monitor and window listing is only available on Windows.")
        console.say(f"X11 display: {os.environ.get('DISPLAY') or '(none)'}")
        return EXIT_OK
    from jarvis.platform import win32

    adapters, monitors = win32.enumerate_dxgi()
    console.say("Graphics adapters:")
    for adapter in adapters:
        vram = f"{adapter.dedicated_vram / 1024**3:.1f} GB" if adapter.dedicated_vram else "shared memory"
        software = " (software)" if adapter.software else ""
        console.say(f"  [{adapter.index}] {adapter.name} - {adapter.vendor}, {vram}{software}")
    console.say("Monitors (use --monitor N with `jarvis record`):")
    for monitor in monitors:
        console.say(f"  [{monitor.index}] {monitor.describe()}")
        if monitor.hdr:
            console.say("      HDR is on: recordings will look washed out until HDR capture is supported.")
    if args.windows:
        console.say('Windows (use --window "title" with `jarvis record`):')
        for window in win32.list_windows()[:40]:
            console.say(f"  {window.title[:60]!r:64} {window.exe or '?'} {window.width}x{window.height}")
    return EXIT_OK


def cmd_ffmpeg(args: argparse.Namespace) -> int:
    paths, store = setup_runtime(args)
    if args.action == "download":
        download_with_progress(paths)
        return EXIT_OK
    info = find_ffmpeg(store.config.advanced.ffmpeg_path, paths)
    console.say(f"FFmpeg {info.version} ({info.source}): {info.ffmpeg}")
    console.say(f"ffprobe: {info.ffprobe or 'not found (clips are not verified after saving)'}")
    probe = CapabilityProbe(info, paths.cache_dir / "capabilities.json", gpu_key())
    checks = [
        ("ddagrab (Desktop Duplication capture)", probe.has_filter("ddagrab")),
        ("gfxcapture (window capture, FFmpeg 8.1+)", probe.has_filter("gfxcapture")),
        ("gdigrab (GDI capture)", probe.has_input_device("gdigrab")),
        ("concatf protocol (clip export)", probe.has_protocol("concatf")),
    ]
    for label, ok in checks:
        console.say(f"  {'yes' if ok else 'no ':3}  {label}")
    console.say("Encoders (hardware encoders are checked with a test encode):")
    names = [
        "h264_nvenc", "hevc_nvenc", "av1_nvenc", "h264_amf", "hevc_amf", "av1_amf",
        "h264_qsv", "hevc_qsv", "av1_qsv", "libx264",
    ]  # fmt: skip
    for name in names:
        if not probe.has_encoder(name):
            console.say(f"  --   {name} (not in this FFmpeg build)")
            continue
        ok = probe.encoder_works(name, retest=args.refresh)
        detail = "" if ok else f"  {probe.encoder_detail(name)}"
        console.say(f"  {'OK' if ok else 'no':3}  {name}{detail}")
    return EXIT_OK


def cmd_config(args: argparse.Namespace) -> int:
    paths = resolve_paths(args)
    if args.action == "path":
        console.say(str(paths.config_file))
        return EXIT_OK
    store, _ = load_store(paths)
    if args.action == "show":
        console.say(config_to_json(store.config).rstrip())
    elif args.action == "reset":
        confirm = not args.yes and sys.stdin.isatty()
        if confirm and input("Reset all settings to their defaults? [y/N] ").strip().lower() not in ("y", "yes"):
            return EXIT_OK
        store.reset_to_defaults()
        console.say(f"Settings reset: {paths.config_file}")
    elif args.action == "set":
        for assignment in args.assignments:
            key, sep, value = assignment.partition("=")
            if not sep:
                console.error(f"Expected KEY=VALUE, got {assignment!r}")
                return EXIT_USAGE
            store.set_value(key.strip(), parse_cli_value(value.strip()))
            console.say(f"{key.strip()} = {value.strip()}")
    return EXIT_OK


def cmd_selftest(args: argparse.Namespace) -> int:
    paths, store = setup_runtime(args)
    from jarvis.selftest import run_selftest

    report = Path(args.report).expanduser() if args.report else Path.cwd() / "selftest-report.txt"
    return run_selftest(paths, store, report, quick=args.quick, say=console.say)


def cmd_version(_args: argparse.Namespace) -> int:
    console.say(
        json.dumps({"jarvis": __version__, "python": platform.python_version(), "platform": platform.platform()})
    )
    return EXIT_OK


# --------------------------------------------------------------------------- parser


def build_parser() -> argparse.ArgumentParser:
    parser = argparse.ArgumentParser(prog="jarvis", description="Jarvis - instant replay clipping for Windows.")
    parser.add_argument("--home", help="keep all Jarvis files under this folder (portable mode)")
    parser.add_argument("--log-level", choices=["DEBUG", "INFO", "WARNING", "ERROR"], help="log file level")
    parser.add_argument("-v", "--verbose", action="store_true", help="also print debug logging to the console")
    sub = parser.add_subparsers(dest="command", required=True)

    rec = sub.add_parser("record", help="run the replay buffer; save clips with the hotkey or the console")
    rec.add_argument("--source", choices=[m.value for m in CaptureMethod], help="capture method (default: auto)")
    rec.add_argument("--monitor", help="monitor index from `jarvis devices`, or a device name like \\\\.\\DISPLAY2")
    rec.add_argument("--window", help="capture the window whose title contains this text")
    rec.add_argument("--fps", type=int, help="frames per second")
    rec.add_argument("--encoder", choices=[e.value for e in EncoderChoice], help="video encoder")
    rec.add_argument("--codec", choices=[c.value for c in Codec], help="video codec")
    rec.add_argument("--seconds", type=int, help="clip length in seconds (5-600)")
    rec.add_argument("--post", type=float, help="seconds to keep recording after a trigger")
    rec.add_argument("--hotkey", help="save-clip hotkey, e.g. Alt+F8 or Ctrl+Shift+S")
    rec.add_argument("--no-hotkey", action="store_true", help="do not register global hotkeys")
    rec.add_argument("--output", help="folder for saved clips")
    rec.add_argument("--buffer-dir", help="folder for the temporary replay buffer")
    rec.add_argument("--trigger-after", type=float, help="save a clip this many seconds after recording starts")
    rec.add_argument("--exit-after-save", action="store_true", help="exit after the first clip (exit code 0 = saved)")
    rec.add_argument("--duration", type=float, help="stop after this many seconds")
    rec.set_defaults(func=cmd_record)

    dev = sub.add_parser("devices", help="list graphics adapters, monitors (and windows)")
    dev.add_argument("--windows", action="store_true", help="also list windows")
    dev.set_defaults(func=cmd_devices)

    ff = sub.add_parser("ffmpeg", help="check or download FFmpeg")
    ff.add_argument("action", choices=["check", "download"])
    ff.add_argument("--refresh", action="store_true", help="re-test hardware encoders")
    ff.set_defaults(func=cmd_ffmpeg)

    cfg = sub.add_parser("config", help="show, reset or change settings")
    cfg.add_argument("action", choices=["path", "show", "reset", "set"])
    cfg.add_argument("assignments", nargs="*", help="for `set`: KEY=VALUE, e.g. clip.clip_seconds=45")
    cfg.add_argument("--yes", action="store_true", help="do not ask for confirmation")
    cfg.set_defaults(func=cmd_config)

    st = sub.add_parser("selftest", help="check FFmpeg, GPU encoders, capture, hotkeys; write a report")
    st.add_argument("--report", help="report file (default: selftest-report.txt in the current folder)")
    st.add_argument("--quick", action="store_true", help="skip the recording test")
    st.set_defaults(func=cmd_selftest)

    ver = sub.add_parser("version", help="print version information")
    ver.set_defaults(func=cmd_version)
    return parser


# Commands whose output is worth reading before a window of Jarvis' own closes.
_REPORT_COMMANDS = frozenset({"devices", "selftest", "version", "config", "ffmpeg check"})


def owns_console_window() -> bool:
    """True when Jarvis runs in a console window of its own (Start-menu shortcut, double-click), which Windows
    closes the moment Jarvis exits. False inside a terminal, and on other systems."""
    if sys.platform != "win32" or sys.stdin is None or not sys.stdin.isatty():
        return False
    try:
        from jarvis.platform import win32

        return win32.console_process_count() == 1
    except Exception:  # this must never get in the way of the command itself
        return False


def keep_window_open(command: str, code: int, *, interrupted: bool) -> bool:
    """Wait for Enter before the window closes: after an error, or after a report the user wants to read.
    Not after Ctrl+C: the user asked Jarvis to stop."""
    return not interrupted and (code != EXIT_OK or command in _REPORT_COMMANDS)


def main(argv: Sequence[str] | None = None) -> int:
    args_list = list(sys.argv[1:] if argv is None else argv)
    own_window = owns_console_window()
    if not args_list and own_window:
        args_list = ["record"]  # double-clicked jarvis.exe: start the replay buffer
    parser = build_parser()
    args = parser.parse_args(args_list)
    interrupted = False
    try:
        code: int = args.func(args)
    except JarvisError as exc:
        console.error(f"Error: {exc.user_message}")
        log.error("%s", exc.user_message)
        code = EXIT_ERROR
    except KeyboardInterrupt:
        code, interrupted = EXIT_ERROR, True
    command = f"ffmpeg {args.action}" if args.command == "ffmpeg" else args.command
    if own_window and keep_window_open(command, code, interrupted=interrupted):
        with contextlib.suppress(EOFError, KeyboardInterrupt):
            input("\nPress Enter to close this window.")
    return code


if __name__ == "__main__":  # pragma: no cover
    raise SystemExit(main())
