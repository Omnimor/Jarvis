"""Windows end-to-end checks, run by CI on a GitHub-hosted Windows runner (and usable on any Windows PC).

Runs the real ``jarvis`` command line the way a user would and checks that:

1. ``jarvis devices`` and ``jarvis selftest`` work (the report is kept as a CI artifact);
2. recording with capture method auto / gdigrab / ddagrab saves a valid, keyframe-aligned clip
   (hosted runners have no GPU, so the encoder falls back to libx264 and ddagrab may be unavailable);
3. a simulated Alt+F8 key press (SendInput) reaches RegisterHotKey and saves a clip;
4. killing Jarvis with TerminateProcess also ends its FFmpeg recorder (Job Object).

Results are printed, written as JSON, added to the GitHub step summary and published as annotations.

Usage:  python scripts/ci_windows_e2e.py --home <portable Jarvis folder> --out <results folder>
        [--jarvis-exe <installed jarvis.exe>]   # test the installed program instead of ``python -m jarvis``
"""

from __future__ import annotations

import argparse
import json
import os
import platform
import subprocess
import sys
import threading
import time
from collections.abc import Callable
from dataclasses import asdict, dataclass, field
from pathlib import Path

import psutil

from jarvis.core.paths import AppPaths
from jarvis.recorder.ffmpeg import find_ffmpeg
from jarvis.recorder.segments import SESSION_PREFIX

CLIP_SECONDS = 5
FPS = 30

# How Jarvis is started: from the source tree, or the installed jarvis.exe (--jarvis-exe).
JARVIS_COMMAND: list[str] = [sys.executable, "-m", "jarvis"]


@dataclass
class Result:
    name: str
    ok: bool
    detail: str
    required: bool = True
    seconds: float = 0.0
    notes: list[str] = field(default_factory=list)


class JarvisRun:
    """``jarvis --home HOME ...`` in the background, with its console output collected."""

    def __init__(self, home: Path, *args: str) -> None:
        self.lines: list[str] = []
        self._changed = threading.Condition()
        self._eof = False
        env = {**os.environ, "PYTHONUNBUFFERED": "1", "PYTHONIOENCODING": "utf-8"}
        self.proc = subprocess.Popen(
            [*JARVIS_COMMAND, "--home", str(home), *args],
            stdin=subprocess.DEVNULL,
            stdout=subprocess.PIPE,
            stderr=subprocess.STDOUT,
            text=True,
            encoding="utf-8",
            errors="replace",
            env=env,
        )
        threading.Thread(target=self._pump, name="jarvis-output", daemon=True).start()

    def _pump(self) -> None:
        assert self.proc.stdout is not None
        for raw in self.proc.stdout:
            line = raw.rstrip()
            print(f"    | {line}", flush=True)
            with self._changed:
                self.lines.append(line)
                self._changed.notify_all()
        with self._changed:
            self._eof = True
            self._changed.notify_all()

    def wait_for(self, text: str, timeout: float) -> bool:
        deadline = time.monotonic() + timeout
        with self._changed:
            while True:
                if any(text in line for line in self.lines):
                    return True
                remaining = deadline - time.monotonic()
                if self._eof or remaining <= 0:
                    return False
                self._changed.wait(min(remaining, 0.5))

    def finish(self, timeout: float) -> int | None:
        """Wait for the process to exit; kill it after ``timeout`` (returns None then)."""
        try:
            return self.proc.wait(timeout)
        except subprocess.TimeoutExpired:
            self.proc.kill()
            self.proc.wait(15)
            return None

    def line_with(self, text: str) -> str:
        return next((line for line in self.lines if text in line), "")

    def notes(self) -> list[str]:
        """Warnings and errors Jarvis printed (fallbacks, retries, ...)."""
        keys = ("warning:", "error:", "failed", "ignored")
        return [line.strip() for line in self.lines if any(k in line.lower() for k in keys)][:8]


def probe_clip(ffprobe: Path, clip: Path) -> tuple[bool, str]:
    """Check codec, length, frame count and the first frame being a keyframe."""
    meta = subprocess.run(
        [str(ffprobe), "-v", "error", "-select_streams", "v:0", "-count_packets",
         "-show_entries", "stream=codec_name,width,height,r_frame_rate,nb_read_packets:format=duration",
         "-of", "json", str(clip)],
        capture_output=True, text=True, timeout=120, check=False,
    )  # fmt: skip
    if meta.returncode != 0:
        return False, f"ffprobe failed: {meta.stderr.strip()[:300]}"
    flags = subprocess.run(
        [str(ffprobe), "-v", "error", "-select_streams", "v:0", "-read_intervals", "%+#1",
         "-show_entries", "packet=flags", "-of", "csv=p=0", str(clip)],
        capture_output=True, text=True, timeout=60, check=False,
    ).stdout.split()  # fmt: skip
    data = json.loads(meta.stdout or "{}")
    streams = data.get("streams") or []
    if not streams:
        return False, "no video stream"
    stream = streams[0]
    duration = float(data.get("format", {}).get("duration") or 0)
    frames = int(stream.get("nb_read_packets") or 0)
    num, _, den = str(stream.get("r_frame_rate", "0/1")).partition("/")
    fps = float(num) / float(den or 1) if float(den or 1) else 0.0
    keyframe_first = bool(flags) and flags[0].startswith("K")
    problems = []
    if not CLIP_SECONDS - 0.05 <= duration <= CLIP_SECONDS + 1.2:
        problems.append(f"length {duration:.2f} s is outside {CLIP_SECONDS}-{CLIP_SECONDS + 1.2} s")
    if fps and abs(frames - duration * fps) > 2:
        problems.append(f"{frames} frames do not match {duration:.2f} s at {fps:g} fps")
    if not keyframe_first:
        problems.append("does not start on a keyframe")
    size_mb = clip.stat().st_size / 1e6
    summary = (
        f"{stream.get('codec_name')} {stream.get('width')}x{stream.get('height')} {fps:g} fps, "
        f"{duration:.2f} s, {frames} frames, {size_mb:.1f} MB"
    )
    return not problems, summary + ("" if not problems else " - " + "; ".join(problems))


def ffmpeg_children(process: psutil.Process) -> list[psutil.Process]:
    found = []
    for child in process.children(recursive=True):
        try:
            if child.name().lower().startswith("ffmpeg"):
                found.append(child)
        except psutil.Error:  # short-lived helper processes may be gone already
            continue
    return found


def leftover_sessions(home: Path) -> list[str]:
    buffer_dir = AppPaths.under(home).default_buffer_dir
    return sorted(p.name for p in buffer_dir.glob(f"{SESSION_PREFIX}*")) if buffer_dir.is_dir() else []


# --------------------------------------------------------------------------- checks


def check_devices(home: Path, out: Path) -> Result:
    run = JarvisRun(home, "devices", "--windows")
    code = run.finish(60)
    (out / "devices.txt").write_text("\n".join(run.lines) + "\n", encoding="utf-8")
    entries = [line.strip() for line in run.lines if line.strip().startswith("[")]  # adapters and monitors
    detail = "; ".join(entries[:6]) or " / ".join(run.lines[:6])
    return Result("jarvis devices", code == 0, detail, notes=run.lines[:40])


def check_selftest(home: Path, out: Path) -> Result:
    report = out / "selftest-report.txt"
    run = JarvisRun(home, "selftest", "--report", str(report))
    code = run.finish(300)
    summary = run.line_with("Summary:") or "no summary"
    lines = report.read_text(encoding="utf-8").splitlines() if report.is_file() else run.lines
    failures = [line for line in lines if line.startswith("[FAIL]")]
    detail = summary.strip() + ("" if not failures else " | " + " | ".join(failures[:4]))
    return Result("jarvis selftest", code == 0, detail, notes=lines)


def check_record(home: Path, out: Path, ffprobe: Path, method: str, *, required: bool) -> Result:
    clips = out / f"clips-{method}"
    run = JarvisRun(
        home, "record", "--source", method, "--fps", str(FPS), "--seconds", str(CLIP_SECONDS),
        "--trigger-after", str(CLIP_SECONDS + 2), "--exit-after-save", "--duration", "150",
        "--no-hotkey", "--output", str(clips),
    )  # fmt: skip
    code = run.finish(200)
    used = run.line_with("[jarvis] recording:").partition("recording:")[2].strip()
    saved = sorted(clips.glob("*.mp4"))
    left = leftover_sessions(home)
    if code != 0 or not saved:
        reason = run.line_with("failed") or run.line_with("Error") or f"exit code {code}, no clip"
        return Result(f"record --source {method}", False, reason.strip(), required, notes=run.notes())
    ok, clip_detail = probe_clip(ffprobe, saved[0])
    if left:
        ok = False
        clip_detail += f"; buffer folders left behind: {', '.join(left)}"
    detail = f"{used or 'capture/encoder unknown'} -> {clip_detail}"
    return Result(f"record --source {method}", ok, detail, required, notes=run.notes())


def check_hotkey(home: Path, out: Path, ffprobe: Path) -> Result:
    from jarvis.hotkeys.keys import MODIFIER_VKS, parse_hotkey
    from jarvis.platform import win32

    clips = out / "clips-hotkey"
    run = JarvisRun(
        home, "record", "--fps", str(FPS), "--seconds", str(CLIP_SECONDS), "--hotkey", "Alt+F8",
        "--exit-after-save", "--duration", "150", "--output", str(clips),
    )  # fmt: skip
    try:
        if not run.wait_for("[jarvis] recording", 90):
            return Result("hotkey Alt+F8", False, "recorder did not start", notes=run.notes())
        if not run.wait_for("Press Alt+F8", 5):
            return Result("hotkey Alt+F8", False, "Alt+F8 was not registered", notes=run.notes())
        time.sleep(CLIP_SECONDS + 2)
        hotkey = parse_hotkey("Alt+F8")
        modifiers = [MODIFIER_VKS[m][0] for m in sorted(hotkey.modifiers)]
        if not win32.send_key_combo(hotkey.vk, modifiers):
            return Result("hotkey Alt+F8", False, "SendInput failed (no interactive desktop?)", notes=run.notes())
        if not run.wait_for("[jarvis] clip saved", 60):
            return Result("hotkey Alt+F8", False, "no clip after the key press", notes=run.notes())
    finally:
        code = run.finish(60)
    queued = run.line_with("saving clip")
    saved = sorted(clips.glob("*.mp4"))
    if code != 0 or not saved or "hotkey" not in queued:
        return Result("hotkey Alt+F8", False, f"exit code {code}, queued: {queued!r}", notes=run.notes())
    ok, clip_detail = probe_clip(ffprobe, saved[0])
    return Result("hotkey Alt+F8", ok, f"SendInput -> RegisterHotKey -> {clip_detail}", notes=run.notes())


def check_job_object(home: Path, out: Path) -> Result:
    name = "FFmpeg ends with Jarvis (Job Object)"
    run = JarvisRun(home, "record", "--fps", str(FPS), "--no-hotkey", "--duration", "150", "--output", str(out))
    try:
        if not run.wait_for("[jarvis] recording", 90):
            return Result(name, False, "recorder did not start", notes=run.notes())
        recorders = ffmpeg_children(psutil.Process(run.proc.pid))
        if not recorders:
            return Result(name, False, "no FFmpeg child process found", notes=run.notes())
        recorder = recorders[0]
        jarvis = recorder.parent()
        if jarvis is None:
            return Result(name, False, "FFmpeg has no parent process", notes=run.notes())
        killed_at = time.monotonic()
        jarvis.kill()  # TerminateProcess: no Jarvis cleanup code runs
        _, alive = psutil.wait_procs([recorder], timeout=10)
        elapsed = time.monotonic() - killed_at
        for process in alive:
            process.kill()
        if alive:
            return Result(name, False, f"FFmpeg pid {recorder.pid} still running 10 s after Jarvis was killed")
        return Result(name, True, f"FFmpeg pid {recorder.pid} ended {elapsed:.2f} s after Jarvis pid {jarvis.pid}")
    finally:
        run.finish(30)


# --------------------------------------------------------------------------- reporting


def _escape(text: str, *, prop: bool = False) -> str:
    text = text.replace("%", "%25").replace("\r", "%0D").replace("\n", "%0A")
    return text.replace(":", "%3A").replace(",", "%2C") if prop else text


def annotate(kind: str, title: str, message: str) -> None:
    """GitHub workflow command; annotations are also readable through the checks API."""
    if os.environ.get("GITHUB_ACTIONS") == "true":
        print(f"::{kind} title={_escape(title, prop=True)}::{_escape(message[:3500])}", flush=True)


def write_summary(results: list[Result], environment: str) -> None:
    target = os.environ.get("GITHUB_STEP_SUMMARY")
    if not target:
        return
    rows = [
        "## Windows end-to-end",
        "",
        environment,
        "",
        "| Check | Result | Detail |",
        "|---|---|---|",
    ]
    for r in results:
        status = "pass" if r.ok else ("FAIL" if r.required else "unavailable")
        rows.append(f"| {r.name} | {status} | {r.detail.replace('|', '/')} |")
    with open(target, "a", encoding="utf-8") as fh:
        fh.write("\n".join(rows) + "\n")


def main() -> int:
    if hasattr(sys.stdout, "reconfigure"):
        sys.stdout.reconfigure(encoding="utf-8", errors="replace")
    parser = argparse.ArgumentParser(description=__doc__, formatter_class=argparse.RawDescriptionHelpFormatter)
    parser.add_argument("--home", required=True, type=Path, help="portable Jarvis folder (FFmpeg already set up)")
    parser.add_argument("--out", required=True, type=Path, help="folder for clips, reports and results.json")
    parser.add_argument("--skip", action="append", default=[], help="skip a check: selftest, ddagrab, hotkey, job")
    parser.add_argument("--jarvis-exe", type=Path, help="test this jarvis.exe (e.g. the installed one)")
    args = parser.parse_args()
    if sys.platform != "win32":
        print("These checks need Windows.")
        return 2
    if args.jarvis_exe is not None:
        if not args.jarvis_exe.is_file():
            print(f"{args.jarvis_exe} does not exist")
            return 2
        JARVIS_COMMAND[:] = [str(args.jarvis_exe.resolve())]
    home: Path = args.home.resolve()
    out: Path = args.out.resolve()
    out.mkdir(parents=True, exist_ok=True)
    info = find_ffmpeg(None, AppPaths.under(home))
    if info.ffprobe is None:
        print("ffprobe is missing next to ffmpeg")
        return 2
    ffprobe = info.ffprobe
    tested = args.jarvis_exe.name if args.jarvis_exe is not None else f"Python {platform.python_version()}"
    environment = (
        f"{platform.platform()}, {tested} ({' '.join(JARVIS_COMMAND)}), {psutil.cpu_count()} CPUs, "
        f"FFmpeg {info.version} ({info.source})"
    )
    print(environment, flush=True)

    checks: list[tuple[str, Callable[[], Result]]] = [
        ("devices", lambda: check_devices(home, out)),
        ("selftest", lambda: check_selftest(home, out)),
        ("auto", lambda: check_record(home, out, ffprobe, "auto", required=True)),
        ("gdigrab", lambda: check_record(home, out, ffprobe, "gdigrab", required=True)),
        ("ddagrab", lambda: check_record(home, out, ffprobe, "ddagrab", required=False)),
        ("hotkey", lambda: check_hotkey(home, out, ffprobe)),
        ("job", lambda: check_job_object(home, out)),
    ]
    results: list[Result] = []
    for key, check in checks:
        if key in args.skip:
            continue
        print(f"\n=== {key}", flush=True)
        started = time.monotonic()
        try:
            result = check()
        except Exception as exc:  # report the crash as a failed check and keep going
            result = Result(key, False, f"{type(exc).__name__}: {exc}")
        result.seconds = round(time.monotonic() - started, 1)
        verdict = "PASS" if result.ok else ("FAIL" if result.required else "UNAVAILABLE")
        print(f"=== {verdict} {result.name} ({result.seconds} s): {result.detail}", flush=True)
        results.append(result)

    (out / "results.json").write_text(
        json.dumps({"environment": environment, "results": [asdict(r) for r in results]}, indent=2),
        encoding="utf-8",
    )
    write_summary(results, environment)
    failed = [r for r in results if r.required and not r.ok]
    annotate("notice", "Windows e2e environment", environment)
    for r in results:
        kind = "notice" if r.ok else ("error" if r.required else "warning")
        body = r.detail if r.ok or not r.notes else r.detail + "\n" + "\n".join(r.notes)
        annotate(kind, f"{'PASS' if r.ok else 'FAIL'} {r.name}", body)
    selftest = next((r for r in results if r.name == "jarvis selftest"), None)
    if selftest is not None:
        annotate("notice", "selftest report", "\n".join(selftest.notes))
    passed = sum(r.ok for r in results)
    print(f"\n{passed}/{len(results)} checks passed; {len(failed)} required check(s) failed", flush=True)
    return 1 if failed else 0


if __name__ == "__main__":
    raise SystemExit(main())
