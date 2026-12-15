from __future__ import annotations

import json
from pathlib import Path
from typing import Any

import pytest
from pydantic import ValidationError

from jarvis.config.migrations import file_version, migrate
from jarvis.config.schema import (
    CURRENT_SCHEMA_VERSION,
    AppConfig,
    VoicePhrase,
    effective_buffer_seconds,
    longest_clip_seconds,
    normalize_phrase,
)
from jarvis.config.store import (
    ConfigStore,
    changed_sections,
    config_to_json,
    deep_merge,
    format_loc,
    parse_cli_value,
    validate_with_recovery,
)
from jarvis.core.errors import ConfigError


def write_json(path: Path, data: Any) -> None:
    path.parent.mkdir(parents=True, exist_ok=True)
    path.write_text(json.dumps(data), encoding="utf-8")


def defaults_dict() -> dict[str, Any]:
    return json.loads(config_to_json(AppConfig()))


# --------------------------------------------------------------------------- schema


def test_defaults_match_the_spec() -> None:
    config = AppConfig()
    assert config.schema_version == CURRENT_SCHEMA_VERSION
    assert config.clip.clip_seconds == 30
    assert config.clip.post_trigger_seconds == 0
    assert config.clip.filename_template == "{game}_{date}_{time}"
    assert config.voice.phrases[0].text == "jarvis clip that"
    assert config.hotkeys.save_clip == "Alt+F8"
    assert config.video.encoder.value == "auto"
    assert config.video.fps == 60


def test_buffer_is_never_shorter_than_the_longest_clip() -> None:
    config = AppConfig.model_validate(
        {
            "clip": {"clip_seconds": 30, "buffer_seconds": 10, "post_trigger_seconds": 5},
            "voice": {"phrases": [{"text": "jarvis clip the last minute", "clip_seconds": 120}]},
        }
    )
    assert longest_clip_seconds(config) == 120
    assert effective_buffer_seconds(config) >= 120 + 5
    big = AppConfig.model_validate({"clip": {"buffer_seconds": 900}})
    assert effective_buffer_seconds(big) == 900


@pytest.mark.parametrize(
    ("patch", "field"),
    [
        ({"clip": {"clip_seconds": 4}}, "clip_seconds"),
        ({"clip": {"clip_seconds": 601}}, "clip_seconds"),
        ({"clip": {"filename_template": "{nope}_{date}"}}, "filename_template"),
        ({"video": {"resolution": "big"}}, "resolution"),
        ({"hotkeys": {"save_clip": "Ctrl+Banana"}}, "save_clip"),
        ({"voice": {"phrases": [{"text": "  ...  "}]}}, "text"),
    ],
)
def test_invalid_values_are_rejected(patch: dict[str, Any], field: str) -> None:
    with pytest.raises(ValidationError) as info:
        AppConfig.model_validate(patch)
    assert field in str(info.value)


def test_values_are_normalized() -> None:
    config = AppConfig.model_validate(
        {
            "hotkeys": {"save_clip": "ctrl + alt + f8", "open_clips_folder": "  "},
            "video": {"resolution": " 1920X1080 "},
            "voice": {"phrases": [{"text": "Jarvis, CLIP that!"}]},
        }
    )
    assert config.hotkeys.save_clip == "Ctrl+Alt+F8"
    assert config.hotkeys.open_clips_folder is None
    assert config.video.resolution == "1920x1080"
    assert config.voice.phrases == (VoicePhrase(text="jarvis clip that"),)


def test_normalize_phrase() -> None:
    assert normalize_phrase("  Jarvis,   clip the LAST minute. ") == "jarvis clip the last minute"
    assert normalize_phrase("don't stop") == "don't stop"


def test_config_is_immutable() -> None:
    config = AppConfig()
    with pytest.raises(ValidationError):
        config.clip.clip_seconds = 10  # type: ignore[misc]


# --------------------------------------------------------------------------- recovery


def test_recovery_resets_only_invalid_fields() -> None:
    data = defaults_dict()
    data["clip"]["clip_seconds"] = 9999
    data["clip"]["cooldown_seconds"] = 12
    data["video"]["fps"] = "fast"
    data["video"]["bitrate_kbps"] = 25000
    data["hotkeys"]["save_clip"] = "Ctrl+Banana"
    config, reset = validate_with_recovery(data)
    assert reset == ["clip.clip_seconds", "video.fps", "hotkeys.save_clip"]
    assert config.clip.clip_seconds == 30
    assert config.clip.cooldown_seconds == 12  # kept
    assert config.video.fps == 60
    assert config.video.bitrate_kbps == 25000  # kept
    assert config.hotkeys.save_clip == "Alt+F8"


def test_recovery_drops_bad_list_entries_and_reports_the_list_once() -> None:
    data = defaults_dict()
    data["voice"]["phrases"] = [
        {"text": "!!!"},
        {"text": "jarvis clip the last minute", "clip_seconds": 60},
        {"no_text": True},
        {"text": "jarvis save", "clip_seconds": 3},
    ]
    config, reset = validate_with_recovery(data)
    assert reset == ["voice.phrases"]
    # unusable entries are dropped; an entry with only a bad length keeps its phrase with the default length
    assert [(p.text, p.clip_seconds) for p in config.voice.phrases] == [
        ("jarvis clip the last minute", 60),
        ("jarvis save", None),
    ]


def test_recovery_replaces_wrongly_typed_sections() -> None:
    data = defaults_dict()
    data["clip"] = "not a section"
    data["video"]["capture"] = [1, 2]
    config, reset = validate_with_recovery(data)
    assert set(reset) == {"clip", "video.capture"}
    assert config.clip == AppConfig().clip


def test_format_loc() -> None:
    assert format_loc(("voice", "phrases", 0, "text")) == "voice.phrases[0].text"
    assert format_loc(()) == "(all settings)"


# --------------------------------------------------------------------------- store: loading


def test_missing_file_creates_defaults(tmp_path: Path) -> None:
    path = tmp_path / "config.json"
    report = ConfigStore(path).load()
    assert report.created and report.clean
    assert json.loads(path.read_text(encoding="utf-8"))["clip"]["clip_seconds"] == 30


def test_corrupt_json_is_backed_up_and_defaults_used(tmp_path: Path) -> None:
    path = tmp_path / "config.json"
    path.write_text('{"clip": {"clip_seconds": 45,', encoding="utf-8")
    store = ConfigStore(path)
    report = store.load()
    assert report.corrupt_reason is not None and "line 1" in report.corrupt_reason
    assert report.corrupt_backup is not None
    assert report.corrupt_backup.read_text(encoding="utf-8").startswith('{"clip"')
    assert store.config == AppConfig()
    assert json.loads(path.read_text(encoding="utf-8"))["clip"]["clip_seconds"] == 30
    assert any("damaged" in w for w in report.warnings())


@pytest.mark.parametrize("content", [b"[1, 2, 3]", b"\xff\xfe\x00garbage", b"", b"null"])
def test_non_object_or_binary_files_are_treated_as_corrupt(tmp_path: Path, content: bytes) -> None:
    path = tmp_path / "config.json"
    path.write_bytes(content)
    store = ConfigStore(path)
    report = store.load()
    assert report.corrupt_reason is not None
    assert store.config == AppConfig()


def test_partly_invalid_file_keeps_good_values(tmp_path: Path) -> None:
    path = tmp_path / "config.json"
    data = defaults_dict()
    data["clip"]["clip_seconds"] = 45
    data["video"]["fps"] = -3
    write_json(path, data)
    store = ConfigStore(path)
    report = store.load()
    assert report.reset_fields == ["video.fps"]
    assert report.invalid_backup is not None and report.invalid_backup.exists()
    assert store.config.clip.clip_seconds == 45
    assert store.config.video.fps == 60
    # the repaired file was written back
    assert json.loads(path.read_text(encoding="utf-8"))["video"]["fps"] == 60


def test_partial_file_gets_missing_settings_filled_in(tmp_path: Path) -> None:
    path = tmp_path / "config.json"
    write_json(path, {"clip": {"clip_seconds": 90}, "unknown_section": {"x": 1}})
    store = ConfigStore(path)
    report = store.load()
    assert report.clean
    assert store.config.clip.clip_seconds == 90
    written = json.loads(path.read_text(encoding="utf-8"))
    assert "video" in written and "unknown_section" not in written


def test_utf8_bom_is_accepted(tmp_path: Path) -> None:
    path = tmp_path / "config.json"
    path.write_bytes(b"\xef\xbb\xbf" + json.dumps({"clip": {"clip_seconds": 20}}).encode())
    store = ConfigStore(path)
    assert store.load().clean
    assert store.config.clip.clip_seconds == 20


def test_newer_schema_version_is_loaded_best_effort(tmp_path: Path) -> None:
    path = tmp_path / "config.json"
    write_json(path, {"schema_version": CURRENT_SCHEMA_VERSION + 5, "clip": {"clip_seconds": 40}, "future": 1})
    store = ConfigStore(path)
    report = store.load()
    assert report.newer_version == CURRENT_SCHEMA_VERSION + 5
    assert report.version_backup is not None and report.version_backup.exists()
    assert store.config.clip.clip_seconds == 40
    assert store.config.schema_version == CURRENT_SCHEMA_VERSION


def test_unreadable_file_disables_saving(tmp_path: Path, monkeypatch: pytest.MonkeyPatch) -> None:
    path = tmp_path / "config.json"
    write_json(path, {"clip": {"clip_seconds": 40}})

    def deny(_path: Path) -> str:
        raise PermissionError("locked")

    monkeypatch.setattr("jarvis.config.store.read_text", deny)
    store = ConfigStore(path)
    report = store.load()
    assert report.read_error
    with pytest.raises(ConfigError):
        store.save()
    assert json.loads(path.read_text(encoding="utf-8")) == {"clip": {"clip_seconds": 40}}


# --------------------------------------------------------------------------- migrations


def test_migrations_run_in_order() -> None:
    calls: list[int] = []

    def step(version: int) -> Any:
        def run(data: dict[str, Any]) -> dict[str, Any]:
            calls.append(version)
            data[f"v{version}"] = True
            return data

        return run

    result = migrate({"schema_version": 1}, migrations={1: step(1), 2: step(2)}, current=3)
    assert calls == [1, 2]
    assert result.data["schema_version"] == 3
    assert result.migrated and result.from_version == 1


def test_migration_gap_raises() -> None:
    with pytest.raises(KeyError):
        migrate({"schema_version": 1}, migrations={}, current=2)


@pytest.mark.parametrize(("value", "expected"), [(None, 7), ("2", 7), (True, 7), (-1, 7), (3, 3)])
def test_file_version(value: Any, expected: int) -> None:
    data = {} if value is None else {"schema_version": value}
    assert file_version(data, current=7) == expected


# --------------------------------------------------------------------------- store: changing


def test_save_is_atomic_and_leaves_no_temp_files(tmp_path: Path) -> None:
    path = tmp_path / "cfg" / "config.json"
    store = ConfigStore(path)
    store.load()
    store.update_from_dict({"clip": {"clip_seconds": 15}})
    assert json.loads(path.read_text(encoding="utf-8"))["clip"]["clip_seconds"] == 15
    assert [p.name for p in path.parent.iterdir()] == ["config.json"]


def test_invalid_update_raises_and_changes_nothing(tmp_path: Path) -> None:
    store = ConfigStore(tmp_path / "config.json")
    store.load()
    before = store.config
    with pytest.raises(ConfigError, match=r"clip\.clip_seconds"):
        store.update_from_dict({"clip": {"clip_seconds": 2}})
    assert store.config is before


def test_set_value_and_unknown_keys(tmp_path: Path) -> None:
    store = ConfigStore(tmp_path / "config.json")
    store.load()
    store.set_value("video.fps", parse_cli_value("144"))
    store.set_value("clip.output_dir", parse_cli_value("D:/Clips"))
    assert store.config.video.fps == 144
    assert store.config.clip.output_dir == Path("D:/Clips")
    with pytest.raises(ConfigError, match="Unknown setting"):
        store.set_value("video.framerate", 60)


def test_observers_receive_old_and_new(tmp_path: Path) -> None:
    store = ConfigStore(tmp_path / "config.json")
    store.load()
    seen: list[tuple[int, int]] = []
    unsubscribe = store.subscribe(lambda old, new: seen.append((old.clip.clip_seconds, new.clip.clip_seconds)))
    store.update_from_dict({"clip": {"clip_seconds": 20}})
    store.update_from_dict({"clip": {"clip_seconds": 20}})  # no change, no notification
    unsubscribe()
    store.update_from_dict({"clip": {"clip_seconds": 25}})
    assert seen == [(30, 20)]


def test_failing_observer_does_not_break_saving(tmp_path: Path) -> None:
    store = ConfigStore(tmp_path / "config.json")
    store.load()

    def broken(_old: AppConfig, _new: AppConfig) -> None:
        raise RuntimeError("boom")

    store.subscribe(broken)
    store.update_from_dict({"video": {"fps": 30}})
    assert store.config.video.fps == 30


def test_reset_to_defaults_keeps_first_run_flag(tmp_path: Path) -> None:
    store = ConfigStore(tmp_path / "config.json")
    store.load()
    store.update_from_dict({"first_run_completed": True, "clip": {"clip_seconds": 99}})
    store.reset_to_defaults()
    assert store.config.clip.clip_seconds == 30
    assert store.config.first_run_completed is True


def test_changed_sections_and_deep_merge() -> None:
    old = AppConfig()
    new = old.model_copy(update={"video": old.video.model_copy(update={"fps": 30})})
    assert changed_sections(old, new) == {"video"}
    assert deep_merge({"a": {"b": 1, "c": 2}}, {"a": {"b": 5}, "d": 1}) == {"a": {"b": 5, "c": 2}, "d": 1}
