"""Classifying why an FFmpeg recorder process stopped, from the last lines it wrote to stderr."""

from __future__ import annotations

import re
from collections.abc import Sequence
from enum import StrEnum


class FailureKind(StrEnum):
    ENCODER = "encoder"
    CAPTURE = "capture"
    OUTPUT_CHANGED = "output_changed"  # monitor resolution/orientation changed: just restart
    ACCESS_LOST = "access_lost"  # lock screen, UAC prompt, fullscreen mode switch: restart soon
    DISK_FULL = "disk_full"
    UNKNOWN = "unknown"


_ENCODER_TAGS = re.compile(r"\[(h264|hevc|av1)_(nvenc|amf|qsv) @|\[lib(x264|x265|svtav1) @", re.I)
_CAPTURE_TAGS = re.compile(r"\[(Parsed_)?(ddagrab|gfxcapture|gdigrab|x11grab)[^\]]*@|\[(gdigrab|x11grab|lavfi) @", re.I)
_PATTERNS: list[tuple[FailureKind, re.Pattern[str]]] = [
    (FailureKind.DISK_FULL, re.compile(r"no space left on device|disk (is )?full", re.I)),
    (FailureKind.OUTPUT_CHANGED, re.compile(r"output changed|resolution changed|desktop (size|mode) changed", re.I)),
    (FailureKind.ACCESS_LOST, re.compile(r"access[_ ]lost|0x887a0026|ACCESS_DENIED|secure desktop", re.I)),
    (
        FailureKind.ENCODER,
        re.compile(
            r"nvenc|OpenEncodeSessionEx|nvEncodeAPI|nvcuda\.dll|No capable devices found|\bAMF\b|amfrt|"
            r"\bMFX\b|Error (while )?opening encoder|Error initializing output stream|Could not open encoder|"
            r"InitializeEncoder|incompatible client key|Provided device doesn't support",
            re.I,
        ),
    ),
    (
        FailureKind.CAPTURE,
        re.compile(
            r"DuplicateOutput|output duplication|Desktop Duplication|AcquireNextFrame|IDXGIOutput|"
            r"Failed to capture image|Can't find window|Cannot open display|Could not find window|"
            r"Graphics\.Capture|gfxcapture|ddagrab|gdigrab",
            re.I,
        ),
    ),
]


def classify_failure(stderr_lines: Sequence[str]) -> FailureKind:
    """Best guess at why the recorder failed. Error-level lines and component tags count most."""
    text = "\n".join(stderr_lines[-40:])
    for kind, pattern in _PATTERNS[:3]:
        if pattern.search(text):
            return kind
    errors = [line for line in stderr_lines if "[error]" in line or "[fatal]" in line] or list(stderr_lines)
    for line in reversed(errors):
        if _ENCODER_TAGS.search(line):
            return FailureKind.ENCODER
        if _CAPTURE_TAGS.search(line):
            return FailureKind.CAPTURE
    for kind, pattern in _PATTERNS[3:]:
        if pattern.search(text):
            return kind
    return FailureKind.UNKNOWN


# FFmpeg's follow-up lines that repeat an error without saying what went wrong
_GENERIC = re.compile(
    r"Task finished with error|Terminating thread|Nothing was written into output|Conversion failed|"
    r"Error while opening encoder|Could not open encoder before EOF|Error sending frames to consumers|"
    r"Error while filtering|Error initializing output stream|Error opening (input|output) files?\b|"
    r"Exiting normally|received signal",
    re.IGNORECASE,
)
_LEVEL_TAG = re.compile(r"\[(error|fatal|warning)\]\s*")
_ADDRESS = re.compile(r" @ (0x)?[0-9a-fA-F]+\]")


def summarize(stderr_lines: Sequence[str], limit: int = 3) -> str:
    """The most useful few stderr lines for a user-facing message.

    Error-level lines are preferred, and FFmpeg's generic follow-up lines ("Task finished with error",
    "Conversion failed!") are skipped when a more specific line says what actually went wrong.
    """
    lines = [line.strip() for line in stderr_lines if line.strip()]
    errors = [line for line in lines if "[error]" in line or "[fatal]" in line] or lines
    specific = [line for line in errors if not _GENERIC.search(line)]
    chosen = specific[-limit:] if specific else errors[-limit:]
    cleaned = [_ADDRESS.sub("]", _LEVEL_TAG.sub("", line)).strip() for line in chosen]
    return " | ".join(dict.fromkeys(line for line in cleaned if line))
