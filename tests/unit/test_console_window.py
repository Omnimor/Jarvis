"""The console window of the installed app: started from a shortcut, Jarvis owns its window."""

from __future__ import annotations

import pytest

from jarvis import cli


@pytest.mark.parametrize(
    ("command", "code", "interrupted", "expected"),
    [
        ("record", 0, False, False),  # the user quit the recorder: just close
        ("record", 1, False, True),  # an error: keep it readable
        ("record", 1, True, False),  # Ctrl+C: the user asked to stop
        ("selftest", 0, False, True),  # a report to read
        ("devices", 0, False, True),
        ("version", 0, False, True),
        ("ffmpeg check", 0, False, True),
        ("ffmpeg download", 0, False, False),  # the setup program runs this; close when done
        ("ffmpeg download", 1, False, True),
    ],
)
def test_keep_window_open(command: str, code: int, interrupted: bool, expected: bool) -> None:
    assert cli.keep_window_open(command, code, interrupted=interrupted) is expected


def test_no_command_in_own_window_starts_the_recorder(monkeypatch: pytest.MonkeyPatch) -> None:
    started: list[str] = []
    monkeypatch.setattr(cli, "owns_console_window", lambda: True)
    monkeypatch.setattr(cli, "cmd_record", lambda args: started.append(args.command) or 0)
    assert cli.main([]) == 0
    assert started == ["record"]


def test_no_command_in_a_terminal_is_a_usage_error(monkeypatch: pytest.MonkeyPatch) -> None:
    monkeypatch.setattr(cli, "owns_console_window", lambda: False)
    with pytest.raises(SystemExit) as exit_info:
        cli.main([])
    assert exit_info.value.code == 2


def test_report_waits_for_enter_in_own_window(monkeypatch: pytest.MonkeyPatch) -> None:
    prompts: list[str] = []
    monkeypatch.setattr(cli, "owns_console_window", lambda: True)
    monkeypatch.setattr("builtins.input", lambda prompt="": prompts.append(prompt) or "")
    assert cli.main(["version"]) == 0
    assert len(prompts) == 1 and "Press Enter" in prompts[0]


def test_not_owning_the_window_never_waits(monkeypatch: pytest.MonkeyPatch) -> None:
    monkeypatch.setattr(cli, "owns_console_window", lambda: False)
    monkeypatch.setattr("builtins.input", lambda prompt="": pytest.fail("must not wait for Enter"))
    assert cli.main(["version"]) == 0


def test_owns_console_window_is_false_off_windows_or_without_a_terminal() -> None:
    # pytest captures stdin, so this is never a console window of Jarvis' own.
    assert cli.owns_console_window() is False
