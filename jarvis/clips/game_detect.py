"""Find a friendly name for ``{game}`` in clip file names: the app in the foreground when the clip is triggered."""

from __future__ import annotations

import re
import sys

DESKTOP = "Desktop"

# Executable (lower-case, without .exe) -> display name, for games whose exe names are unhelpful.
FRIENDLY_NAMES: dict[str, str] = {
    "valorant-win64-shipping": "Valorant",
    "fortniteclient-win64-shipping": "Fortnite",
    "cs2": "Counter-Strike 2",
    "r5apex": "Apex Legends",
    "r5apex_dx12": "Apex Legends",
    "league of legends": "League of Legends",
    "overwatch": "Overwatch",
    "rocketleague": "Rocket League",
    "gta5": "GTA V",
    "gta5_enhanced": "GTA V",
    "eldenring": "Elden Ring",
    "dota2": "Dota 2",
    "rainbowsix": "Rainbow Six Siege",
    "rainbowsix_vulkan": "Rainbow Six Siege",
    "cod": "Call of Duty",
    "destiny2": "Destiny 2",
    "eft": "Escape from Tarkov",
    "escapefromtarkov": "Escape from Tarkov",
    "pubg": "PUBG",
    "tslgame": "PUBG",
    "rustclient": "Rust",
    "minecraft.windows": "Minecraft",
    "marvel-win64-shipping": "Marvel Rivals",
    "cyberpunk2077": "Cyberpunk 2077",
    "bf2042": "Battlefield 2042",
    "deadlock": "Deadlock",
}

# Processes that mean "no game in front": the shell, terminals, Jarvis itself.
DESKTOP_PROCESSES: frozenset[str] = frozenset(
    {
        "explorer",
        "shellexperiencehost",
        "startmenuexperiencehost",
        "searchhost",
        "searchapp",
        "applicationframehost",
        "lockapp",
        "python",
        "pythonw",
        "py",
        "jarvis",
        "windowsterminal",
        "cmd",
        "powershell",
        "pwsh",
        "conhost",
        "openconsole",
    }
)

_SUFFIXES = re.compile(r"(-win64-shipping|-win64|_win64|win64|_x64|-x64|_dx1[12]|_vulkan|-shipping)$", re.I)


def friendly_app_name(exe_name: str | None) -> str:
    """Turn ``VALORANT-Win64-Shipping.exe`` into ``Valorant``; shells/terminals become ``Desktop``."""
    if not exe_name:
        return DESKTOP
    base = exe_name.strip()
    if base.lower().endswith(".exe"):
        base = base[:-4]
    key = base.lower()
    if key in DESKTOP_PROCESSES:
        return DESKTOP
    if key in FRIENDLY_NAMES:
        return FRIENDLY_NAMES[key]
    cleaned = _SUFFIXES.sub("", base)
    cleaned = re.sub(r"[_\-.]+", " ", cleaned).strip() or base
    if cleaned.islower():
        cleaned = cleaned.title()
    return cleaned


def detect_game() -> str:
    """Friendly name of the foreground application, or ``Desktop``."""
    if sys.platform != "win32":
        return DESKTOP
    from jarvis.platform import win32

    return friendly_app_name(win32.foreground_process_name())
