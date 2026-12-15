"""What the installed FFmpeg can do: filters (ddagrab, gfxcapture), encoders, protocols, input devices.

Hardware encoders are listed by every build whether or not the GPU and driver support them, so each one is
checked with a tiny test encode the first time it is needed. Results are cached per FFmpeg binary and GPU.
"""

from __future__ import annotations

import hashlib
import json
import logging
import re
import subprocess
import threading
from dataclasses import dataclass
from pathlib import Path

from jarvis.core.fsutil import atomic_write_text
from jarvis.core.subproc import run_hidden
from jarvis.recorder.diagnostics import summarize
from jarvis.recorder.ffmpeg import FFmpegInfo

log = logging.getLogger(__name__)

SOFTWARE_ENCODERS = frozenset({"libx264", "libx265", "libsvtav1", "libaom-av1"})

# " TSC name  V->V  description" up to FFmpeg 8; FFmpeg 9 dropped the C (command support) column: " TS name ..."
_FILTER_RE = re.compile(r"^\s*[T.][S.][C.]?\s+(\S+)\s+\S+->\S+(?:\s|$)")
# fewer filters than this means the listing format changed again: ask FFmpeg about each filter instead
MIN_PLAUSIBLE_FILTERS = 20
_ENCODER_RE = re.compile(r"^\s*[VAS.][F.][S.][X.][B.][D.]\s+([A-Za-z0-9_\-]+)\s")
_DEVICE_RE = re.compile(r"^\s?([D ])([E ])\s+(\S+)\s")


@dataclass(frozen=True)
class Listing:
    filters: frozenset[str]
    encoders: frozenset[str]
    input_protocols: frozenset[str]
    input_devices: frozenset[str]


def parse_filters(text: str) -> frozenset[str]:
    return frozenset(m.group(1) for line in text.splitlines() if (m := _FILTER_RE.match(line)))


def parse_encoders(text: str) -> frozenset[str]:
    return frozenset(m.group(1) for line in text.splitlines() if (m := _ENCODER_RE.match(line)))


def parse_input_protocols(text: str) -> frozenset[str]:
    names: set[str] = set()
    section = None
    for line in text.splitlines():
        stripped = line.strip()
        if stripped.endswith(":"):
            section = stripped[:-1].lower()
            continue
        if section == "input" and stripped:
            names.add(stripped)
    return frozenset(names)


def parse_input_devices(text: str) -> frozenset[str]:
    names: set[str] = set()
    for line in text.splitlines():
        match = _DEVICE_RE.match(line)
        if match and match.group(1) == "D":
            names.update(match.group(3).split(","))
    return frozenset(names)


def _list(ffmpeg: Path, flag: str) -> str:
    result = run_hidden([ffmpeg, "-hide_banner", flag], timeout=20)
    return result.stdout


def filter_exists(ffmpeg: Path, name: str) -> bool:
    """Ask FFmpeg about one filter (prints ``Filter <name>`` or ``Unknown filter '<name>'``)."""
    try:
        result = run_hidden([ffmpeg, "-hide_banner", "-h", f"filter={name}"], timeout=20)
    except (OSError, subprocess.TimeoutExpired):
        return False
    return re.search(rf"^Filter {re.escape(name)}\s*$", result.stdout, re.MULTILINE) is not None


def read_listing(ffmpeg: Path) -> Listing:
    return Listing(
        filters=parse_filters(_list(ffmpeg, "-filters")),
        encoders=parse_encoders(_list(ffmpeg, "-encoders")),
        input_protocols=parse_input_protocols(_list(ffmpeg, "-protocols")),
        input_devices=parse_input_devices(_list(ffmpeg, "-devices")),
    )


def test_encode_args(ffmpeg: Path, encoder: str) -> list[str]:
    """A 3-frame encode to nowhere: fails fast if the GPU/driver cannot run ``encoder``."""
    argv = [str(ffmpeg), "-hide_banner", "-nostdin", "-loglevel", "error"]
    argv += ["-f", "lavfi", "-i", "color=c=black:s=640x360:r=30", "-frames:v", "3"]
    if encoder.endswith("_qsv"):
        argv += ["-vf", "format=nv12"]
    argv += ["-c:v", encoder, "-f", "null", "-"]
    return argv


def run_test_encode(ffmpeg: Path, encoder: str, timeout: float = 30.0) -> tuple[bool, str]:
    try:
        result = run_hidden(test_encode_args(ffmpeg, encoder), timeout=timeout)
    except subprocess.TimeoutExpired:
        return False, "timed out"
    except OSError as exc:
        return False, str(exc)
    return result.returncode == 0, summarize(result.stderr.splitlines(), limit=2)


class CapabilityProbe:
    """Lazily probes one FFmpeg binary; thread-safe."""

    def __init__(self, info: FFmpegInfo, cache_file: Path | None = None, gpu_key: str = "") -> None:
        self.info = info
        self._cache_file = cache_file
        self._lock = threading.Lock()
        self._listing: Listing | None = None
        self._key = self._cache_key(gpu_key)
        self._encoder_results: dict[str, bool] = {}
        self._encoder_details: dict[str, str] = {}
        self._failed_at_runtime: set[str] = set()
        self._filter_help: dict[str, bool] = {}
        self._load_cache()

    def _cache_key(self, gpu_key: str) -> str:
        try:
            stat = self.info.ffmpeg.stat()
            stamp = f"{stat.st_size}:{stat.st_mtime_ns}"
        except OSError:
            stamp = "?"
        raw = f"{self.info.ffmpeg}|{stamp}|{self.info.version}|{gpu_key}"
        return hashlib.sha256(raw.encode()).hexdigest()[:24]

    def _load_cache(self) -> None:
        if not self._cache_file or not self._cache_file.is_file():
            return
        try:
            data = json.loads(self._cache_file.read_text(encoding="utf-8"))
            entry = data.get(self._key, {})
            self._encoder_results = {str(k): bool(v) for k, v in entry.get("encoders", {}).items()}
        except (OSError, ValueError, AttributeError) as exc:
            log.debug("Ignoring unreadable capability cache: %s", exc)

    def _save_cache(self) -> None:
        if not self._cache_file:
            return
        try:
            data = {}
            if self._cache_file.is_file():
                try:
                    data = json.loads(self._cache_file.read_text(encoding="utf-8"))
                except ValueError:
                    data = {}
            data = {self._key: {"encoders": self._encoder_results}} | {k: v for k, v in data.items() if k != self._key}
            # keep the cache small: the current binary plus a few others
            data = dict(list(data.items())[:5])
            atomic_write_text(self._cache_file, json.dumps(data, indent=1))
        except OSError as exc:
            log.debug("Could not write capability cache: %s", exc)

    @property
    def listing(self) -> Listing:
        with self._lock:
            if self._listing is None:
                self._listing = read_listing(self.info.ffmpeg)
            return self._listing

    def has_filter(self, name: str) -> bool:
        listing = self.listing
        if len(listing.filters) >= MIN_PLAUSIBLE_FILTERS:
            return name in listing.filters
        with self._lock:
            known = self._filter_help.get(name)
        if known is None:
            log.warning("Unexpected `ffmpeg -filters` output; checking %s with `ffmpeg -h filter=%s`", name, name)
            known = filter_exists(self.info.ffmpeg, name)
            with self._lock:
                self._filter_help[name] = known
        return known

    def has_encoder(self, name: str) -> bool:
        return name in self.listing.encoders

    def has_input_device(self, name: str) -> bool:
        return name in self.listing.input_devices

    def has_protocol(self, name: str) -> bool:
        return name in self.listing.input_protocols

    def encoder_works(self, name: str, *, retest: bool = False) -> bool:
        """True if ``name`` is built in and (for hardware encoders) a test encode succeeded."""
        if not self.has_encoder(name):
            return False
        if name in SOFTWARE_ENCODERS:
            return True
        with self._lock:
            if name in self._failed_at_runtime and not retest:
                return False
            self._failed_at_runtime.discard(name)
            if not retest and name in self._encoder_results:
                return self._encoder_results[name]
        ok, detail = run_test_encode(self.info.ffmpeg, name)
        log.info(
            "Test encode with %s: %s%s", name, "OK" if ok else "failed", f" ({detail})" if detail and not ok else ""
        )
        with self._lock:
            self._encoder_results[name] = ok
            self._encoder_details[name] = detail
            self._save_cache()
        return ok

    def encoder_detail(self, name: str) -> str:
        with self._lock:
            return self._encoder_details.get(name, "")

    def mark_failed(self, name: str) -> None:
        """An encoder failed while recording: skip it until Jarvis restarts (not cached: the cause, such as
        another app using all NVENC sessions, is often temporary)."""
        with self._lock:
            self._failed_at_runtime.add(name)
