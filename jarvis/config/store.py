"""Loading and saving ``config.json`` without ever refusing to start.

* Missing file: defaults are used and written.
* Not valid JSON: the file is backed up as ``config.corrupt-<timestamp>.json`` and defaults are used.
* Some values invalid: only those values are reset to their defaults (the original file is backed up as
  ``config.invalid-<timestamp>.json``); every other setting is kept.
* Older schema version: migrated (backup ``config.v<N>-<timestamp>.json``).
* Saves are atomic, so a crash mid-save cannot corrupt the file.

Observers registered with :meth:`ConfigStore.subscribe` are called with ``(old, new)`` after every change.
"""

from __future__ import annotations

import json
import logging
import threading
from collections.abc import Callable, Mapping
from dataclasses import dataclass, field
from pathlib import Path
from typing import Any

from pydantic import ValidationError

from jarvis.config.migrations import migrate
from jarvis.config.schema import AppConfig
from jarvis.core.errors import ConfigError
from jarvis.core.fsutil import atomic_write_text, backup_copy, read_text

log = logging.getLogger(__name__)

Observer = Callable[[AppConfig, AppConfig], None]

_MAX_RECOVERY_STEPS = 500


@dataclass
class LoadReport:
    """What happened while loading the settings file (shown to the user when not clean)."""

    path: Path
    created: bool = False
    corrupt_reason: str | None = None
    corrupt_backup: Path | None = None
    reset_fields: list[str] = field(default_factory=list)
    invalid_backup: Path | None = None
    migrated_from: int | None = None
    newer_version: int | None = None
    version_backup: Path | None = None
    read_error: str | None = None
    write_error: str | None = None

    @property
    def clean(self) -> bool:
        return not self.warnings()

    def warnings(self) -> list[str]:
        messages: list[str] = []
        if self.read_error:
            messages.append(
                f"Could not read the settings file {self.path} ({self.read_error}). Default settings are "
                "used and changes will not be saved until Jarvis is restarted."
            )
        if self.corrupt_reason:
            where = f" A copy was saved as {self.corrupt_backup.name}." if self.corrupt_backup else ""
            messages.append(
                f"The settings file was damaged ({self.corrupt_reason}), so default settings are used.{where}"
            )
        if self.reset_fields:
            fields = ", ".join(self.reset_fields)
            where = f" The original file was saved as {self.invalid_backup.name}." if self.invalid_backup else ""
            messages.append(f"These settings were invalid and have been reset to their defaults: {fields}.{where}")
        if self.newer_version is not None:
            messages.append(
                f"The settings file was written by a newer version of Jarvis (settings version "
                f"{self.newer_version}). Settings this version does not know about were dropped"
                + (f"; a copy was saved as {self.version_backup.name}." if self.version_backup else ".")
            )
        if self.write_error:
            messages.append(f"Could not write the settings file: {self.write_error}")
        return messages


def format_loc(loc: tuple[int | str, ...]) -> str:
    """``("voice", "phrases", 0, "text")`` -> ``voice.phrases[0].text``."""
    out = ""
    for part in loc:
        if isinstance(part, int):
            out += f"[{part}]"
        else:
            out += f".{part}" if out else str(part)
    return out or "(all settings)"


def _report_name(loc: tuple[int | str, ...]) -> str:
    """Name a repaired value for the user; list entries are reported as their list (indices shift)."""
    for index, part in enumerate(loc):
        if isinstance(part, int):
            return format_loc(loc[:index])
    return format_loc(loc)


def _has_child(node: Any, part: int | str) -> bool:
    if isinstance(node, dict):
        return part in node
    return isinstance(node, list) and isinstance(part, int) and 0 <= part < len(node)


def _remove_at(data: Any, loc: tuple[int | str, ...]) -> tuple[int | str, ...] | None:
    """Delete the deepest existing element along ``loc``; return the location that was removed."""
    parent: Any = None
    key: int | str | None = None
    node: Any = data
    walked: list[int | str] = []
    for part in loc:
        if not _has_child(node, part):
            break
        parent, key, node = node, part, node[part]
        walked.append(part)
    if parent is None or key is None:
        return None
    if isinstance(parent, dict):
        del parent[key]
    elif isinstance(parent, list) and isinstance(key, int):
        parent.pop(key)
    else:  # pragma: no cover - defensive
        return None
    return tuple(walked)


def validate_with_recovery(data: dict[str, Any]) -> tuple[AppConfig, list[str]]:
    """Validate ``data``; drop each invalid value (so it falls back to its default) until it validates.

    Returns the config and the dotted names of the values that were reset (a list setting is named once,
    e.g. ``voice.phrases``, however many of its entries were dropped). ``data`` is modified.
    """
    reset: list[str] = []
    for _ in range(_MAX_RECOVERY_STEPS):
        try:
            return AppConfig.model_validate(data), reset
        except ValidationError as exc:
            removed = None
            for error in exc.errors():
                removed = _remove_at(data, tuple(error["loc"]))
                if removed is not None:
                    name = _report_name(removed)
                    if name not in reset:
                        reset.append(name)
                    break  # list indices shift after a removal: re-validate before the next one
            if removed is None:
                log.warning("Could not repair settings, using defaults: %s", exc)
                return AppConfig(), ["(all settings)"]
    log.warning("Giving up repairing settings after %d steps", _MAX_RECOVERY_STEPS)
    return AppConfig(), ["(all settings)"]


def config_to_json(config: AppConfig) -> str:
    return json.dumps(config.model_dump(mode="json"), indent=2, ensure_ascii=False) + "\n"


def deep_merge(base: Mapping[str, Any], patch: Mapping[str, Any]) -> dict[str, Any]:
    merged = dict(base)
    for key, value in patch.items():
        current = merged.get(key)
        if isinstance(value, Mapping) and isinstance(current, Mapping):
            merged[key] = deep_merge(current, value)
        else:
            merged[key] = value
    return merged


def changed_sections(old: AppConfig, new: AppConfig) -> frozenset[str]:
    """Top-level settings sections (``"clip"``, ``"video"``, ...) that differ between two configs."""
    return frozenset(name for name in AppConfig.model_fields if getattr(old, name) != getattr(new, name))


def describe_validation_error(exc: ValidationError) -> str:
    return "; ".join(f"{format_loc(tuple(e['loc']))}: {e['msg']}" for e in exc.errors())


def parse_cli_value(text: str) -> Any:
    """Value from ``jarvis config set key=value``: JSON when it parses (numbers, true, null, lists), else text."""
    try:
        return json.loads(text)
    except json.JSONDecodeError:
        return text


class ConfigStore:
    """Thread-safe owner of the current :class:`AppConfig` and its file."""

    def __init__(self, path: Path) -> None:
        self._path = path
        self._lock = threading.RLock()
        self._config = AppConfig()
        self._observers: list[Observer] = []
        self._writable = True

    @property
    def path(self) -> Path:
        return self._path

    @property
    def config(self) -> AppConfig:
        with self._lock:
            return self._config

    # ------------------------------------------------------------------ loading

    def load(self) -> LoadReport:
        report = LoadReport(path=self._path)
        with self._lock:
            config = self._load_locked(report)
        self._set(config, save=False)
        for message in report.warnings():
            log.warning("%s", message)
        return report

    def _load_locked(self, report: LoadReport) -> AppConfig:
        self._writable = True
        if not self._path.exists():
            report.created = True
            config = AppConfig()
            self._try_write(config, report)
            return config
        try:
            text = read_text(self._path)
        except UnicodeDecodeError:
            return self._corrupt(report, "it is not UTF-8 text")
        except OSError as exc:
            report.read_error = str(exc)
            self._writable = False
            return AppConfig()
        try:
            data = json.loads(text)
        except json.JSONDecodeError as exc:
            return self._corrupt(report, f"invalid JSON at line {exc.lineno}, column {exc.colno}")
        if not isinstance(data, dict):
            return self._corrupt(report, "it does not contain a JSON object")

        original_text = text
        rewrite = False
        try:
            migration = migrate(data)
            data = migration.data
            if migration.newer_than_supported:
                report.newer_version = migration.from_version
                report.version_backup = self._backup(f"v{migration.from_version}")
                rewrite = True
            elif migration.migrated:
                report.migrated_from = migration.from_version
                report.version_backup = self._backup(f"v{migration.from_version}")
                rewrite = True
        except Exception:
            log.exception("Settings migration failed; repairing the file field by field instead")
            rewrite = True

        config, reset = validate_with_recovery(data)
        if reset:
            report.reset_fields = reset
            report.invalid_backup = self._backup("invalid")
            rewrite = True
        if rewrite or config_to_json(config) != original_text:
            # Also normalizes formatting and fills in settings added since the file was written.
            self._try_write(config, report)
        return config

    def _corrupt(self, report: LoadReport, reason: str) -> AppConfig:
        report.corrupt_reason = reason
        report.corrupt_backup = self._backup("corrupt")
        config = AppConfig()
        self._try_write(config, report)
        return config

    def _backup(self, label: str) -> Path | None:
        try:
            return backup_copy(self._path, label)
        except OSError as exc:
            log.warning("Could not back up %s: %s", self._path, exc)
            return None

    def _try_write(self, config: AppConfig, report: LoadReport) -> None:
        try:
            atomic_write_text(self._path, config_to_json(config))
        except OSError as exc:
            report.write_error = str(exc)

    # ------------------------------------------------------------------ changing

    def save(self) -> None:
        with self._lock:
            if not self._writable:
                raise ConfigError(
                    f"Settings are not saved because {self._path} could not be read at startup.",
                    hint="Check that the file is not open in another program and restart Jarvis.",
                )
            try:
                atomic_write_text(self._path, config_to_json(self._config))
            except OSError as exc:
                raise ConfigError(f"Could not save settings to {self._path}: {exc}") from exc

    def replace(self, new: AppConfig, *, save: bool = True) -> AppConfig:
        """Make ``new`` the current config (saved and announced to observers if anything changed)."""
        return self._set(new, save=save)

    def update_from_dict(self, patch: Mapping[str, Any], *, save: bool = True) -> AppConfig:
        """Apply a partial, nested dict of changes. Invalid values raise :class:`ConfigError`; nothing changes."""
        with self._lock:
            merged = deep_merge(self._config.model_dump(mode="json"), patch)
            try:
                new = AppConfig.model_validate(merged)
            except ValidationError as exc:
                raise ConfigError(f"Invalid setting: {describe_validation_error(exc)}") from exc
        return self._set(new, save=save)

    def set_value(self, dotted_key: str, value: Any, *, save: bool = True) -> AppConfig:
        """``set_value("clip.clip_seconds", 45)``. Unknown keys raise :class:`ConfigError`."""
        parts = [p for p in dotted_key.split(".") if p]
        if not parts:
            raise ConfigError("Empty setting name")
        node: Any = self.config.model_dump(mode="json")
        for part in parts:
            if not isinstance(node, dict) or part not in node:
                raise ConfigError(f"Unknown setting: {dotted_key}", hint="See `jarvis config show` for names.")
            node = node[part]
        patch: dict[str, Any] = {parts[-1]: value}
        for part in reversed(parts[:-1]):
            patch = {part: patch}
        return self.update_from_dict(patch, save=save)

    def reset_to_defaults(self, *, save: bool = True) -> AppConfig:
        """Restore every setting to its default (the first-run wizard is not shown again)."""
        current = self.config
        return self._set(AppConfig(first_run_completed=current.first_run_completed), save=save)

    def _set(self, new: AppConfig, *, save: bool) -> AppConfig:
        with self._lock:
            old = self._config
            if new == old:
                return old
            self._config = new
            if save:
                self.save()
            observers = list(self._observers)
        for observer in observers:
            try:
                observer(old, new)
            except Exception:
                log.exception("Settings observer %r failed", observer)
        return new

    # ------------------------------------------------------------------ observers

    def subscribe(self, observer: Observer) -> Callable[[], None]:
        with self._lock:
            self._observers.append(observer)

        def unsubscribe() -> None:
            with self._lock:
                if observer in self._observers:
                    self._observers.remove(observer)

        return unsubscribe
