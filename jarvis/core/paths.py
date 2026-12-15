"""Where Jarvis keeps its files.

Windows layout:
    %APPDATA%\\Jarvis\\config.json             settings (roams with the user profile)
    %LOCALAPPDATA%\\Jarvis\\logs, buffer, ...   machine-local data
    <Videos>\\Jarvis                           saved clips (default)

Set the ``JARVIS_HOME`` environment variable to keep everything under one folder instead
(portable installs, tests, CI).
"""

from __future__ import annotations

import os
import sys
from dataclasses import dataclass
from pathlib import Path

APP_NAME = "Jarvis"
ENV_HOME = "JARVIS_HOME"


@dataclass(frozen=True)
class AppPaths:
    config_dir: Path
    data_dir: Path

    @property
    def config_file(self) -> Path:
        return self.config_dir / "config.json"

    @property
    def logs_dir(self) -> Path:
        return self.data_dir / "logs"

    @property
    def default_buffer_dir(self) -> Path:
        return self.data_dir / "buffer"

    @property
    def work_dir(self) -> Path:
        """Scratch space for exports (concat lists, temporary files)."""
        return self.data_dir / "work"

    @property
    def models_dir(self) -> Path:
        return self.data_dir / "models"

    @property
    def ffmpeg_dir(self) -> Path:
        return self.data_dir / "ffmpeg"

    @property
    def cache_dir(self) -> Path:
        return self.data_dir / "cache"

    @property
    def thumbs_dir(self) -> Path:
        return self.data_dir / "thumbs"

    def ensure(self) -> None:
        for directory in (self.config_dir, self.data_dir, self.logs_dir, self.work_dir, self.cache_dir):
            directory.mkdir(parents=True, exist_ok=True)

    @classmethod
    def under(cls, root: Path) -> AppPaths:
        """Portable layout: everything below one root folder."""
        return cls(config_dir=root / "config", data_dir=root / "data")


def default_paths() -> AppPaths:
    home = os.environ.get(ENV_HOME)
    if home:
        return AppPaths.under(Path(home).expanduser().resolve())
    if sys.platform == "win32":
        appdata = os.environ.get("APPDATA") or str(Path.home() / "AppData" / "Roaming")
        local = os.environ.get("LOCALAPPDATA") or str(Path.home() / "AppData" / "Local")
        return AppPaths(config_dir=Path(appdata) / APP_NAME, data_dir=Path(local) / APP_NAME)
    xdg_config = os.environ.get("XDG_CONFIG_HOME") or str(Path.home() / ".config")
    xdg_data = os.environ.get("XDG_DATA_HOME") or str(Path.home() / ".local" / "share")
    return AppPaths(config_dir=Path(xdg_config) / "jarvis", data_dir=Path(xdg_data) / "jarvis")


def default_clips_dir() -> Path:
    """``<Videos known folder>\\Jarvis`` (follows OneDrive/relocated Videos folders on Windows)."""
    videos: Path | None = None
    if sys.platform == "win32":
        from jarvis.platform import win32

        videos = win32.known_folder_videos()
    if videos is None:
        videos = Path.home() / "Videos"
    return videos / APP_NAME


def app_base_dir() -> Path:
    """Folder the app runs from: the .exe folder when frozen, the repository root otherwise."""
    if getattr(sys, "frozen", False):
        return Path(sys.executable).resolve().parent
    return Path(__file__).resolve().parents[2]


def bundle_dir() -> Path | None:
    """PyInstaller one-file extraction folder (``sys._MEIPASS``), if running frozen."""
    meipass = getattr(sys, "_MEIPASS", None)
    return Path(meipass) if meipass else None
