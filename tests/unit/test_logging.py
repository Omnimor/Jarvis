from __future__ import annotations

import logging
from collections.abc import Iterator
from pathlib import Path

import pytest

from jarvis.core.logging_setup import SHOWN_TO_USER, setup_logging


@pytest.fixture
def restore_root_logger() -> Iterator[None]:
    root = logging.getLogger()
    handlers, level = list(root.handlers), root.level
    yield
    for handler in list(root.handlers):
        if handler not in handlers:
            root.removeHandler(handler)
            handler.close()
    root.setLevel(level)


@pytest.mark.usefixtures("restore_root_logger")
def test_messages_shown_to_the_user_stay_off_the_console(tmp_path: Path, capsys: pytest.CaptureFixture[str]) -> None:
    log_file = setup_logging(tmp_path, "INFO", console=True, console_level="WARNING")
    log = logging.getLogger("jarvis.test")
    log.warning("printed once as a notice", extra=SHOWN_TO_USER)
    log.warning("only the console log shows this")
    log.info("file only")
    err = capsys.readouterr().err
    assert "only the console log shows this" in err
    assert "printed once as a notice" not in err and "file only" not in err
    assert log_file is not None
    for handler in logging.getLogger().handlers:
        handler.flush()
    text = log_file.read_text(encoding="utf-8")
    assert "printed once as a notice" in text and "file only" in text
