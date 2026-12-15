"""The ``jarvis`` command line, run as a separate process like a user would."""

from __future__ import annotations

import json
import shutil
import subprocess
import sys
from pathlib import Path

import pytest

pytestmark = pytest.mark.integration


def jarvis(home: Path, *args: str, timeout: float = 90) -> subprocess.CompletedProcess[str]:
    return subprocess.run(
        [sys.executable, "-m", "jarvis", "--home", str(home), *args],
        capture_output=True,
        text=True,
        timeout=timeout,
        stdin=subprocess.DEVNULL,
        check=False,
    )


def test_version(tmp_path: Path) -> None:
    result = jarvis(tmp_path, "version")
    assert result.returncode == 0
    assert json.loads(result.stdout)["jarvis"]


def test_config_commands(tmp_path: Path) -> None:
    assert jarvis(tmp_path, "config", "path").stdout.strip().endswith("config.json")
    assert jarvis(tmp_path, "config", "set", "clip.clip_seconds=45", "video.fps=144").returncode == 0
    shown = json.loads(jarvis(tmp_path, "config", "show").stdout)
    assert shown["clip"]["clip_seconds"] == 45 and shown["video"]["fps"] == 144
    bad = jarvis(tmp_path, "config", "set", "clip.clip_seconds=2")
    assert bad.returncode == 1 and "clip.clip_seconds" in bad.stderr
    assert jarvis(tmp_path, "config", "reset", "--yes").returncode == 0
    assert json.loads(jarvis(tmp_path, "config", "show").stdout)["clip"]["clip_seconds"] == 30


@pytest.mark.skipif(shutil.which("ffmpeg") is None, reason="needs ffmpeg")
def test_record_saves_a_clip_and_exits(tmp_path: Path) -> None:
    clips = tmp_path / "clips"
    result = jarvis(
        tmp_path, "record", "--source", "test", "--encoder", "x264", "--fps", "30", "--seconds", "5",
        "--trigger-after", "4", "--exit-after-save", "--duration", "60", "--no-hotkey", "--output", str(clips),
    )  # fmt: skip
    assert result.returncode == 0, result.stdout + result.stderr
    saved = list(clips.glob("*.mp4"))
    assert len(saved) == 1
    assert "clip saved" in result.stdout
    assert not list((tmp_path / "data" / "buffer").glob("jarvis-session-*"))


@pytest.mark.skipif(shutil.which("ffmpeg") is None, reason="needs ffmpeg")
def test_ffmpeg_check(tmp_path: Path) -> None:
    result = jarvis(tmp_path, "ffmpeg", "check")
    assert result.returncode == 0, result.stderr
    assert "libx264" in result.stdout and "concatf" in result.stdout
