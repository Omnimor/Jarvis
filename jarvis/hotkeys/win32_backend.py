"""Global hotkeys with Win32 ``RegisterHotKey``.

Windows itself watches for the registered combinations, so ordinary keypresses cost nothing (unlike a
keyboard hook) and the hotkeys keep working while a fullscreen game - even one running as administrator -
has focus. Registration fails if another application already owns a combination; that is reported as a
conflict. Hotkeys belong to the thread that registered them, so one thread owns them all and runs a
message loop; other threads send it work through ``PostThreadMessageW``.

Import this module only when ``sys.platform == "win32"``.
"""

from __future__ import annotations

import sys

if sys.platform != "win32":  # pragma: no cover
    raise ImportError("jarvis.hotkeys.win32_backend is only available on Windows")

import ctypes
import itertools
import logging
import queue
import threading
from collections.abc import Callable, Mapping
from concurrent.futures import Future
from ctypes import wintypes
from typing import Any

from jarvis.hotkeys.keys import MOD_NOREPEAT, Hotkey

log = logging.getLogger(__name__)

WM_HOTKEY = 0x0312
WM_QUIT = 0x0012
WM_APP_COMMAND = 0x8000 + 1
PM_NOREMOVE = 0x0000
ERROR_HOTKEY_ALREADY_REGISTERED = 1409

_user32 = ctypes.WinDLL("user32", use_last_error=True)
_kernel32 = ctypes.WinDLL("kernel32", use_last_error=True)

_user32.RegisterHotKey.argtypes = [wintypes.HWND, ctypes.c_int, wintypes.UINT, wintypes.UINT]
_user32.RegisterHotKey.restype = wintypes.BOOL
_user32.UnregisterHotKey.argtypes = [wintypes.HWND, ctypes.c_int]
_user32.UnregisterHotKey.restype = wintypes.BOOL
_user32.GetMessageW.argtypes = [ctypes.POINTER(wintypes.MSG), wintypes.HWND, wintypes.UINT, wintypes.UINT]
_user32.GetMessageW.restype = wintypes.BOOL
_user32.PeekMessageW.argtypes = [
    ctypes.POINTER(wintypes.MSG), wintypes.HWND, wintypes.UINT, wintypes.UINT, wintypes.UINT,
]  # fmt: skip
_user32.PeekMessageW.restype = wintypes.BOOL
_user32.PostThreadMessageW.argtypes = [wintypes.DWORD, wintypes.UINT, wintypes.WPARAM, wintypes.LPARAM]
_user32.PostThreadMessageW.restype = wintypes.BOOL
_kernel32.GetCurrentThreadId.restype = wintypes.DWORD


def describe_error(code: int) -> str:
    if code == ERROR_HOTKEY_ALREADY_REGISTERED:
        return "already used by another application"
    return f"{ctypes.FormatError(code).strip()} (error {code})"


class Win32HotkeyBackend:
    """Owns the hotkey thread. ``on_hotkey(action)`` runs on that thread and must return quickly."""

    name = "win32"

    def __init__(self, on_hotkey: Callable[[str], None]) -> None:
        self._on_hotkey = on_hotkey
        self._thread: threading.Thread | None = None
        self._thread_id = 0
        self._ready = threading.Event()
        self._commands: queue.Queue[tuple[Callable[[], Any], Future[Any]]] = queue.Queue()
        self._ids = itertools.count(1)
        self._registered: dict[int, tuple[str, Hotkey]] = {}

    def start(self) -> None:
        if self._thread is not None:
            return
        self._thread = threading.Thread(target=self._run, name="hotkeys", daemon=True)
        self._thread.start()
        if not self._ready.wait(5):
            raise RuntimeError("The hotkey thread did not start")

    def stop(self) -> None:
        thread = self._thread
        if thread is None:
            return
        _user32.PostThreadMessageW(self._thread_id, WM_QUIT, 0, 0)
        thread.join(5)
        self._thread = None

    def apply(self, bindings: Mapping[str, Hotkey]) -> dict[str, str]:
        """Replace all registrations; returns ``{action: error}`` for combinations that could not be registered."""
        return self._call(lambda: self._register_all(bindings))

    def _call(self, func: Callable[[], Any]) -> Any:
        if self._thread is None:
            raise RuntimeError("The hotkey backend is not running")
        future: Future[Any] = Future()
        self._commands.put((func, future))
        if not _user32.PostThreadMessageW(self._thread_id, WM_APP_COMMAND, 0, 0):
            raise RuntimeError(f"PostThreadMessageW failed (error {ctypes.get_last_error()})")
        return future.result(timeout=5)

    # ------------------------------------------------------------------ hotkey thread

    def _run(self) -> None:
        msg = wintypes.MSG()
        _user32.PeekMessageW(ctypes.byref(msg), None, 0x0400, 0x0400, PM_NOREMOVE)  # creates the message queue
        self._thread_id = int(_kernel32.GetCurrentThreadId())
        self._ready.set()
        try:
            while True:
                result = _user32.GetMessageW(ctypes.byref(msg), None, 0, 0)
                if result in (0, -1):  # WM_QUIT or error
                    break
                if msg.message == WM_HOTKEY:
                    entry = self._registered.get(int(msg.wParam))
                    if entry is not None:
                        try:
                            self._on_hotkey(entry[0])
                        except Exception:
                            log.exception("Hotkey handler for %s failed", entry[0])
                elif msg.message == WM_APP_COMMAND:
                    self._drain_commands()
        finally:
            self._unregister_all()

    def _drain_commands(self) -> None:
        while True:
            try:
                func, future = self._commands.get_nowait()
            except queue.Empty:
                return
            try:
                future.set_result(func())
            except Exception as exc:
                future.set_exception(exc)

    def _register_all(self, bindings: Mapping[str, Hotkey]) -> dict[str, str]:
        self._unregister_all()
        self._ids = itertools.count(1)  # application hotkey ids must stay below 0xC000
        errors: dict[str, str] = {}
        for action, hotkey in bindings.items():
            hotkey_id = next(self._ids)
            if _user32.RegisterHotKey(None, hotkey_id, hotkey.mod_flags | MOD_NOREPEAT, hotkey.vk):
                self._registered[hotkey_id] = (action, hotkey)
                log.info("Registered hotkey %s for %s", hotkey, action)
            else:
                errors[action] = describe_error(ctypes.get_last_error())
                log.warning("Could not register hotkey %s for %s: %s", hotkey, action, errors[action])
        return errors

    def _unregister_all(self) -> None:
        for hotkey_id in list(self._registered):
            _user32.UnregisterHotKey(None, hotkey_id)
        self._registered.clear()
