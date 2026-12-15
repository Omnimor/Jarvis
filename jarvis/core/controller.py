"""The application core: owns the recorder, the save scheduler and the hotkeys, and turns triggers into clips.

It has no GUI dependency: the CLI uses it directly and the tray app (phase 4) wraps it.
"""

from __future__ import annotations

import logging
import sys
import threading
from collections.abc import Callable
from pathlib import Path

from jarvis.clips.game_detect import detect_game
from jarvis.config.schema import AppConfig, effective_buffer_seconds
from jarvis.config.store import ConfigStore, changed_sections
from jarvis.core.clock import wall_time
from jarvis.core.errors import JarvisError
from jarvis.core.events import EventBus, Notice, Severity, TriggerIgnored
from jarvis.core.paths import AppPaths, default_clips_dir
from jarvis.core.triggers import TriggerGate, TriggerRequest, TriggerSource
from jarvis.hotkeys.manager import ACTION_LABELS, ApplyResult, HotkeyManager
from jarvis.platform import open_path
from jarvis.recorder.capabilities import CapabilityProbe
from jarvis.recorder.exporter import Exporter
from jarvis.recorder.ffmpeg import FFmpegInfo
from jarvis.recorder.replay_buffer import RecorderState, ReplayBuffer
from jarvis.recorder.scheduler import SaveScheduler

log = logging.getLogger(__name__)


def resolve_clips_dir(config: AppConfig) -> Path:
    return (config.clip.output_dir or default_clips_dir()).expanduser()


def resolve_buffer_dir(config: AppConfig, paths: AppPaths) -> Path:
    return (config.advanced.buffer_dir or paths.default_buffer_dir).expanduser()


class Controller:
    def __init__(
        self,
        store: ConfigStore,
        paths: AppPaths,
        bus: EventBus,
        ffmpeg: FFmpegInfo,
        probe: CapabilityProbe,
        *,
        enable_hotkeys: bool = True,
        hotkey_manager_factory: Callable[[Callable[[str], None], str], HotkeyManager] | None = None,
    ) -> None:
        self.store = store
        self.paths = paths
        self.bus = bus
        self.ffmpeg = ffmpeg
        self.probe = probe
        self._enable_hotkeys = enable_hotkeys
        self._hotkey_factory = hotkey_manager_factory or HotkeyManager
        config = store.config
        self.gate = TriggerGate(config.clip.cooldown_seconds)
        self.buffer = ReplayBuffer(
            ffmpeg=ffmpeg,
            probe=probe,
            bus=bus,
            buffer_dir=resolve_buffer_dir(config, paths),
            logs_dir=paths.logs_dir,
            video=config.video,
            buffer_seconds=effective_buffer_seconds(config),
            recorder_priority=config.advanced.recorder_priority.value,
        )
        self.scheduler = SaveScheduler(self.buffer, Exporter(ffmpeg, paths.work_dir, paths.logs_dir), bus)
        self.hotkeys: HotkeyManager | None = None
        self._unsubscribe: Callable[[], None] | None = None
        self._voice_enabled = config.voice.enabled
        self._lock = threading.Lock()
        self._started = False

    # ------------------------------------------------------------------ lifecycle

    def start(self) -> None:
        config = self.store.config
        if sys.platform == "win32":
            from jarvis.platform import win32

            win32.set_process_priority(config.advanced.jarvis_priority.value)
        self.buffer.start()
        if self._enable_hotkeys:
            self.hotkeys = self._hotkey_factory(self._on_hotkey, config.hotkeys.backend.value)
            try:
                self.hotkeys.start()
            except Exception as exc:
                log.exception("Hotkeys unavailable")
                self.bus.publish(Notice(Severity.ERROR, f"Global hotkeys could not be started: {exc}"))
            self.apply_hotkeys(config)
        self._unsubscribe = self.store.subscribe(self._on_config_changed)
        self._started = True

    def shutdown(self, clip_timeout: float = 20.0) -> None:
        if not self._started:
            return
        self._started = False
        if self._unsubscribe:
            self._unsubscribe()
        if self.hotkeys:
            self.hotkeys.stop()
        self.scheduler.shutdown(clip_timeout)
        self.buffer.stop()

    # ------------------------------------------------------------------ actions

    @property
    def clips_dir(self) -> Path:
        return resolve_clips_dir(self.store.config)

    @property
    def voice_enabled(self) -> bool:
        return self._voice_enabled

    def trigger(self, source: TriggerSource, clip_seconds: float | None = None, *, phrase: str | None = None) -> bool:
        """Save a clip of the last ``clip_seconds`` (default: the configured length). Returns False if ignored."""
        t_trigger = wall_time()
        config = self.store.config
        if not self.buffer.is_live():
            state = self.buffer.state
            reason = (
                "the replay buffer is paused" if state is RecorderState.PAUSED else f"the recorder is {state.value}"
            )
            self.bus.publish(TriggerIgnored(source.value, reason))
            return False
        decision = self.gate.try_accept()
        if not decision.accepted:
            self.bus.publish(TriggerIgnored(source.value, decision.reason))
            return False
        length = float(clip_seconds or config.clip.clip_seconds)
        try:
            self.scheduler.submit(
                TriggerRequest(source=source, clip_seconds=length, t_trigger=t_trigger, phrase=phrase),
                config=config,
                output_dir=self.clips_dir,
                game=detect_game(),
                profile="Default",
            )
        except JarvisError as exc:
            self.bus.publish(Notice(Severity.ERROR, exc.user_message))
            return False
        return True

    def toggle_buffer(self) -> bool:
        """Pause or resume recording; returns True if now paused."""
        paused = self.buffer.toggle_paused()
        self.bus.publish(Notice(Severity.INFO, "Replay buffer paused" if paused else "Replay buffer resumed"))
        return paused

    def toggle_voice(self) -> bool:
        with self._lock:
            self._voice_enabled = not self._voice_enabled
            enabled = self._voice_enabled
        self.bus.publish(
            Notice(Severity.INFO, f"Voice listening {'on' if enabled else 'off'} (voice triggers arrive in phase 3)")
        )
        return enabled

    def open_clips_folder(self) -> None:
        folder = self.clips_dir
        folder.mkdir(parents=True, exist_ok=True)
        open_path(folder)

    def apply_hotkeys(self, config: AppConfig) -> ApplyResult | None:
        if self.hotkeys is None:
            return None
        result = self.hotkeys.apply(config.hotkeys.bindings(), skip=frozenset({"push_to_listen"}))
        for action, problem in result.problems.items():
            self.bus.publish(Notice(Severity.WARNING, f"Hotkey for {ACTION_LABELS.get(action, action)}: {problem}"))
        for note in result.notes:
            self.bus.publish(Notice(Severity.INFO, note))
        return result

    def _on_hotkey(self, action: str) -> None:
        config = self.store.config
        if action == "save_clip":
            self.trigger(TriggerSource.HOTKEY)
        elif action == "save_clip_alt":
            self.trigger(TriggerSource.HOTKEY_ALT, config.hotkeys.alt_clip_seconds)
        elif action == "toggle_buffer":
            self.toggle_buffer()
        elif action == "toggle_voice":
            self.toggle_voice()
        elif action == "open_clips_folder":
            self.open_clips_folder()

    # ------------------------------------------------------------------ settings changes

    def _on_config_changed(self, old: AppConfig, new: AppConfig) -> None:
        sections = changed_sections(old, new)
        log.info("Settings changed: %s", ", ".join(sorted(sections)) or "(none)")
        if {"video", "clip", "hotkeys", "voice", "advanced"} & sections:
            self.buffer.update_settings(new.video, effective_buffer_seconds(new), new.advanced.recorder_priority.value)
        if "clip" in sections:
            self.gate.cooldown_s = new.clip.cooldown_seconds
        if "hotkeys" in sections:
            self.apply_hotkeys(new)
        if resolve_buffer_dir(old, self.paths) != resolve_buffer_dir(new, self.paths):
            self.bus.publish(Notice(Severity.INFO, "The new buffer folder is used after Jarvis restarts."))
