# PyInstaller spec for jarvis.exe: one folder (jarvis.exe plus _internal\), console program.
# Build it with scripts/build_windows.py, which writes the Windows version resource and passes its path in
# JARVIS_VERSION_FILE. PyInstaller provides Analysis, PYZ, EXE, COLLECT and SPECPATH.
#
# One folder rather than one file: a one-file program unpacks itself to %TEMP% on every start (slower, and
# antivirus programs flag that pattern more often). The setup program installs the folder.
import os
from pathlib import Path

ROOT = Path(SPECPATH).resolve().parents[1]

a = Analysis(
    [str(ROOT / "packaging" / "windows" / "entry.py")],
    pathex=[str(ROOT)],
    # Not used by Jarvis; keeps the folder smaller. pydantic's PyInstaller hook would otherwise pull in its mypy
    # plugin and, through it, mypy (installed for development). numpy returns when desktop audio needs it.
    excludes=[
        "tkinter", "_tkinter", "idlelib", "lib2to3", "ensurepip", "venv", "pydoc_data",
        "pydantic.mypy", "mypy", "numpy", "yaml", "pytest", "_pytest",
    ],
)
pyz = PYZ(a.pure)
exe = EXE(
    pyz,
    a.scripts,
    [],
    exclude_binaries=True,
    name="jarvis",
    console=True,
    upx=False,  # UPX-packed programs trigger more antivirus false alarms
    version=os.environ.get("JARVIS_VERSION_FILE") or None,
    icon=None,  # the Jarvis icon comes with phase 6
)
coll = COLLECT(exe, a.binaries, a.datas, strip=False, upx=False, name="jarvis")
