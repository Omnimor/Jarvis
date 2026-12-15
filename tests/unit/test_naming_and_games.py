from __future__ import annotations

from datetime import datetime
from pathlib import Path

import pytest

from jarvis.clips.game_detect import friendly_app_name
from jarvis.clips.naming import (
    NamingContext,
    partial_path,
    render_stem,
    sanitize_component,
    unique_path,
    validate_template,
)

WHEN = datetime(2026, 12, 15, 14, 3, 7)


def context(**overrides: object) -> NamingContext:
    values: dict[str, object] = {"game": "Valorant", "when": WHEN, "length_s": 30.4, "trigger": "hotkey"}
    values.update(overrides)
    return NamingContext(**values)  # type: ignore[arg-type]


def test_default_template() -> None:
    assert render_stem("{game}_{date}_{time}", context()) == "Valorant_2026-12-15_14-03-07"


def test_all_tokens() -> None:
    stem = render_stem("{game} {datetime} {length} {trigger} {profile} #{counter}", context(counter=3))
    assert stem == "Valorant 2026-12-15_14-03-07 30s hotkey Default #3"


@pytest.mark.parametrize("template", ["", "   ", "{unknown}", "{game:>10}", "{game!r}", "{"])
def test_invalid_templates(template: str) -> None:
    with pytest.raises(ValueError):
        validate_template(template)


def test_unsafe_characters_are_replaced() -> None:
    stem = render_stem("{game}", context(game='Half-Life: "Alyx" <VR>/\\|?*'))
    assert stem == "Half-Life_ _Alyx_ _VR" + "_" * 6


@pytest.mark.parametrize(
    ("raw", "expected"), [("CON", "_CON"), ("nul.txt", "_nul.txt"), ("name. ", "name"), ("a  b", "a b")]
)
def test_sanitize_component(raw: str, expected: str) -> None:
    assert sanitize_component(raw) == expected


def test_long_names_are_truncated() -> None:
    assert len(render_stem("{game}", context(game="x" * 500))) <= 150


def test_unique_path_skips_existing_and_partial_files(tmp_path: Path) -> None:
    first = unique_path(tmp_path, "clip", "mp4")
    assert first == tmp_path / "clip.mp4"
    first.write_bytes(b"x")
    partial_path(tmp_path / "clip (2).mp4").write_bytes(b"x")
    assert unique_path(tmp_path, "clip", ".mp4") == tmp_path / "clip (3).mp4"


@pytest.mark.parametrize(
    ("exe", "name"),
    [
        ("VALORANT-Win64-Shipping.exe", "Valorant"),
        ("cs2.exe", "Counter-Strike 2"),
        ("explorer.exe", "Desktop"),
        (None, "Desktop"),
        ("MyGame-Win64-Shipping.exe", "MyGame"),
        ("some_cool_game.exe", "Some Cool Game"),
        ("HollowKnight.exe", "HollowKnight"),
    ],
)
def test_friendly_app_names(exe: str | None, name: str) -> None:
    assert friendly_app_name(exe) == name
