"""Operating-system helpers. Windows implementations live in :mod:`jarvis.platform.win32` (import it only
under ``sys.platform == "win32"``); the data types below are available everywhere."""

from __future__ import annotations

import os
import subprocess
import sys
from dataclasses import dataclass
from pathlib import Path

VENDORS: dict[int, str] = {0x10DE: "nvidia", 0x1002: "amd", 0x1022: "amd", 0x8086: "intel", 0x1414: "microsoft"}


def vendor_name(vendor_id: int) -> str:
    return VENDORS.get(vendor_id, "unknown")


@dataclass(frozen=True)
class AdapterInfo:
    """A graphics adapter (GPU) as DXGI reports it."""

    index: int
    name: str
    vendor_id: int
    dedicated_vram: int
    software: bool

    @property
    def vendor(self) -> str:
        return vendor_name(self.vendor_id)


@dataclass(frozen=True)
class MonitorInfo:
    """A monitor (DXGI output). ``output_index`` is ddagrab's ``output_idx`` when ``adapter_index`` is 0."""

    index: int
    adapter_index: int
    output_index: int
    device_name: str
    adapter_name: str
    vendor_id: int
    left: int
    top: int
    right: int
    bottom: int
    rotation: int = 1
    hdr: bool = False
    bits_per_color: int | None = None
    hmonitor: int = 0

    @property
    def width(self) -> int:
        return self.right - self.left

    @property
    def height(self) -> int:
        return self.bottom - self.top

    @property
    def primary(self) -> bool:
        return self.left == 0 and self.top == 0

    @property
    def vendor(self) -> str:
        return vendor_name(self.vendor_id)

    def describe(self) -> str:
        flags = [f"{self.width}x{self.height}", f"at ({self.left},{self.top})"]
        if self.primary:
            flags.append("primary")
        if self.hdr:
            flags.append("HDR ON")
        return f"{self.device_name} {' '.join(flags)} on {self.adapter_name}"


@dataclass(frozen=True)
class WindowInfo:
    hwnd: int
    title: str
    pid: int
    exe: str | None
    left: int = 0
    top: int = 0
    right: int = 0
    bottom: int = 0

    @property
    def width(self) -> int:
        return self.right - self.left

    @property
    def height(self) -> int:
        return self.bottom - self.top


def open_path(path: Path) -> None:
    """Open a folder or file with the default application (Explorer on Windows)."""
    if sys.platform == "win32":
        os.startfile(path)
    elif sys.platform == "darwin":
        subprocess.Popen(["open", str(path)])
    else:
        subprocess.Popen(["xdg-open", str(path)], stdout=subprocess.DEVNULL, stderr=subprocess.DEVNULL)


def reveal_in_folder(path: Path) -> None:
    """Open the folder containing ``path`` with the file selected (Windows), or just the folder."""
    if sys.platform == "win32":
        subprocess.Popen(["explorer", f"/select,{path}"])
    else:
        open_path(path.parent)
