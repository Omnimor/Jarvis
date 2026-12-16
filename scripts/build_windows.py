"""Build the Windows program and its setup program: dist/Jarvis-Setup-<version>.exe.

1. PyInstaller freezes Jarvis into one folder: build/windows/dist/jarvis/ (jarvis.exe plus _internal/).
2. The frozen jarvis.exe is run once (``jarvis version``) to prove it starts.
3. Inno Setup packs the folder into a setup program that installs for the current user.

Usage (Windows, from the repository root, after ``python -m pip install -e .[build]``):

    python scripts/build_windows.py                  # dist/Jarvis-Setup-<version>.exe
    python scripts/build_windows.py --no-installer   # only build/windows/dist/jarvis/

The setup program needs Inno Setup 6 (https://jrsoftware.org/isdl.php or ``winget install JRSoftware.InnoSetup``).
ISCC.exe is looked up on PATH and in Inno Setup's usual install folders; ``--iscc`` names it explicitly.
"""

from __future__ import annotations

import argparse
import json
import os
import re
import shutil
import subprocess
import sys
from pathlib import Path

ROOT = Path(__file__).resolve().parents[1]
PACKAGING = ROOT / "packaging" / "windows"


def read_version() -> str:
    text = (ROOT / "jarvis" / "__init__.py").read_text(encoding="utf-8")
    match = re.search(r'^__version__\s*=\s*"([^"]+)"', text, re.MULTILINE)
    if match is None:
        raise SystemExit("__version__ not found in jarvis/__init__.py")
    return match.group(1)


def numeric_version(version: str) -> tuple[int, int, int, int]:
    """``0.2.0rc1`` -> (0, 2, 0, 1): Windows version resources take four numbers."""
    numbers = [int(n) for n in re.findall(r"\d+", version)[:4]]
    numbers += [0] * (4 - len(numbers))
    return numbers[0], numbers[1], numbers[2], numbers[3]


def version_resource(version: str) -> str:
    """The Windows version resource of jarvis.exe (Properties > Details), in PyInstaller's format."""
    numbers = numeric_version(version)
    strings = {
        "CompanyName": "Jarvis",
        "FileDescription": "Jarvis instant replay clipper",
        "FileVersion": version,
        "InternalName": "jarvis",
        "OriginalFilename": "jarvis.exe",
        "ProductName": "Jarvis",
        "ProductVersion": version,
    }
    table = ",\n          ".join(f"StringStruct({key!r}, {value!r})" for key, value in strings.items())
    return f"""VSVersionInfo(
  ffi=FixedFileInfo(filevers={numbers}, prodvers={numbers}, mask=0x3F, flags=0x0, OS=0x40004,
                    fileType=0x1, subtype=0x0, date=(0, 0)),
  kids=[
    StringFileInfo([
      StringTable('040904B0', [
          {table}])]),
    VarFileInfo([VarStruct('Translation', [1033, 1200])]),
  ],
)
"""


def find_iscc(explicit: str | None) -> Path | None:
    candidates: list[Path] = []
    if explicit:
        candidates.append(Path(explicit))
    on_path = shutil.which("ISCC")
    if on_path:
        candidates.append(Path(on_path))
    for variable, below in (("ProgramFiles(x86)", ""), ("ProgramFiles", ""), ("LOCALAPPDATA", "Programs")):
        base = os.environ.get(variable)
        if base:
            candidates.append(Path(base) / below / "Inno Setup 6" / "ISCC.exe")
    return next((c for c in candidates if c.is_file()), None)


def run(argv: list[str | Path], env: dict[str, str] | None = None) -> None:
    args = [str(a) for a in argv]
    print("+", subprocess.list2cmdline(args), flush=True)
    subprocess.run(args, check=True, env=env)


def check_frozen(exe: Path, version: str) -> None:
    """Run the frozen program once: a missing module or DLL shows up here, not on the user's PC."""
    result = subprocess.run(
        [str(exe), "version"], stdin=subprocess.DEVNULL, capture_output=True, text=True, timeout=120, check=False
    )
    print(result.stdout.strip(), flush=True)
    try:
        reported = json.loads(result.stdout.strip().splitlines()[-1])["jarvis"]
    except (IndexError, KeyError, ValueError):
        reported = None
    if result.returncode != 0 or reported != version:
        print(result.stderr, file=sys.stderr)
        raise SystemExit(f"the frozen {exe.name} did not start properly (exit code {result.returncode})")


def write_github_outputs(**values: Path | str) -> None:
    target = os.environ.get("GITHUB_OUTPUT")
    if target:
        with open(target, "a", encoding="utf-8") as fh:
            fh.writelines(f"{key}={value}\n" for key, value in values.items())


def main() -> int:
    parser = argparse.ArgumentParser(description=__doc__, formatter_class=argparse.RawDescriptionHelpFormatter)
    parser.add_argument("--out", type=Path, default=ROOT / "dist", help="folder for the setup program (default: dist)")
    parser.add_argument("--work", type=Path, default=ROOT / "build" / "windows", help="PyInstaller work folder")
    parser.add_argument("--no-installer", action="store_true", help="only build the program folder")
    parser.add_argument("--iscc", help="path to Inno Setup's ISCC.exe")
    args = parser.parse_args()
    if sys.platform != "win32":
        print("The Windows program can only be built on Windows: PyInstaller does not cross-compile.")
        return 2

    version = read_version()
    work: Path = args.work.resolve()
    out: Path = args.out.resolve()
    work.mkdir(parents=True, exist_ok=True)
    out.mkdir(parents=True, exist_ok=True)
    version_file = work / "version_info.txt"
    version_file.write_text(version_resource(version), encoding="utf-8")

    print(f"Building Jarvis {version} for Windows", flush=True)
    run(
        [sys.executable, "-m", "PyInstaller", PACKAGING / "jarvis.spec", "--noconfirm", "--clean",
         "--distpath", work / "dist", "--workpath", work / "pyinstaller"],
        env={**os.environ, "JARVIS_VERSION_FILE": str(version_file)},
    )  # fmt: skip
    app_dir = work / "dist" / "jarvis"
    exe = app_dir / "jarvis.exe"
    check_frozen(exe, version)
    size_mb = sum(f.stat().st_size for f in app_dir.rglob("*") if f.is_file()) / 1e6
    print(f"Program folder: {app_dir} ({size_mb:.0f} MB)", flush=True)
    write_github_outputs(version=version, app_dir=app_dir)
    if args.no_installer:
        return 0

    iscc = find_iscc(args.iscc)
    if iscc is None:
        raise SystemExit("Inno Setup 6 was not found. Install it (winget install JRSoftware.InnoSetup) or pass --iscc.")
    numeric = ".".join(str(n) for n in numeric_version(version))
    run([iscc, "/Qp", f"/DAppVersion={version}", f"/DAppVersionNumeric={numeric}", f"/DSourceDir={app_dir}",
         f"/DOutputDir={out}", PACKAGING / "jarvis.iss"])  # fmt: skip
    setup = out / f"Jarvis-Setup-{version}.exe"
    if not setup.is_file():
        raise SystemExit(f"Inno Setup did not produce {setup}")
    print(f"Setup program: {setup} ({setup.stat().st_size / 1e6:.1f} MB)", flush=True)
    write_github_outputs(setup=setup)
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
