"""Hotkey model: parse, normalise and format combinations such as ``Ctrl+Alt+F8``; detect conflicts.

Pure Python (no OS calls), so it is shared by the config schema, the settings UI and every backend.
"""

from __future__ import annotations

from collections.abc import Iterable, Mapping
from dataclasses import dataclass

from jarvis.core.errors import HotkeyParseError

# Canonical modifier names, in display order, with their RegisterHotKey flags.
MODIFIERS: tuple[str, ...] = ("Ctrl", "Alt", "Shift", "Win")
MOD_FLAGS: dict[str, int] = {"Alt": 0x0001, "Ctrl": 0x0002, "Shift": 0x0004, "Win": 0x0008}
MOD_NOREPEAT = 0x4000
# Virtual-key codes used to double-check modifier state (GetAsyncKeyState).
MODIFIER_VKS: dict[str, tuple[int, ...]] = {
    "Ctrl": (0x11,),
    "Alt": (0x12,),
    "Shift": (0x10,),
    "Win": (0x5B, 0x5C),
}

_MODIFIER_ALIASES: dict[str, str] = {
    "ctrl": "Ctrl",
    "control": "Ctrl",
    "ctl": "Ctrl",
    "alt": "Alt",
    "menu": "Alt",
    "option": "Alt",
    "shift": "Shift",
    "win": "Win",
    "windows": "Win",
    "super": "Win",
    "meta": "Win",
    "cmd": "Win",
    "lwin": "Win",
    "rwin": "Win",
}


def _build_key_table() -> dict[str, int]:
    keys: dict[str, int] = {}
    for offset in range(26):
        keys[chr(ord("A") + offset)] = 0x41 + offset
    for digit in range(10):
        keys[str(digit)] = 0x30 + digit
        keys[f"Numpad{digit}"] = 0x60 + digit
    for number in range(1, 25):
        keys[f"F{number}"] = 0x70 + number - 1
    keys.update(
        {
            "NumpadMultiply": 0x6A,
            "NumpadAdd": 0x6B,
            "NumpadSubtract": 0x6D,
            "NumpadDecimal": 0x6E,
            "NumpadDivide": 0x6F,
            "Space": 0x20,
            "Enter": 0x0D,
            "Tab": 0x09,
            "Escape": 0x1B,
            "Backspace": 0x08,
            "Insert": 0x2D,
            "Delete": 0x2E,
            "Home": 0x24,
            "End": 0x23,
            "PageUp": 0x21,
            "PageDown": 0x22,
            "Left": 0x25,
            "Up": 0x26,
            "Right": 0x27,
            "Down": 0x28,
            "PrintScreen": 0x2C,
            "Pause": 0x13,
            "ScrollLock": 0x91,
            "CapsLock": 0x14,
            "NumLock": 0x90,
            "Semicolon": 0xBA,
            "Equals": 0xBB,
            "Comma": 0xBC,
            "Minus": 0xBD,
            "Period": 0xBE,
            "Slash": 0xBF,
            "Backquote": 0xC0,
            "LeftBracket": 0xDB,
            "Backslash": 0xDC,
            "RightBracket": 0xDD,
            "Quote": 0xDE,
            "VolumeMute": 0xAD,
            "VolumeDown": 0xAE,
            "VolumeUp": 0xAF,
            "MediaNext": 0xB0,
            "MediaPrevious": 0xB1,
            "MediaStop": 0xB2,
            "MediaPlayPause": 0xB3,
        }
    )
    return keys


KEY_VK: dict[str, int] = _build_key_table()
VK_KEY: dict[int, str] = {vk: name for name, vk in KEY_VK.items()}

_KEY_ALIASES: dict[str, str] = {
    "esc": "Escape",
    "return": "Enter",
    "del": "Delete",
    "ins": "Insert",
    "pgup": "PageUp",
    "pgdn": "PageDown",
    "pgdown": "PageDown",
    "prtsc": "PrintScreen",
    "prtscr": "PrintScreen",
    "print": "PrintScreen",
    "printscr": "PrintScreen",
    "scrlk": "ScrollLock",
    "break": "Pause",
    "spacebar": "Space",
    "bksp": "Backspace",
    "back": "Backspace",
    "arrowup": "Up",
    "arrowdown": "Down",
    "arrowleft": "Left",
    "arrowright": "Right",
    "`": "Backquote",
    "grave": "Backquote",
    "tilde": "Backquote",
    "-": "Minus",
    "=": "Equals",
    "[": "LeftBracket",
    "]": "RightBracket",
    ";": "Semicolon",
    "'": "Quote",
    ",": "Comma",
    ".": "Period",
    "/": "Slash",
    "\\": "Backslash",
    "playpause": "MediaPlayPause",
    "mediaprev": "MediaPrevious",
}
for _digit in range(10):
    for _prefix in ("num", "kp", "numpad"):
        _KEY_ALIASES[f"{_prefix}{_digit}"] = f"Numpad{_digit}"
_KEY_LOOKUP: dict[str, str] = {name.lower(): name for name in KEY_VK}
_KEY_LOOKUP.update(_KEY_ALIASES)

# Keys that may be bound without a modifier. Binding e.g. a bare letter globally would swallow it for typing.
_BARE_OK: frozenset[str] = frozenset(
    {f"F{n}" for n in range(1, 25)}
    | {f"Numpad{d}" for d in range(10)}
    | {
        "Pause",
        "ScrollLock",
        "Insert",
        "PrintScreen",
        "NumpadMultiply",
        "NumpadAdd",
        "NumpadSubtract",
        "NumpadDecimal",
        "NumpadDivide",
        "VolumeMute",
        "VolumeDown",
        "VolumeUp",
        "MediaNext",
        "MediaPrevious",
        "MediaStop",
        "MediaPlayPause",
    }
)

# Combinations owned by Windows or common gaming overlays. Binding them is allowed but warned about.
KNOWN_SHORTCUTS: dict[str, str] = {
    "Alt+F4": "Windows: close the active window",
    "Alt+Tab": "Windows: switch windows",
    "Alt+Escape": "Windows: cycle windows",
    "Alt+Space": "Windows: window menu",
    "Ctrl+Escape": "Windows: Start menu",
    "Ctrl+Shift+Escape": "Windows: Task Manager",
    "Ctrl+Alt+Delete": "Windows: security screen",
    "Win+L": "Windows: lock",
    "Win+D": "Windows: show desktop",
    "Win+G": "Xbox Game Bar",
    "Alt+Win+G": "Xbox Game Bar: record what happened",
    "Alt+Win+R": "Xbox Game Bar: start/stop recording",
    "Shift+Win+S": "Windows: Snipping Tool",
    "PrintScreen": "Windows: Snipping Tool (Windows 11 default)",
    "Alt+Z": "NVIDIA App overlay",
    "Alt+F1": "NVIDIA App: screenshot",
    "Alt+F9": "NVIDIA App: start/stop recording",
    "Alt+F10": "NVIDIA App: save Instant Replay",
    "Alt+Shift+F10": "NVIDIA App: toggle Instant Replay",
    "Ctrl+Shift+S": "AMD Software: save Instant Replay",
    "Ctrl+Shift+E": "AMD Software: start/stop recording",
}


@dataclass(frozen=True, order=True)
class Hotkey:
    """A key plus a set of modifiers. ``str(hotkey)`` gives the canonical form, e.g. ``Ctrl+Alt+F8``."""

    key: str
    modifiers: frozenset[str] = frozenset()

    def __post_init__(self) -> None:
        if self.key not in KEY_VK:
            raise HotkeyParseError(f"Unknown key {self.key!r}")
        unknown = set(self.modifiers) - set(MODIFIERS)
        if unknown:
            raise HotkeyParseError(f"Unknown modifier(s): {', '.join(sorted(unknown))}")

    def __str__(self) -> str:
        return "+".join([m for m in MODIFIERS if m in self.modifiers] + [self.key])

    @property
    def vk(self) -> int:
        return KEY_VK[self.key]

    @property
    def mod_flags(self) -> int:
        flags = 0
        for modifier in self.modifiers:
            flags |= MOD_FLAGS[modifier]
        return flags


def parse_hotkey(text: str) -> Hotkey:
    """Parse ``"ctrl + alt + f8"`` style text. Raises :class:`HotkeyParseError` with a readable message."""
    if not text or not text.strip():
        raise HotkeyParseError("Hotkey is empty")
    raw_parts = [part.strip() for part in _split(text)]
    if any(not part for part in raw_parts):
        raise HotkeyParseError(f"Malformed hotkey {text!r} (empty part)")
    modifiers: set[str] = set()
    keys: list[str] = []
    for part in raw_parts:
        lowered = part.lower()
        if lowered in _MODIFIER_ALIASES:
            modifier = _MODIFIER_ALIASES[lowered]
            if modifier in modifiers:
                raise HotkeyParseError(f"Modifier {modifier} appears twice in {text!r}")
            modifiers.add(modifier)
            continue
        key = _KEY_LOOKUP.get(lowered)
        if key is None:
            raise HotkeyParseError(f"Unknown key {part!r} in {text!r}")
        keys.append(key)
    if not keys:
        raise HotkeyParseError(f"Hotkey {text!r} has modifiers but no key")
    if len(keys) > 1:
        raise HotkeyParseError(f"Hotkey {text!r} has more than one non-modifier key ({', '.join(keys)})")
    key = keys[0]
    if not modifiers and key not in _BARE_OK:
        raise HotkeyParseError(
            f"{key} needs a modifier (Ctrl/Alt/Shift/Win): a global hotkey on a bare {key} "
            "would block typing it in every application"
        )
    return Hotkey(key=key, modifiers=frozenset(modifiers))


def normalize_hotkey(text: str) -> str:
    return str(parse_hotkey(text))


def _split(text: str) -> list[str]:
    """Split ``"Ctrl + Alt + F8"`` on '+'. (The '+' key itself is spelled ``Equals`` or ``NumpadAdd``.)"""
    return text.replace(" ", "").split("+")


def known_shortcut(hotkey: Hotkey) -> str | None:
    """Description of the Windows/overlay function already bound to this combination, if any."""
    return KNOWN_SHORTCUTS.get(str(hotkey))


@dataclass(frozen=True)
class Conflict:
    hotkey: Hotkey
    actions: tuple[str, ...]


def find_conflicts(bindings: Mapping[str, Hotkey | None]) -> list[Conflict]:
    """Return every hotkey bound to more than one action."""
    by_hotkey: dict[Hotkey, list[str]] = {}
    for action, hotkey in bindings.items():
        if hotkey is not None:
            by_hotkey.setdefault(hotkey, []).append(action)
    return [Conflict(hk, tuple(actions)) for hk, actions in sorted(by_hotkey.items()) if len(actions) > 1]


def parse_bindings(bindings: Mapping[str, str | None]) -> dict[str, Hotkey | None]:
    return {action: (parse_hotkey(text) if text else None) for action, text in bindings.items()}


def describe(hotkeys: Iterable[Hotkey]) -> str:
    return ", ".join(str(h) for h in hotkeys)
