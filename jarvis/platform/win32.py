"""Windows helpers built on ctypes (no pywin32 dependency).

* Job Object: child processes (FFmpeg) are killed by Windows when Jarvis exits or crashes.
* DXGI: graphics adapters and monitors (with HDR state), in the order FFmpeg's ddagrab sees them.
* Known folders, foreground app, window list, process priority, DPI awareness, startup entry.
* SendInput / GetAsyncKeyState for hotkey self-tests and push-to-listen.

Import this module only when ``sys.platform == "win32"``.
"""

from __future__ import annotations

import sys

if sys.platform != "win32":  # pragma: no cover - guarded imports make this unreachable elsewhere
    raise ImportError("jarvis.platform.win32 is only available on Windows")

import ctypes
import functools
import logging
import threading
import uuid
import winreg
from ctypes import wintypes
from pathlib import Path
from typing import Any

import psutil

from jarvis.platform import AdapterInfo, MonitorInfo, WindowInfo

log = logging.getLogger(__name__)

_kernel32 = ctypes.WinDLL("kernel32", use_last_error=True)
_user32 = ctypes.WinDLL("user32", use_last_error=True)
_shell32 = ctypes.WinDLL("shell32", use_last_error=True)
_ole32 = ctypes.WinDLL("ole32", use_last_error=True)

# --------------------------------------------------------------------------- COM plumbing


class GUID(ctypes.Structure):
    _fields_ = [
        ("Data1", ctypes.c_uint32),
        ("Data2", ctypes.c_uint16),
        ("Data3", ctypes.c_uint16),
        ("Data4", ctypes.c_ubyte * 8),
    ]


def make_guid(text: str) -> GUID:
    value = uuid.UUID(text)
    guid = GUID()
    guid.Data1, guid.Data2, guid.Data3 = value.fields[0], value.fields[1], value.fields[2]
    for i, byte in enumerate(value.bytes[8:]):
        guid.Data4[i] = byte
    return guid


def _hresult_failed(hr: int) -> bool:
    return hr < 0


def _com_call(obj: ctypes.c_void_p, index: int, argtypes: list[Any], *args: Any) -> int:
    """Call method ``index`` of the COM interface ``obj``'s vtable; returns the HRESULT/ULONG."""
    vtable = ctypes.cast(obj, ctypes.POINTER(ctypes.POINTER(ctypes.c_void_p)))[0]
    prototype = ctypes.WINFUNCTYPE(ctypes.c_long, ctypes.c_void_p, *argtypes)
    method = prototype(vtable[index])
    return int(method(obj, *args))


def _release(obj: ctypes.c_void_p) -> None:
    if obj:
        _com_call(obj, 2, [])


# --------------------------------------------------------------------------- DXGI

_DXGI_ERROR_NOT_FOUND = 0x887A0002
_DXGI_ADAPTER_FLAG_SOFTWARE = 2
_DXGI_COLOR_SPACE_RGB_FULL_G2084_NONE_P2020 = 12  # HDR10 (PQ, BT.2020)

_IID_IDXGIFactory1 = "770aae78-f26f-4dba-a829-253c83d1b387"
_IID_IDXGIOutput6 = "068346e8-aaec-4b84-add7-137f513f77a1"

# vtable indices (IUnknown 0-2, IDXGIObject 3-6, then the interface's own methods)
_FACTORY1_ENUM_ADAPTERS1 = 12
_ADAPTER_ENUM_OUTPUTS = 7
_ADAPTER1_GET_DESC1 = 10
_OUTPUT_GET_DESC = 7
_OUTPUT6_GET_DESC1 = 27
_QUERY_INTERFACE = 0


class LUID(ctypes.Structure):
    _fields_ = [("LowPart", wintypes.DWORD), ("HighPart", wintypes.LONG)]


class DXGI_ADAPTER_DESC1(ctypes.Structure):
    _fields_ = [
        ("Description", ctypes.c_wchar * 128),
        ("VendorId", wintypes.UINT),
        ("DeviceId", wintypes.UINT),
        ("SubSysId", wintypes.UINT),
        ("Revision", wintypes.UINT),
        ("DedicatedVideoMemory", ctypes.c_size_t),
        ("DedicatedSystemMemory", ctypes.c_size_t),
        ("SharedSystemMemory", ctypes.c_size_t),
        ("AdapterLuid", LUID),
        ("Flags", wintypes.UINT),
    ]


_OUTPUT_DESC_FIELDS: list[tuple[str, Any]] = [
    ("DeviceName", ctypes.c_wchar * 32),
    ("DesktopCoordinates", wintypes.RECT),
    ("AttachedToDesktop", wintypes.BOOL),
    ("Rotation", wintypes.UINT),
    ("Monitor", wintypes.HMONITOR),
]


class DXGI_OUTPUT_DESC(ctypes.Structure):
    _fields_ = _OUTPUT_DESC_FIELDS


class DXGI_OUTPUT_DESC1(ctypes.Structure):
    _fields_ = [
        *_OUTPUT_DESC_FIELDS,
        ("BitsPerColor", wintypes.UINT),
        ("ColorSpace", wintypes.UINT),
        ("RedPrimary", ctypes.c_float * 2),
        ("GreenPrimary", ctypes.c_float * 2),
        ("BluePrimary", ctypes.c_float * 2),
        ("WhitePoint", ctypes.c_float * 2),
        ("MinLuminance", ctypes.c_float),
        ("MaxLuminance", ctypes.c_float),
        ("MaxFullFrameLuminance", ctypes.c_float),
    ]


def _create_factory() -> ctypes.c_void_p:
    dxgi = ctypes.WinDLL("dxgi")
    create = dxgi.CreateDXGIFactory1
    create.argtypes = [ctypes.POINTER(GUID), ctypes.POINTER(ctypes.c_void_p)]
    create.restype = ctypes.c_long
    factory = ctypes.c_void_p()
    iid = make_guid(_IID_IDXGIFactory1)
    hr = create(ctypes.byref(iid), ctypes.byref(factory))
    if _hresult_failed(hr) or not factory:
        raise OSError(f"CreateDXGIFactory1 failed (0x{hr & 0xFFFFFFFF:08X})")
    return factory


def _enum(obj: ctypes.c_void_p, index: int, position: int) -> ctypes.c_void_p | None:
    out = ctypes.c_void_p()
    hr = _com_call(obj, index, [wintypes.UINT, ctypes.POINTER(ctypes.c_void_p)], position, ctypes.byref(out))
    if (hr & 0xFFFFFFFF) == _DXGI_ERROR_NOT_FOUND:
        return None
    if _hresult_failed(hr):
        raise OSError(f"DXGI enumeration failed (0x{hr & 0xFFFFFFFF:08X})")
    return out


def _output_hdr(output: ctypes.c_void_p) -> tuple[bool, int | None]:
    output6 = ctypes.c_void_p()
    iid = make_guid(_IID_IDXGIOutput6)
    hr = _com_call(
        output,
        _QUERY_INTERFACE,
        [ctypes.POINTER(GUID), ctypes.POINTER(ctypes.c_void_p)],
        ctypes.byref(iid),
        ctypes.byref(output6),
    )
    if _hresult_failed(hr) or not output6:
        return False, None  # older Windows: no HDR information
    try:
        desc1 = DXGI_OUTPUT_DESC1()
        hr = _com_call(output6, _OUTPUT6_GET_DESC1, [ctypes.POINTER(DXGI_OUTPUT_DESC1)], ctypes.byref(desc1))
        if _hresult_failed(hr):
            return False, None
        return desc1.ColorSpace == _DXGI_COLOR_SPACE_RGB_FULL_G2084_NONE_P2020, int(desc1.BitsPerColor)
    finally:
        _release(output6)


def enumerate_dxgi() -> tuple[list[AdapterInfo], list[MonitorInfo]]:
    """All adapters and the monitors attached to them, in DXGI order (adapter 0 = default GPU)."""
    adapters: list[AdapterInfo] = []
    monitors: list[MonitorInfo] = []
    factory = _create_factory()
    try:
        adapter_index = 0
        while (adapter := _enum(factory, _FACTORY1_ENUM_ADAPTERS1, adapter_index)) is not None:
            try:
                desc = DXGI_ADAPTER_DESC1()
                hr = _com_call(adapter, _ADAPTER1_GET_DESC1, [ctypes.POINTER(DXGI_ADAPTER_DESC1)], ctypes.byref(desc))
                if _hresult_failed(hr):
                    raise OSError(f"IDXGIAdapter1::GetDesc1 failed (0x{hr & 0xFFFFFFFF:08X})")
                info = AdapterInfo(
                    index=adapter_index,
                    name=desc.Description,
                    vendor_id=int(desc.VendorId),
                    dedicated_vram=int(desc.DedicatedVideoMemory),
                    software=bool(desc.Flags & _DXGI_ADAPTER_FLAG_SOFTWARE),
                )
                adapters.append(info)
                output_index = 0
                while (output := _enum(adapter, _ADAPTER_ENUM_OUTPUTS, output_index)) is not None:
                    try:
                        odesc = DXGI_OUTPUT_DESC()
                        hr = _com_call(
                            output, _OUTPUT_GET_DESC, [ctypes.POINTER(DXGI_OUTPUT_DESC)], ctypes.byref(odesc)
                        )
                        if not _hresult_failed(hr) and odesc.AttachedToDesktop:
                            hdr, bits = _output_hdr(output)
                            rect = odesc.DesktopCoordinates
                            monitors.append(
                                MonitorInfo(
                                    index=len(monitors),
                                    adapter_index=adapter_index,
                                    output_index=output_index,
                                    device_name=odesc.DeviceName,
                                    adapter_name=info.name,
                                    vendor_id=info.vendor_id,
                                    left=rect.left,
                                    top=rect.top,
                                    right=rect.right,
                                    bottom=rect.bottom,
                                    rotation=int(odesc.Rotation),
                                    hdr=hdr,
                                    bits_per_color=bits,
                                    hmonitor=int(odesc.Monitor or 0),
                                )
                            )
                    finally:
                        _release(output)
                    output_index += 1
            finally:
                _release(adapter)
            adapter_index += 1
    finally:
        _release(factory)
    return adapters, monitors


def list_monitors() -> list[MonitorInfo]:
    try:
        return enumerate_dxgi()[1]
    except OSError as exc:
        log.warning("Could not list monitors: %s", exc)
        return []


def list_adapters() -> list[AdapterInfo]:
    try:
        return enumerate_dxgi()[0]
    except OSError as exc:
        log.warning("Could not list graphics adapters: %s", exc)
        return []


# --------------------------------------------------------------------------- Job Object

_JOB_OBJECT_EXTENDED_LIMIT_INFORMATION_CLASS = 9
_JOB_OBJECT_LIMIT_KILL_ON_JOB_CLOSE = 0x2000
_PROCESS_SET_QUOTA = 0x0100
_PROCESS_TERMINATE = 0x0001


class IO_COUNTERS(ctypes.Structure):
    _fields_ = [
        ("ReadOperationCount", ctypes.c_ulonglong),
        ("WriteOperationCount", ctypes.c_ulonglong),
        ("OtherOperationCount", ctypes.c_ulonglong),
        ("ReadTransferCount", ctypes.c_ulonglong),
        ("WriteTransferCount", ctypes.c_ulonglong),
        ("OtherTransferCount", ctypes.c_ulonglong),
    ]


class JOBOBJECT_BASIC_LIMIT_INFORMATION(ctypes.Structure):
    _fields_ = [
        ("PerProcessUserTimeLimit", ctypes.c_int64),
        ("PerJobUserTimeLimit", ctypes.c_int64),
        ("LimitFlags", wintypes.DWORD),
        ("MinimumWorkingSetSize", ctypes.c_size_t),
        ("MaximumWorkingSetSize", ctypes.c_size_t),
        ("ActiveProcessLimit", wintypes.DWORD),
        ("Affinity", ctypes.c_size_t),
        ("PriorityClass", wintypes.DWORD),
        ("SchedulingClass", wintypes.DWORD),
    ]


class JOBOBJECT_EXTENDED_LIMIT_INFORMATION(ctypes.Structure):
    _fields_ = [
        ("BasicLimitInformation", JOBOBJECT_BASIC_LIMIT_INFORMATION),
        ("IoInfo", IO_COUNTERS),
        ("ProcessMemoryLimit", ctypes.c_size_t),
        ("JobMemoryLimit", ctypes.c_size_t),
        ("PeakProcessMemoryUsed", ctypes.c_size_t),
        ("PeakJobMemoryUsed", ctypes.c_size_t),
    ]


_kernel32.CreateJobObjectW.argtypes = [ctypes.c_void_p, wintypes.LPCWSTR]
_kernel32.CreateJobObjectW.restype = wintypes.HANDLE
_kernel32.SetInformationJobObject.argtypes = [wintypes.HANDLE, ctypes.c_int, ctypes.c_void_p, wintypes.DWORD]
_kernel32.SetInformationJobObject.restype = wintypes.BOOL
_kernel32.AssignProcessToJobObject.argtypes = [wintypes.HANDLE, wintypes.HANDLE]
_kernel32.AssignProcessToJobObject.restype = wintypes.BOOL
_kernel32.OpenProcess.argtypes = [wintypes.DWORD, wintypes.BOOL, wintypes.DWORD]
_kernel32.OpenProcess.restype = wintypes.HANDLE
_kernel32.CloseHandle.argtypes = [wintypes.HANDLE]
_kernel32.CloseHandle.restype = wintypes.BOOL

_job_lock = threading.Lock()
_job_handle: int | None = None


def _kill_on_close_job() -> int | None:
    global _job_handle
    with _job_lock:
        if _job_handle is None:
            handle = _kernel32.CreateJobObjectW(None, None)
            if not handle:
                log.warning("CreateJobObjectW failed (error %d)", ctypes.get_last_error())
                return None
            info = JOBOBJECT_EXTENDED_LIMIT_INFORMATION()
            info.BasicLimitInformation.LimitFlags = _JOB_OBJECT_LIMIT_KILL_ON_JOB_CLOSE
            if not _kernel32.SetInformationJobObject(
                handle, _JOB_OBJECT_EXTENDED_LIMIT_INFORMATION_CLASS, ctypes.byref(info), ctypes.sizeof(info)
            ):
                log.warning("SetInformationJobObject failed (error %d)", ctypes.get_last_error())
                _kernel32.CloseHandle(handle)
                return None
            _job_handle = int(handle)  # intentionally never closed: closing it kills the children
        return _job_handle


def kill_with_jarvis(pid: int) -> bool:
    """Make Windows terminate process ``pid`` when Jarvis exits, even if Jarvis crashes."""
    job = _kill_on_close_job()
    if job is None:
        return False
    process = _kernel32.OpenProcess(_PROCESS_SET_QUOTA | _PROCESS_TERMINATE, False, pid)
    if not process:
        log.warning("OpenProcess(%d) failed (error %d)", pid, ctypes.get_last_error())
        return False
    try:
        if not _kernel32.AssignProcessToJobObject(job, process):
            log.warning("AssignProcessToJobObject failed (error %d)", ctypes.get_last_error())
            return False
        return True
    finally:
        _kernel32.CloseHandle(process)


# --------------------------------------------------------------------------- processes and windows

_PRIORITY_CLASSES = {
    "below_normal": psutil.BELOW_NORMAL_PRIORITY_CLASS,
    "normal": psutil.NORMAL_PRIORITY_CLASS,
    "above_normal": psutil.ABOVE_NORMAL_PRIORITY_CLASS,
    "high": psutil.HIGH_PRIORITY_CLASS,
}


def set_process_priority(priority: str, pid: int | None = None) -> bool:
    try:
        psutil.Process(pid).nice(_PRIORITY_CLASSES[priority])
        return True
    except (psutil.Error, KeyError, OSError) as exc:
        log.warning("Could not set priority %s: %s", priority, exc)
        return False


_user32.GetForegroundWindow.restype = wintypes.HWND
_user32.GetWindowThreadProcessId.argtypes = [wintypes.HWND, ctypes.POINTER(wintypes.DWORD)]
_user32.GetWindowThreadProcessId.restype = wintypes.DWORD
_user32.IsWindowVisible.argtypes = [wintypes.HWND]
_user32.IsWindowVisible.restype = wintypes.BOOL
_user32.GetWindowTextLengthW.argtypes = [wintypes.HWND]
_user32.GetWindowTextLengthW.restype = ctypes.c_int
_user32.GetWindowTextW.argtypes = [wintypes.HWND, wintypes.LPWSTR, ctypes.c_int]
_user32.GetWindowTextW.restype = ctypes.c_int
_user32.GetWindowLongW.argtypes = [wintypes.HWND, ctypes.c_int]
_user32.GetWindowLongW.restype = wintypes.LONG
_user32.GetWindowRect.argtypes = [wintypes.HWND, ctypes.POINTER(wintypes.RECT)]
_user32.GetWindowRect.restype = wintypes.BOOL

_GWL_EXSTYLE = -20
_WS_EX_TOOLWINDOW = 0x00000080
_DWMWA_CLOAKED = 14


def _pid_of(hwnd: int) -> int:
    pid = wintypes.DWORD()
    _user32.GetWindowThreadProcessId(hwnd, ctypes.byref(pid))
    return int(pid.value)


def _process_name(pid: int) -> str | None:
    try:
        return psutil.Process(pid).name()
    except (psutil.Error, OSError):
        return None


def foreground_process_name() -> str | None:
    """Executable name (e.g. ``cs2.exe``) of the window that has keyboard focus."""
    hwnd = _user32.GetForegroundWindow()
    if not hwnd:
        return None
    return _process_name(_pid_of(hwnd))


@functools.cache
def _dwmapi() -> Any:
    try:
        return ctypes.WinDLL("dwmapi")
    except OSError:
        return None


def _is_cloaked(hwnd: int) -> bool:
    dwmapi = _dwmapi()
    if dwmapi is None:
        return False
    cloaked = wintypes.DWORD()
    hr = dwmapi.DwmGetWindowAttribute(
        wintypes.HWND(hwnd), wintypes.DWORD(_DWMWA_CLOAKED), ctypes.byref(cloaked), ctypes.sizeof(cloaked)
    )
    return hr == 0 and bool(cloaked.value)


def list_windows() -> list[WindowInfo]:
    """Visible top-level windows with a title, front to back."""
    windows: list[WindowInfo] = []
    proc = ctypes.WINFUNCTYPE(wintypes.BOOL, wintypes.HWND, wintypes.LPARAM)

    def visit(hwnd: int, _lparam: int) -> bool:
        try:
            if not hwnd or not _user32.IsWindowVisible(hwnd):
                return True
            if _user32.GetWindowLongW(hwnd, _GWL_EXSTYLE) & _WS_EX_TOOLWINDOW:
                return True
            length = _user32.GetWindowTextLengthW(hwnd)
            if length <= 0 or _is_cloaked(hwnd):
                return True
            buffer = ctypes.create_unicode_buffer(length + 1)
            _user32.GetWindowTextW(hwnd, buffer, length + 1)
            rect = wintypes.RECT()
            _user32.GetWindowRect(hwnd, ctypes.byref(rect))
            pid = _pid_of(hwnd)
            windows.append(
                WindowInfo(
                    hwnd=int(hwnd),
                    title=buffer.value,
                    pid=pid,
                    exe=_process_name(pid),
                    left=rect.left,
                    top=rect.top,
                    right=rect.right,
                    bottom=rect.bottom,
                )
            )
        except Exception:  # never let an exception escape into the Windows callback
            log.debug("Skipping window %r", hwnd, exc_info=True)
        return True

    callback = proc(visit)
    _user32.EnumWindows(callback, 0)
    return windows


def find_window(title: str | None = None, exe: str | None = None) -> WindowInfo | None:
    """Frontmost window whose title contains ``title`` and/or whose executable is ``exe`` (case-insensitive)."""
    wanted_exe = exe.lower().removesuffix(".exe") if exe else None
    wanted_title = title.lower() if title else None
    for window in list_windows():
        if wanted_exe and (window.exe or "").lower().removesuffix(".exe") != wanted_exe:
            continue
        if wanted_title and wanted_title not in window.title.lower():
            continue
        if window.width > 0 and window.height > 0:
            return window
    return None


# --------------------------------------------------------------------------- shell

_FOLDERID_VIDEOS = "18989b1d-99b5-455b-841c-ab7c74e4ddfc"


def known_folder_videos() -> Path | None:
    """The user's Videos folder (follows OneDrive redirection and moved folders)."""
    guid = make_guid(_FOLDERID_VIDEOS)
    path_ptr = ctypes.c_void_p()
    get = _shell32.SHGetKnownFolderPath
    get.argtypes = [ctypes.POINTER(GUID), wintypes.DWORD, wintypes.HANDLE, ctypes.POINTER(ctypes.c_void_p)]
    get.restype = ctypes.c_long
    try:
        hr = get(ctypes.byref(guid), 0, None, ctypes.byref(path_ptr))
        if hr != 0 or not path_ptr.value:
            return None
        return Path(ctypes.wstring_at(path_ptr.value))
    except OSError:
        return None
    finally:
        if path_ptr.value:
            _ole32.CoTaskMemFree(path_ptr)


def enable_dpi_awareness() -> None:
    """Report real pixel sizes for windows and regions (Qt does this itself for the GUI)."""
    try:
        if _user32.SetProcessDpiAwarenessContext(ctypes.c_void_p(-4)):  # PER_MONITOR_AWARE_V2
            return
    except AttributeError:
        pass
    try:
        ctypes.WinDLL("shcore").SetProcessDpiAwareness(2)
    except (AttributeError, OSError):
        pass


def console_process_count() -> int:
    """How many processes share this console window (0 if there is none).

    1 means Windows opened the window for Jarvis alone (Start-menu shortcut, double-click) and closes it the
    moment Jarvis exits; inside a terminal the shell is attached too.
    """
    pids = (wintypes.DWORD * 8)()
    return int(_kernel32.GetConsoleProcessList(pids, len(pids)))


def is_elevated() -> bool:
    try:
        return bool(_shell32.IsUserAnAdmin())
    except (AttributeError, OSError):
        return False


_RUN_KEY = r"Software\Microsoft\Windows\CurrentVersion\Run"


def get_startup_command(name: str = "Jarvis") -> str | None:
    try:
        with winreg.OpenKey(winreg.HKEY_CURRENT_USER, _RUN_KEY) as key:
            value, _type = winreg.QueryValueEx(key, name)
            return str(value)
    except OSError:
        return None


def set_startup_command(command: str | None, name: str = "Jarvis") -> None:
    """Register ``command`` to run at sign-in (``None`` removes it)."""
    with winreg.OpenKey(winreg.HKEY_CURRENT_USER, _RUN_KEY, 0, winreg.KEY_SET_VALUE) as key:
        if command is None:
            try:
                winreg.DeleteValue(key, name)
            except FileNotFoundError:
                pass
        else:
            winreg.SetValueEx(key, name, 0, winreg.REG_SZ, command)


# --------------------------------------------------------------------------- keyboard

_INPUT_KEYBOARD = 1
_KEYEVENTF_EXTENDEDKEY = 0x0001
_KEYEVENTF_KEYUP = 0x0002
_EXTENDED_VKS = frozenset(
    {0x21, 0x22, 0x23, 0x24, 0x25, 0x26, 0x27, 0x28, 0x2D, 0x2E, 0x5B, 0x5C, 0x5D, 0x6F, 0x90, 0xA3, 0xA5}
)


class KEYBDINPUT(ctypes.Structure):
    _fields_ = [
        ("wVk", wintypes.WORD),
        ("wScan", wintypes.WORD),
        ("dwFlags", wintypes.DWORD),
        ("time", wintypes.DWORD),
        ("dwExtraInfo", ctypes.c_size_t),
    ]


class MOUSEINPUT(ctypes.Structure):
    _fields_ = [
        ("dx", wintypes.LONG),
        ("dy", wintypes.LONG),
        ("mouseData", wintypes.DWORD),
        ("dwFlags", wintypes.DWORD),
        ("time", wintypes.DWORD),
        ("dwExtraInfo", ctypes.c_size_t),
    ]


class _INPUT_UNION(ctypes.Union):
    _fields_ = [("mi", MOUSEINPUT), ("ki", KEYBDINPUT)]


class INPUT(ctypes.Structure):
    _fields_ = [("type", wintypes.DWORD), ("u", _INPUT_UNION)]


_user32.SendInput.argtypes = [wintypes.UINT, ctypes.POINTER(INPUT), ctypes.c_int]
_user32.SendInput.restype = wintypes.UINT
_user32.MapVirtualKeyW.argtypes = [wintypes.UINT, wintypes.UINT]
_user32.MapVirtualKeyW.restype = wintypes.UINT
_user32.GetAsyncKeyState.argtypes = [ctypes.c_int]
_user32.GetAsyncKeyState.restype = ctypes.c_short


def _key_input(vk: int, up: bool) -> INPUT:
    flags = _KEYEVENTF_KEYUP if up else 0
    if vk in _EXTENDED_VKS:
        flags |= _KEYEVENTF_EXTENDEDKEY
    event = INPUT(type=_INPUT_KEYBOARD)
    event.u.ki = KEYBDINPUT(wVk=vk, wScan=_user32.MapVirtualKeyW(vk, 0) & 0xFF, dwFlags=flags, time=0, dwExtraInfo=0)
    return event


def send_key_combo(vk: int, modifier_vks: list[int]) -> bool:
    """Press and release modifiers + key as if typed (used by self-tests to fire a registered hotkey)."""
    sequence = [*(_key_input(m, False) for m in modifier_vks), _key_input(vk, False), _key_input(vk, True)]
    sequence += [_key_input(m, True) for m in reversed(modifier_vks)]
    array = (INPUT * len(sequence))(*sequence)
    sent = _user32.SendInput(len(sequence), array, ctypes.sizeof(INPUT))
    if sent != len(sequence):
        log.warning("SendInput sent %d of %d events (error %d)", sent, len(sequence), ctypes.get_last_error())
        return False
    return True


def is_key_down(vk: int) -> bool:
    return bool(_user32.GetAsyncKeyState(vk) & 0x8000)


# --------------------------------------------------------------------------- timer resolution

_timer_lock = threading.Lock()
_timer_users = 0


def begin_timer_resolution() -> None:
    """Ask Windows for 1 ms timer resolution while recording (finer wall-clock stamps for 120/144 fps)."""
    global _timer_users
    with _timer_lock:
        if _timer_users == 0:
            try:
                ctypes.WinDLL("winmm").timeBeginPeriod(1)
            except (AttributeError, OSError):
                return
        _timer_users += 1


def end_timer_resolution() -> None:
    global _timer_users
    with _timer_lock:
        if _timer_users == 0:
            return
        _timer_users -= 1
        if _timer_users == 0:
            try:
                ctypes.WinDLL("winmm").timeEndPeriod(1)
            except (AttributeError, OSError):
                pass
