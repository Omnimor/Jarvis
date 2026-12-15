"""Hotkey manager: validates bindings, reports conflicts, and runs actions off the hotkey thread."""

from __future__ import annotations

import logging
import sys
from collections.abc import Callable, Mapping
from concurrent.futures import ThreadPoolExecutor
from dataclasses import dataclass, field
from typing import Protocol

from jarvis.hotkeys.keys import Hotkey, find_conflicts, known_shortcut, parse_hotkey

log = logging.getLogger(__name__)

ACTION_LABELS: dict[str, str] = {
    "save_clip": "Save clip",
    "save_clip_alt": "Save clip (alternate length)",
    "toggle_buffer": "Pause/resume replay buffer",
    "toggle_voice": "Voice listening on/off",
    "open_clips_folder": "Open clips folder",
    "push_to_listen": "Push to listen",
}


class Backend(Protocol):
    name: str

    def start(self) -> None: ...
    def stop(self) -> None: ...
    def apply(self, bindings: Mapping[str, Hotkey]) -> dict[str, str]: ...


class NullBackend:
    """Used where global hotkeys are not available (non-Windows development machines)."""

    name = "none"

    def start(self) -> None:
        pass

    def stop(self) -> None:
        pass

    def apply(self, bindings: Mapping[str, Hotkey]) -> dict[str, str]:
        return {}


@dataclass
class ApplyResult:
    registered: dict[str, Hotkey] = field(default_factory=dict)
    problems: dict[str, str] = field(default_factory=dict)
    notes: list[str] = field(default_factory=list)

    def messages(self) -> list[str]:
        return [f"{ACTION_LABELS.get(a, a)}: {p}" for a, p in self.problems.items()] + self.notes


def create_backend(name: str, on_hotkey: Callable[[str], None]) -> Backend:
    if sys.platform == "win32":
        if name == "pynput":
            log.warning("The pynput hotkey backend is not available yet; using Win32 RegisterHotKey")
        from jarvis.hotkeys.win32_backend import Win32HotkeyBackend

        return Win32HotkeyBackend(on_hotkey)
    return NullBackend()


class HotkeyManager:
    """Registers the configured bindings and calls ``on_action(action)`` on a worker thread."""

    def __init__(
        self,
        on_action: Callable[[str], None],
        backend_name: str = "win32",
        backend_factory: Callable[[str, Callable[[str], None]], Backend] = create_backend,
    ) -> None:
        self._on_action = on_action
        self._executor = ThreadPoolExecutor(max_workers=1, thread_name_prefix="hotkey-action")
        self._backend = backend_factory(backend_name, self._dispatch)
        self._started = False
        self.last_result = ApplyResult()

    @property
    def backend_name(self) -> str:
        return self._backend.name

    def start(self) -> None:
        self._backend.start()
        self._started = True

    def stop(self) -> None:
        if self._started:
            self._backend.stop()
            self._started = False
        self._executor.shutdown(wait=False, cancel_futures=True)

    def _dispatch(self, action: str) -> None:
        log.info("Hotkey pressed: %s", action)
        self._executor.submit(self._run_action, action)

    def _run_action(self, action: str) -> None:
        try:
            self._on_action(action)
        except Exception:
            log.exception("Hotkey action %s failed", action)

    def apply(self, bindings: Mapping[str, str | None], *, skip: frozenset[str] = frozenset()) -> ApplyResult:
        """Validate and register ``{action: "Ctrl+Alt+F8" | None}``. Never raises for bad bindings."""
        result = ApplyResult()
        parsed: dict[str, Hotkey] = {}
        for action, text in bindings.items():
            if not text or action in skip:
                continue
            try:
                parsed[action] = parse_hotkey(text)
            except ValueError as exc:
                result.problems[action] = f"{text!r} is not a valid hotkey ({exc})"
        for conflict in find_conflicts(dict(parsed)):
            keep, *others = conflict.actions
            for other in others:
                parsed.pop(other, None)
                result.problems[other] = f"{conflict.hotkey} is already used for {ACTION_LABELS.get(keep, keep)}"
        for action, hotkey in parsed.items():
            owner = known_shortcut(hotkey)
            if owner:
                result.notes.append(f"{hotkey} ({ACTION_LABELS.get(action, action)}) is also a shortcut of {owner}.")
        errors = self._backend.apply(parsed) if self._started else {}
        for action, error in errors.items():
            result.problems[action] = f"{parsed.pop(action)} could not be registered: {error}"
        if self._backend.name == "none":
            parsed = {}
            result.notes.append("Global hotkeys are only available on Windows; use the console keys instead.")
        result.registered = parsed
        self.last_result = result
        for message in result.messages():
            log.info("Hotkeys: %s", message)
        return result
