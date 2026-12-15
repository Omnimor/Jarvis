"""End-to-end recorder tests with FFmpeg's synthetic test source (no screen or GPU needed)."""

from __future__ import annotations

import json
import os
import shutil
import signal
import subprocess
import sys
import threading
import time
from collections.abc import Iterator
from dataclasses import dataclass, field
from pathlib import Path
from typing import Any

import pytest

from jarvis.config.schema import AppConfig
from jarvis.config.store import ConfigStore
from jarvis.core.clock import wall_time
from jarvis.core.controller import Controller
from jarvis.core.events import ClipFailed, ClipSaved, Event, EventBus, TriggerIgnored
from jarvis.core.paths import AppPaths
from jarvis.core.triggers import TriggerRequest, TriggerSource
from jarvis.recorder.capabilities import CapabilityProbe
from jarvis.recorder.exporter import Exporter
from jarvis.recorder.ffmpeg import FFmpegInfo, find_ffmpeg
from jarvis.recorder.replay_buffer import RecorderState, ReplayBuffer
from jarvis.recorder.scheduler import SaveScheduler

pytestmark = [
    pytest.mark.integration,
    pytest.mark.skipif(shutil.which("ffmpeg") is None or shutil.which("ffprobe") is None, reason="needs ffmpeg"),
]

FPS = 30
TEST_VIDEO: dict[str, Any] = {"capture_method": "test", "encoder": "x264", "fps": FPS, "keyframe_interval_s": 1.0}


def make_config(**sections: dict[str, Any]) -> AppConfig:
    data: dict[str, Any] = {"video": dict(TEST_VIDEO), "clip": {"cooldown_seconds": 0}}
    for name, values in sections.items():
        data.setdefault(name, {}).update(values)
    return AppConfig.model_validate(data)


@dataclass
class Collector:
    events: list[Event] = field(default_factory=list)
    changed: threading.Condition = field(default_factory=threading.Condition)

    def __call__(self, event: Event) -> None:
        with self.changed:
            self.events.append(event)
            self.changed.notify_all()

    def wait_for(self, kind: type[Event], count: int = 1, timeout: float = 40.0) -> list[Event]:
        deadline = time.monotonic() + timeout
        with self.changed:
            while True:
                found = [e for e in self.events if isinstance(e, kind)]
                if len(found) >= count:
                    return found
                failed = [e for e in self.events if isinstance(e, ClipFailed)]
                if kind is ClipSaved and failed:
                    raise AssertionError(f"clip failed: {failed[0]}")
                remaining = deadline - time.monotonic()
                if remaining <= 0:
                    raise AssertionError(f"timed out waiting for {count} {kind.__name__}; got {self.events}")
                self.changed.wait(remaining)


@dataclass
class Rig:
    paths: AppPaths
    info: FFmpegInfo
    probe: CapabilityProbe
    bus: EventBus
    events: Collector


@pytest.fixture
def rig(app_paths: AppPaths) -> Rig:
    info = find_ffmpeg(None, app_paths)
    bus = EventBus()
    events = Collector()
    bus.subscribe(Event, events)
    return Rig(app_paths, info, CapabilityProbe(info, app_paths.cache_dir / "caps.json"), bus, events)


@pytest.fixture
def recorder(rig: Rig) -> Iterator[tuple[ReplayBuffer, SaveScheduler]]:
    config = make_config()
    buffer = ReplayBuffer(
        ffmpeg=rig.info, probe=rig.probe, bus=rig.bus, buffer_dir=rig.paths.default_buffer_dir,
        logs_dir=rig.paths.logs_dir, video=config.video, buffer_seconds=8.0,
    )  # fmt: skip
    scheduler = SaveScheduler(buffer, Exporter(rig.info, rig.paths.work_dir, rig.paths.logs_dir), rig.bus)
    buffer.start()
    yield buffer, scheduler
    scheduler.shutdown(10)
    buffer.stop()


def wait_recording(buffer: ReplayBuffer, timeout: float = 20.0) -> None:
    deadline = time.monotonic() + timeout
    while buffer.state is not RecorderState.RECORDING:
        assert time.monotonic() < deadline, f"recorder did not start: {buffer.state} {buffer.state_detail}"
        time.sleep(0.1)


def ffprobe(path: Path) -> dict[str, Any]:
    out = subprocess.run(
        ["ffprobe", "-v", "error", "-select_streams", "v", "-count_packets",
         "-show_entries", "stream=codec_name,nb_read_packets,r_frame_rate:format=duration", "-of", "json", str(path)],
        capture_output=True, text=True, check=True,
    ).stdout  # fmt: skip
    packets = subprocess.run(
        ["ffprobe", "-v", "error", "-select_streams", "v",
         "-show_entries", "packet=flags", "-of", "csv=p=0", str(path)],
        capture_output=True, text=True, check=True,
    ).stdout.split()  # fmt: skip
    data: dict[str, Any] = json.loads(out)
    data["first_packet_flags"] = packets[0] if packets else ""
    return data


def test_clip_is_keyframe_aligned_and_covers_the_requested_window(
    rig: Rig, recorder: tuple[ReplayBuffer, SaveScheduler], tmp_path: Path
) -> None:
    buffer, scheduler = recorder
    wait_recording(buffer)
    time.sleep(6)
    # timestamps are on the wall clock: the newest finished segment ended about one segment ago
    latest = max(segments[-1].end for segments in buffer.segments_snapshot() if segments)
    assert wall_time() - 3.0 < latest <= wall_time() + 0.5
    triggered = wall_time()
    scheduler.submit(
        TriggerRequest(TriggerSource.CONSOLE, 4.0, triggered), config=make_config(), output_dir=tmp_path,
        game="Test Game", profile="Default",
    )  # fmt: skip
    saved = rig.events.wait_for(ClipSaved)[0]
    assert isinstance(saved, ClipSaved)
    assert saved.path.parent == tmp_path and saved.path.name.startswith("Test Game_")
    assert not saved.truncated
    info = ffprobe(saved.path)
    duration = float(info["format"]["duration"])
    assert 4.0 - 1e-3 <= duration <= 5.0 + 1 / FPS
    stream = info["streams"][0]
    assert stream["codec_name"] == "h264" and stream["r_frame_rate"] == f"{FPS}/1"
    assert abs(int(stream["nb_read_packets"]) - duration * FPS) <= 1
    assert info["first_packet_flags"].startswith("K")
    assert not list(tmp_path.glob("*.partial.*"))


def test_post_trigger_time_is_waited_for(
    rig: Rig, recorder: tuple[ReplayBuffer, SaveScheduler], tmp_path: Path
) -> None:
    buffer, scheduler = recorder
    wait_recording(buffer)
    time.sleep(3)
    config = make_config(clip={"post_trigger_seconds": 2.0})
    triggered = wall_time()
    scheduler.submit(
        TriggerRequest(TriggerSource.CONSOLE, 3.0, triggered), config=config, output_dir=tmp_path,
        game="Desktop", profile="Default",
    )  # fmt: skip
    saved = rig.events.wait_for(ClipSaved)[0]
    assert isinstance(saved, ClipSaved)
    assert wall_time() >= triggered + 2.0
    assert saved.duration >= 3.0 - 1e-3


def test_janitor_keeps_only_the_buffer_length(recorder: tuple[ReplayBuffer, SaveScheduler], rig: Rig) -> None:
    buffer, _ = recorder
    wait_recording(buffer)
    time.sleep(13)
    files = list(rig.paths.default_buffer_dir.rglob("*.ts"))
    # 8 s buffer of 1 s segments, plus the segment being written and one of slack
    assert 6 <= len(files) <= 11


def test_folders_with_quotes_percent_signs_and_backslashes(rig: Rig) -> None:
    """FFmpeg parses some paths (concat lists, segment patterns): odd folder names must still work."""
    odd = rig.paths.data_dir / ("50% O'Brien's clips & co" + ("" if sys.platform == "win32" else " back\\slash"))
    config = make_config()
    buffer = ReplayBuffer(
        ffmpeg=rig.info, probe=rig.probe, bus=rig.bus, buffer_dir=odd / "buffer",
        logs_dir=rig.paths.logs_dir, video=config.video, buffer_seconds=8.0,
    )  # fmt: skip
    scheduler = SaveScheduler(buffer, Exporter(rig.info, odd / "work", rig.paths.logs_dir), rig.bus)
    buffer.start()
    try:
        wait_recording(buffer)
        time.sleep(4)
        scheduler.submit(
            TriggerRequest(TriggerSource.CONSOLE, 2.0, wall_time()), config=config, output_dir=odd / "clips",
            game="Desktop", profile="Default",
        )  # fmt: skip
        saved = rig.events.wait_for(ClipSaved)[0]
        assert isinstance(saved, ClipSaved)
        assert saved.path.parent == odd / "clips" and saved.path.is_file()
    finally:
        scheduler.shutdown(10)
        buffer.stop()


def test_crashed_recorder_is_restarted(recorder: tuple[ReplayBuffer, SaveScheduler]) -> None:
    buffer, _ = recorder
    wait_recording(buffer)
    first_pid = buffer.recorder_pid()
    assert first_pid is not None
    os.kill(first_pid, signal.SIGKILL if hasattr(signal, "SIGKILL") else signal.SIGTERM)
    deadline = time.monotonic() + 20
    while not (buffer.recorder_pid() not in (None, first_pid) and buffer.state is RecorderState.RECORDING):
        assert time.monotonic() < deadline, f"no restart: {buffer.state} {buffer.state_detail}"
        time.sleep(0.2)


def test_exact_trim_reencodes_to_the_requested_length(
    rig: Rig, recorder: tuple[ReplayBuffer, SaveScheduler], tmp_path: Path
) -> None:
    buffer, scheduler = recorder
    wait_recording(buffer)
    time.sleep(5)
    config = make_config(clip={"exact_trim": True})
    scheduler.submit(
        TriggerRequest(TriggerSource.CONSOLE, 3.5, wall_time()), config=config, output_dir=tmp_path,
        game="Desktop", profile="Default",
    )  # fmt: skip
    saved = rig.events.wait_for(ClipSaved)[0]
    assert isinstance(saved, ClipSaved)
    info = ffprobe(saved.path)
    assert float(info["format"]["duration"]) == pytest.approx(3.5, abs=1.5 / FPS)
    assert info["first_packet_flags"].startswith("K")


def test_controller_cooldown_pause_and_settings_restart(rig: Rig, tmp_path: Path) -> None:
    store = ConfigStore(rig.paths.config_file)
    store.load()
    store.update_from_dict(
        {"video": TEST_VIDEO, "clip": {"cooldown_seconds": 30, "clip_seconds": 5, "output_dir": str(tmp_path)}}
    )
    controller = Controller(store, rig.paths, rig.bus, rig.info, rig.probe, enable_hotkeys=False)
    controller.start()
    try:
        wait_recording(controller.buffer)
        time.sleep(2)
        assert controller.trigger(TriggerSource.HOTKEY)
        assert not controller.trigger(TriggerSource.VOICE)  # inside the cooldown
        ignored = rig.events.wait_for(TriggerIgnored)[0]
        assert isinstance(ignored, TriggerIgnored) and "cooldown" in ignored.reason.lower()
        rig.events.wait_for(ClipSaved)

        assert controller.toggle_buffer() is True
        deadline = time.monotonic() + 10
        while controller.buffer.state is not RecorderState.PAUSED:
            assert time.monotonic() < deadline
            time.sleep(0.1)
        store.update_from_dict({"clip": {"cooldown_seconds": 0}})
        assert not controller.trigger(TriggerSource.HOTKEY)  # paused
        assert controller.toggle_buffer() is False

        # a video settings change restarts the recorder in a new session; clips keep working
        wait_recording(controller.buffer)
        old_pid = controller.buffer.recorder_pid()
        store.update_from_dict({"video": {"fps": 25}})
        deadline = time.monotonic() + 20
        while (
            controller.buffer.recorder_pid() in (None, old_pid)
            or controller.buffer.state is not RecorderState.RECORDING
        ):
            assert time.monotonic() < deadline, "recorder was not restarted"
            time.sleep(0.2)
        time.sleep(2)
        assert controller.trigger(TriggerSource.HOTKEY, 2)
        saved = rig.events.wait_for(ClipSaved, count=2)
        assert len(saved) == 2
        assert not [e for e in rig.events.events if isinstance(e, ClipFailed)]
    finally:
        controller.shutdown()
    assert not list(rig.paths.default_buffer_dir.glob("jarvis-session-*"))
