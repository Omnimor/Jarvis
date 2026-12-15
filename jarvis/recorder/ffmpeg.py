"""Finding FFmpeg, and downloading it on Windows when it is missing.

Search order: the ``advanced.ffmpeg_path`` setting, an ``ffmpeg`` folder next to Jarvis (bundled builds),
the copy Jarvis downloaded (``%LOCALAPPDATA%\\Jarvis\\ffmpeg``), then ``PATH``.
"""

from __future__ import annotations

import hashlib
import http.client
import logging
import os
import re
import shutil
import sys
import threading
import urllib.request
import zipfile
from collections.abc import Callable, Iterator
from dataclasses import dataclass
from pathlib import Path
from typing import cast

from jarvis.core.errors import FFmpegError, FFmpegNotFoundError
from jarvis.core.paths import AppPaths, app_base_dir, bundle_dir
from jarvis.core.subproc import run_hidden

log = logging.getLogger(__name__)

EXE_SUFFIX = ".exe" if sys.platform == "win32" else ""
FFMPEG_DOWNLOAD_URL = "https://www.gyan.dev/ffmpeg/builds/ffmpeg-release-essentials.zip"
FFMPEG_DOWNLOAD_PAGE = "https://www.gyan.dev/ffmpeg/builds/"
_USER_AGENT = "Jarvis-Clipper/0.1 (+FFmpeg downloader)"

NOT_FOUND_HINT = (
    "Run `jarvis ffmpeg download` to download it automatically (about 100 MB), or install FFmpeg 7 or newer "
    f"(Windows builds: {FFMPEG_DOWNLOAD_PAGE}) and add its bin folder to PATH, or set advanced.ffmpeg_path "
    "in the settings."
)

_VERSION_RE = re.compile(r"(?:ffmpeg|ffprobe) version (\S+)")
_NUMERIC_RE = re.compile(r"^n?(\d+)\.(\d+)(?:\.(\d+))?")


@dataclass(frozen=True)
class FFmpegInfo:
    ffmpeg: Path
    ffprobe: Path | None
    version: str
    source: str

    @property
    def version_tuple(self) -> tuple[int, int] | None:
        """``(7, 1)`` for release builds; ``None`` for git snapshots (use capability checks instead)."""
        return parse_version(self.version)


def parse_version(version: str) -> tuple[int, int] | None:
    match = _NUMERIC_RE.match(version)
    return (int(match.group(1)), int(match.group(2))) if match else None


def _exe(directory: Path, name: str) -> Path:
    return directory / f"{name}{EXE_SUFFIX}"


def candidate_locations(configured: Path | None, paths: AppPaths) -> Iterator[tuple[str, Path]]:
    if configured:
        configured = configured.expanduser()
        yield "setting", (_exe(configured, "ffmpeg") if configured.is_dir() else configured)
    base = bundle_dir()
    if base:
        yield "bundled", _exe(base / "ffmpeg", "ffmpeg")
    yield "bundled", _exe(app_base_dir() / "ffmpeg", "ffmpeg")
    yield "downloaded", _exe(paths.ffmpeg_dir, "ffmpeg")
    found = shutil.which("ffmpeg")
    if found:
        yield "PATH", Path(found)


def probe_version(executable: Path) -> str:
    try:
        result = run_hidden([executable, "-hide_banner", "-version"], timeout=15)
    except (OSError, ValueError) as exc:
        raise FFmpegError(f"Could not run {executable}: {exc}") from exc
    except TimeoutError as exc:  # pragma: no cover - subprocess raises TimeoutExpired (an Exception)
        raise FFmpegError(f"{executable} did not respond") from exc
    match = _VERSION_RE.search(result.stdout)
    if result.returncode != 0 or not match:
        raise FFmpegError(f"{executable} is not a working FFmpeg (exit code {result.returncode})")
    return match.group(1)


def _sibling_ffprobe(ffmpeg: Path) -> Path | None:
    sibling = ffmpeg.with_name(f"ffprobe{ffmpeg.suffix}")
    if sibling.is_file():
        return sibling
    found = shutil.which("ffprobe")
    return Path(found) if found else None


def find_ffmpeg(configured: Path | None, paths: AppPaths) -> FFmpegInfo:
    """Locate a working FFmpeg or raise :class:`FFmpegNotFoundError` with instructions."""
    problems: list[str] = []
    for source, candidate in candidate_locations(configured, paths):
        if not candidate.is_file():
            if source == "setting":
                problems.append(f"advanced.ffmpeg_path points to {candidate}, which does not exist")
            continue
        try:
            version = probe_version(candidate)
        except Exception as exc:
            problems.append(f"{candidate}: {exc}")
            log.warning("Skipping FFmpeg candidate %s: %s", candidate, exc)
            continue
        info = FFmpegInfo(
            ffmpeg=candidate.resolve(), ffprobe=_sibling_ffprobe(candidate), version=version, source=source
        )
        log.info("Using FFmpeg %s from %s (%s)", info.version, info.ffmpeg, source)
        return info
    detail = ("\n" + "\n".join(problems)) if problems else ""
    raise FFmpegNotFoundError(f"FFmpeg was not found.{detail}", hint=NOT_FOUND_HINT)


# --------------------------------------------------------------------------- download (Windows)

ProgressCallback = Callable[[int, int | None], None]


class DownloadCancelledError(FFmpegError):
    pass


def _open(url: str, timeout: float = 30.0) -> http.client.HTTPResponse:
    request = urllib.request.Request(url, headers={"User-Agent": _USER_AGENT})
    return cast(http.client.HTTPResponse, urllib.request.urlopen(request, timeout=timeout))


def fetch_expected_sha256(url: str) -> str | None:
    """Read the published ``<zip>.sha256`` file (first 64-hex-digit token)."""
    try:
        with _open(url + ".sha256") as response:
            text = response.read(4096).decode("ascii", errors="replace")
    except OSError as exc:
        log.warning("Could not fetch the FFmpeg checksum: %s", exc)
        return None
    match = re.search(r"\b[0-9a-fA-F]{64}\b", text)
    return match.group(0).lower() if match else None


def download_ffmpeg(
    paths: AppPaths,
    *,
    url: str = FFMPEG_DOWNLOAD_URL,
    progress: ProgressCallback | None = None,
    cancel: threading.Event | None = None,
    require_checksum: bool = True,
) -> FFmpegInfo:
    """Download the gyan.dev "release essentials" build into ``paths.ffmpeg_dir`` (SHA-256 verified)."""
    if sys.platform != "win32":
        raise FFmpegError(
            "Automatic FFmpeg download is only available on Windows.",
            hint="Install FFmpeg with your package manager (e.g. `sudo apt install ffmpeg`).",
        )
    target_dir = paths.ffmpeg_dir
    target_dir.mkdir(parents=True, exist_ok=True)
    expected = fetch_expected_sha256(url)
    if expected is None and require_checksum:
        raise FFmpegError(
            "Could not verify the FFmpeg download (checksum unavailable).",
            hint=f"Check your internet connection, or download FFmpeg manually from {FFMPEG_DOWNLOAD_PAGE}.",
        )
    archive = target_dir / "ffmpeg-download.partial.zip"
    digest = hashlib.sha256()
    try:
        with _open(url, timeout=60) as response, open(archive, "wb") as out:
            total_header = response.headers.get("Content-Length")
            total = int(total_header) if total_header and total_header.isdigit() else None
            done = 0
            while chunk := response.read(1 << 16):
                if cancel is not None and cancel.is_set():
                    raise DownloadCancelledError("FFmpeg download cancelled")
                out.write(chunk)
                digest.update(chunk)
                done += len(chunk)
                if progress:
                    progress(done, total)
        actual = digest.hexdigest()
        if expected and actual != expected:
            raise FFmpegError(
                "The downloaded FFmpeg archive is damaged (checksum mismatch).",
                hint="Try again; if it keeps failing, download FFmpeg manually.",
            )
        _extract(archive, target_dir)
    except OSError as exc:
        raise FFmpegError(
            f"FFmpeg download failed: {exc}", hint=f"You can also get it from {FFMPEG_DOWNLOAD_PAGE}"
        ) from exc
    finally:
        archive.unlink(missing_ok=True)
    ffmpeg = _exe(target_dir, "ffmpeg")
    return FFmpegInfo(
        ffmpeg=ffmpeg, ffprobe=_sibling_ffprobe(ffmpeg), version=probe_version(ffmpeg), source="downloaded"
    )


def _extract(archive: Path, target_dir: Path) -> None:
    """Extract only ``bin/ffmpeg.exe``, ``bin/ffprobe.exe`` and the licence (never arbitrary paths)."""
    wanted = {"ffmpeg.exe": "ffmpeg.exe", "ffprobe.exe": "ffprobe.exe", "license": "LICENSE.txt"}
    found: set[str] = set()
    with zipfile.ZipFile(archive) as zf:
        for member in zf.infolist():
            name = member.filename.replace("\\", "/")
            base = name.rsplit("/", 1)[-1].lower()
            if base not in wanted or member.is_dir():
                continue
            if base.endswith(".exe") and "/bin/" not in f"/{name}":
                continue
            destination = target_dir / wanted[base]
            temporary = destination.with_name(destination.name + ".tmp")
            with zf.open(member) as source, open(temporary, "wb") as out:
                shutil.copyfileobj(source, out, 1 << 20)
            os.replace(temporary, destination)
            found.add(base)
    missing = {"ffmpeg.exe", "ffprobe.exe"} - found
    if missing:
        raise FFmpegError(f"The FFmpeg archive did not contain {', '.join(sorted(missing))}")
