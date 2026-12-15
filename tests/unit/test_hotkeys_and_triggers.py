from __future__ import annotations

from collections.abc import Callable, Mapping

import pytest

from jarvis.core.triggers import TriggerGate
from jarvis.hotkeys.keys import Hotkey, find_conflicts, known_shortcut, normalize_hotkey, parse_bindings, parse_hotkey
from jarvis.hotkeys.manager import HotkeyManager
from tests.conftest import FakeClock

# --------------------------------------------------------------------------- parsing


@pytest.mark.parametrize(
    ("text", "canonical"),
    [
        ("alt+f8", "Alt+F8"),
        ("Shift + Alt + F8", "Alt+Shift+F8"),
        ("control+shift+s", "Ctrl+Shift+S"),
        ("win+alt+r", "Alt+Win+R"),
        ("ctrl+num5", "Ctrl+Numpad5"),
        ("ctrl+pgup", "Ctrl+PageUp"),
        ("F13", "F13"),
        ("Pause", "Pause"),
        ("ctrl+`", "Ctrl+Backquote"),
        ("Alt+Shift+F7", "Alt+Shift+F7"),
    ],
)
def test_parse_and_normalize(text: str, canonical: str) -> None:
    assert normalize_hotkey(text) == canonical


@pytest.mark.parametrize(
    "text",
    ["", "   ", "Ctrl+", "Ctrl++S", "Ctrl+Ctrl+S", "Ctrl+Alt", "Ctrl+S+D", "Ctrl+Banana", "S", "Space", "1"],
)
def test_invalid_hotkeys(text: str) -> None:
    with pytest.raises(ValueError):
        parse_hotkey(text)


def test_virtual_key_codes() -> None:
    hotkey = parse_hotkey("Ctrl+Alt+F8")
    assert hotkey.vk == 0x77
    assert hotkey.mod_flags == 0x0001 | 0x0002
    assert parse_hotkey("Win+A").vk == 0x41


def test_conflicts_between_actions() -> None:
    bindings = parse_bindings({"save": "Alt+F8", "alt": "alt + f8", "pause": "Alt+F7", "none": None})
    conflicts = find_conflicts(bindings)
    assert len(conflicts) == 1
    assert conflicts[0].hotkey == Hotkey("F8", frozenset({"Alt"}))
    assert conflicts[0].actions == ("save", "alt")


def test_known_shortcuts_are_flagged() -> None:
    assert known_shortcut(parse_hotkey("alt+f10")) is not None
    assert known_shortcut(parse_hotkey("alt+f8")) is None


# --------------------------------------------------------------------------- manager


class FakeBackend:
    name = "fake"

    def __init__(self, on_hotkey: Callable[[str], None], refuse: frozenset[str] = frozenset()) -> None:
        self.on_hotkey = on_hotkey
        self.refuse = refuse
        self.registered: dict[str, Hotkey] = {}

    def start(self) -> None:
        pass

    def stop(self) -> None:
        pass

    def apply(self, bindings: Mapping[str, Hotkey]) -> dict[str, str]:
        self.registered = {a: h for a, h in bindings.items() if str(h) not in self.refuse}
        return {a: "already used by another application" for a, h in bindings.items() if str(h) in self.refuse}


def make_manager(refuse: frozenset[str] = frozenset()) -> tuple[HotkeyManager, list[FakeBackend], list[str]]:
    backends: list[FakeBackend] = []
    actions: list[str] = []

    def factory(_name: str, on_hotkey: Callable[[str], None]) -> FakeBackend:
        backend = FakeBackend(on_hotkey, refuse)
        backends.append(backend)
        return backend

    manager = HotkeyManager(actions.append, "fake", backend_factory=factory)
    manager.start()
    return manager, backends, actions


def test_manager_reports_conflicts_and_registration_failures() -> None:
    manager, backends, _ = make_manager(refuse=frozenset({"Alt+F7"}))
    result = manager.apply(
        {"save_clip": "Alt+F8", "save_clip_alt": "alt+f8", "toggle_voice": "Alt+F7", "toggle_buffer": "Ctrl+Nope"}
    )
    assert set(result.registered) == {"save_clip"}
    assert "already used for Save clip" in result.problems["save_clip_alt"]
    assert "could not be registered" in result.problems["toggle_voice"]
    assert "not a valid hotkey" in result.problems["toggle_buffer"]
    assert set(backends[0].registered) == {"save_clip"}
    manager.stop()


def test_manager_dispatches_actions_off_the_hotkey_thread() -> None:
    manager, backends, actions = make_manager()
    manager.apply({"save_clip": "Alt+F8"})
    backends[0].on_hotkey("save_clip")
    manager.stop()  # waits for nothing but the queued action may still run; give it a moment
    import time

    deadline = time.monotonic() + 2
    while not actions and time.monotonic() < deadline:
        time.sleep(0.01)
    assert actions == ["save_clip"]


def test_manager_warns_about_system_shortcuts() -> None:
    manager, _, _ = make_manager()
    result = manager.apply({"save_clip": "Alt+F10"})
    assert any("NVIDIA" in note for note in result.notes)


# --------------------------------------------------------------------------- cooldown gate


def test_cooldown_gate(fake_clock: FakeClock) -> None:
    gate = TriggerGate(5.0, clock=fake_clock)
    assert gate.try_accept().accepted
    fake_clock.advance(2)
    decision = gate.try_accept()
    assert not decision.accepted
    assert decision.retry_in == pytest.approx(3)
    fake_clock.advance(3)
    assert gate.try_accept().accepted
    gate.cooldown_s = 0
    assert gate.try_accept().accepted
    with pytest.raises(ValueError):
        gate.cooldown_s = -1
