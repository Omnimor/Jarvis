"""Task runner for Jarvis (the Python equivalent of a Gradle build script).

Usage:
    nox -s lint          # ruff
    nox -s typecheck     # mypy --strict
    nox -s tests         # unit tests (fast, no FFmpeg needed)
    nox -s e2e           # integration tests: real FFmpeg recordings with a synthetic source
    nox -s ci            # everything above in one virtualenv (what GitHub Actions runs)
    nox -s build         # Windows only: jarvis.exe and dist/Jarvis-Setup-<version>.exe (needs Inno Setup 6)

Pass extra pytest arguments after `--`, e.g. `nox -s tests -- -k segments`.
"""

from __future__ import annotations

import nox

nox.options.sessions = ["lint", "typecheck", "tests"]
nox.options.reuse_venv = "yes"

PYTHON = ["3.13", "3.12", "3.11"]


def _install(session: nox.Session) -> None:
    session.install("-e", ".[dev]")


@nox.session(python=False)
def lint(session: nox.Session) -> None:
    """Static style/bug checks."""
    session.run("ruff", "check", "jarvis", "tests", "scripts", "packaging", "noxfile.py")
    session.run("ruff", "format", "--check", "jarvis", "tests", "scripts", "packaging", "noxfile.py")


@nox.session(python=False)
def typecheck(session: nox.Session) -> None:
    """mypy in strict mode."""
    session.run("mypy")


@nox.session(python=False)
def tests(session: nox.Session) -> None:
    """Unit tests only (no FFmpeg recordings)."""
    session.run("pytest", "-m", "not integration", *session.posargs)


@nox.session(python=False)
def e2e(session: nox.Session) -> None:
    """Integration tests that record with FFmpeg using a synthetic test source."""
    session.run("pytest", "-m", "integration", *session.posargs)


@nox.session(python=PYTHON[0])
def ci(session: nox.Session) -> None:
    """Fresh virtualenv: lint + typecheck + all tests (used by CI)."""
    _install(session)
    session.run("ruff", "check", "jarvis", "tests", "scripts", "packaging", "noxfile.py")
    session.run("ruff", "format", "--check", "jarvis", "tests", "scripts", "packaging", "noxfile.py")
    session.run("mypy")
    session.run("pytest", "--junitxml=test-results/junit.xml", *session.posargs)


@nox.session(python=False)
def build(session: nox.Session) -> None:
    """Windows only: jarvis.exe and the setup program dist/Jarvis-Setup-<version>.exe (needs Inno Setup 6)."""
    session.run("python", "scripts/build_windows.py", *session.posargs)
