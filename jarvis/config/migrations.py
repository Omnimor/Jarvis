"""Upgrading settings files written by older versions of Jarvis.

When the schema changes incompatibly, bump ``CURRENT_SCHEMA_VERSION`` in ``schema.py`` and register a
function here that turns a version ``N`` document into a version ``N + 1`` document, e.g.::

    def _v1_to_v2(data: dict[str, Any]) -> dict[str, Any]:
        clip = data.setdefault("clip", {})
        if "length" in clip:                      # field renamed in v2
            clip["clip_seconds"] = clip.pop("length")
        return data

    MIGRATIONS[1] = _v1_to_v2

Migrations receive plain JSON data (not models) and must tolerate missing or odd values: whatever they
leave invalid is reset field-by-field by the store afterwards.
"""

from __future__ import annotations

import logging
from collections.abc import Callable, Mapping
from dataclasses import dataclass
from typing import Any

from jarvis.config.schema import CURRENT_SCHEMA_VERSION

log = logging.getLogger(__name__)

Migration = Callable[[dict[str, Any]], dict[str, Any]]

MIGRATIONS: dict[int, Migration] = {}


@dataclass(frozen=True)
class MigrationResult:
    data: dict[str, Any]
    from_version: int
    to_version: int
    newer_than_supported: bool = False

    @property
    def migrated(self) -> bool:
        return self.from_version != self.to_version


def file_version(data: Mapping[str, Any], current: int = CURRENT_SCHEMA_VERSION) -> int:
    """The ``schema_version`` stored in a settings document (files without one count as current)."""
    value = data.get("schema_version", current)
    if isinstance(value, bool) or not isinstance(value, int) or value < 0:
        log.warning("Ignoring invalid schema_version %r in settings file", value)
        return current
    return value


def migrate(
    data: dict[str, Any],
    *,
    migrations: Mapping[int, Migration] = MIGRATIONS,
    current: int = CURRENT_SCHEMA_VERSION,
) -> MigrationResult:
    """Apply the registered migrations in order until ``data`` is at version ``current``."""
    version = file_version(data, current)
    if version > current:
        # Written by a newer Jarvis: keep what this version understands (unknown fields are ignored).
        data = {**data, "schema_version": current}
        return MigrationResult(data, version, current, newer_than_supported=True)
    start = version
    while version < current:
        step = migrations.get(version)
        if step is None:
            raise KeyError(f"no settings migration registered from schema version {version}")
        log.info("Migrating settings from schema version %d to %d", version, version + 1)
        data = step(dict(data))
        version += 1
        data["schema_version"] = version
    return MigrationResult(data, start, version)
