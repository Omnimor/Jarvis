"""The settings schema.

Every field has a default (so a missing or partly broken file still yields a working config) and a
``description`` that the settings window shows as its tooltip. Models are frozen: change settings by
building a new config (see :meth:`jarvis.config.store.ConfigStore.update_from_dict`).
"""

from __future__ import annotations

import re
from enum import StrEnum
from pathlib import Path
from typing import Annotated

from pydantic import AfterValidator, BaseModel, ConfigDict, Field, field_validator

from jarvis.clips.naming import DEFAULT_TEMPLATE, validate_template
from jarvis.hotkeys.keys import normalize_hotkey

CURRENT_SCHEMA_VERSION = 1


class _Model(BaseModel):
    model_config = ConfigDict(extra="ignore", frozen=True, validate_default=True)


# --------------------------------------------------------------------------- enums


class Theme(StrEnum):
    SYSTEM = "system"
    LIGHT = "light"
    DARK = "dark"


class Container(StrEnum):
    MP4 = "mp4"
    MKV = "mkv"


class CaptureMode(StrEnum):
    MONITOR = "monitor"
    WINDOW = "window"
    REGION = "region"


class CaptureMethod(StrEnum):
    AUTO = "auto"
    DDAGRAB = "ddagrab"
    GFXCAPTURE = "gfxcapture"
    GDIGRAB = "gdigrab"
    X11GRAB = "x11grab"
    TEST = "test"


class EncoderChoice(StrEnum):
    AUTO = "auto"
    NVENC = "nvenc"
    AMF = "amf"
    QSV = "qsv"
    X264 = "x264"


class Codec(StrEnum):
    H264 = "h264"
    HEVC = "hevc"
    AV1 = "av1"


class RateControl(StrEnum):
    CQP = "cqp"
    CBR = "cbr"
    VBR = "vbr"


class AudioLayout(StrEnum):
    MIXED = "mixed"
    SEPARATE = "separate"
    MIXED_AND_SEPARATE = "mixed+separate"


class Priority(StrEnum):
    BELOW_NORMAL = "below_normal"
    NORMAL = "normal"
    ABOVE_NORMAL = "above_normal"
    HIGH = "high"


class LogLevel(StrEnum):
    DEBUG = "DEBUG"
    INFO = "INFO"
    WARNING = "WARNING"
    ERROR = "ERROR"


class Backend(StrEnum):
    BUILTIN = "builtin"
    OBS = "obs"


class HotkeyBackend(StrEnum):
    WIN32 = "win32"
    PYNPUT = "pynput"


class OverlayPosition(StrEnum):
    TOP_LEFT = "top-left"
    TOP_RIGHT = "top-right"
    BOTTOM_LEFT = "bottom-left"
    BOTTOM_RIGHT = "bottom-right"


# --------------------------------------------------------------------------- validators


def _hotkey_or_none(value: str | None) -> str | None:
    if value is None or not value.strip():
        return None
    return normalize_hotkey(value)


OptionalHotkey = Annotated[str | None, AfterValidator(_hotkey_or_none)]

_RESOLUTION = re.compile(r"^(native|(\d{2,5})x(\d{2,5}))$")
_WORD = re.compile(r"[a-z0-9']+")


def normalize_phrase(text: str) -> str:
    """Lower-case words only: ``"Jarvis, clip THAT!"`` -> ``"jarvis clip that"``."""
    return " ".join(_WORD.findall(text.lower()))


# --------------------------------------------------------------------------- sections


class GeneralSettings(_Model):
    launch_on_startup: bool = Field(False, description="Start Jarvis automatically when you sign in to Windows.")
    start_minimized: bool = Field(
        True, description="Start hidden in the system tray instead of opening the main window."
    )
    language: str = Field("en", description="Language of the user interface.")
    theme: Theme = Field(Theme.SYSTEM, description="Light or dark interface, or follow the Windows setting.")


class ClipSettings(_Model):
    clip_seconds: int = Field(30, ge=5, le=600, description="Length of a saved clip, in seconds (5–600).")
    post_trigger_seconds: float = Field(
        0.0,
        ge=0,
        le=60,
        description="Keep recording this many seconds after a trigger before saving, so the clip also "
        "shows what happened right after you pressed the hotkey or said the phrase.",
    )
    buffer_seconds: int | None = Field(
        None,
        ge=10,
        le=1800,
        description="How much recent gameplay the replay buffer keeps. Empty = automatic (the longest "
        "configured clip plus post-trigger time). It is never shorter than the longest clip.",
    )
    cooldown_seconds: float = Field(
        5.0,
        ge=0,
        le=120,
        description="Ignore new triggers for this long after a clip is triggered. Prevents duplicate "
        "clips when the hotkey and the voice phrase fire for the same moment.",
    )
    output_dir: Path | None = Field(
        None, description="Folder where clips are saved. Empty = your Videos folder\\Jarvis."
    )
    filename_template: str = Field(
        DEFAULT_TEMPLATE,
        description="Clip file name. Tokens: {game} {date} {time} {datetime} {length} {trigger} {profile} {counter}.",
    )
    container: Container = Field(
        Container.MP4,
        description="MP4 plays everywhere (Discord, browsers, phones). MKV survives crashes better.",
    )
    delete_after_days: int | None = Field(
        None,
        ge=1,
        le=3650,
        description="Automatically delete clips Jarvis saved that are older than this many days. "
        "Empty = never. Starred clips are kept.",
    )
    max_storage_gb: float | None = Field(
        None,
        ge=0.5,
        le=100_000,
        description="When Jarvis' clips use more than this many GB, delete the oldest ones. Empty = no limit.",
    )
    exact_trim: bool = Field(
        False,
        description="Re-encode saved clips so they start on the exact frame (slower saves, uses the GPU/CPU). "
        "Off: clips are copied without re-encoding and start at the nearest keyframe, so they can be up "
        "to one keyframe interval longer than requested.",
    )

    @field_validator("filename_template")
    @classmethod
    def _template(cls, value: str) -> str:
        return validate_template(value)


class Region(_Model):
    x: int = Field(0, description="Left edge, in pixels from the monitor's left edge.")
    y: int = Field(0, description="Top edge, in pixels from the monitor's top edge.")
    width: int = Field(1280, ge=16, le=16384, description="Width in pixels.")
    height: int = Field(720, ge=16, le=16384, description="Height in pixels.")


class CaptureTarget(_Model):
    mode: CaptureMode = Field(
        CaptureMode.MONITOR, description="Capture a whole monitor, one window, or a region of a monitor."
    )
    monitor: str | None = Field(
        None, description="Monitor to capture, e.g. \\\\.\\DISPLAY1. Empty = the primary monitor."
    )
    window_title: str | None = Field(
        None, description="Capture the window whose title contains this text (window mode)."
    )
    window_exe: str | None = Field(
        None, description="Capture the window of this program, e.g. VALORANT-Win64-Shipping.exe (window mode)."
    )
    region: Region = Field(default_factory=Region, description="Rectangle to capture (region mode).")


class VideoSettings(_Model):
    capture: CaptureTarget = Field(default_factory=CaptureTarget, description="What to record.")
    capture_method: CaptureMethod = Field(
        CaptureMethod.AUTO,
        description="Screen-capture API. Auto picks Desktop Duplication (fast, GPU) and falls back to GDI if it fails.",
    )
    resolution: str = Field(
        "native",
        description="Output resolution: 'native', or WIDTHxHEIGHT such as 1920x1080 to downscale.",
    )
    fps: int = Field(60, ge=1, le=360, description="Frames per second (30, 60, 120, 144 or custom).")
    encoder: EncoderChoice = Field(
        EncoderChoice.AUTO,
        description="Video encoder. Auto tries NVIDIA NVENC, AMD AMF, Intel Quick Sync, then x264 (CPU).",
    )
    codec: Codec = Field(
        Codec.H264,
        description="H.264 plays everywhere. HEVC/AV1 give smaller files at the same quality but are "
        "less widely supported (AV1 needs an RTX 40, RX 7000 or Arc GPU).",
    )
    rate_control: RateControl = Field(
        RateControl.VBR,
        description="VBR: variable bitrate up to a peak (good default). CBR: constant bitrate. "
        "CQP: constant quality, file size varies.",
    )
    bitrate_kbps: int = Field(
        40_000, ge=500, le=500_000, description="Target bitrate in kbit/s for VBR/CBR (40000 = 40 Mbps)."
    )
    max_bitrate_kbps: int | None = Field(
        None, ge=500, le=1_000_000, description="Peak bitrate for VBR in kbit/s. Empty = 1.5 x target."
    )
    quality: int = Field(
        23, ge=0, le=51, description="Quality for CQP (lower = better quality and bigger files; 18–28 typical)."
    )
    keyframe_interval_s: float = Field(
        1.0,
        ge=0.25,
        le=10,
        description="Seconds between keyframes. Clips can only start on a keyframe, so smaller values "
        "give more exact clip starts at a small cost in quality per bit.",
    )
    show_cursor: bool = Field(True, description="Draw the mouse cursor in the recording.")

    @field_validator("resolution")
    @classmethod
    def _resolution(cls, value: str) -> str:
        value = value.strip().lower().replace(" ", "")
        match = _RESOLUTION.match(value)
        if not match:
            raise ValueError("resolution must be 'native' or WIDTHxHEIGHT, e.g. 1920x1080")
        if match.group(2):
            width, height = int(match.group(2)), int(match.group(3))
            if not (64 <= width <= 16384 and 64 <= height <= 16384):
                raise ValueError("resolution out of range (64–16384 pixels)")
        return value


class AudioTrackSettings(_Model):
    enabled: bool = Field(True, description="Record this audio source.")
    device: str | None = Field(None, description="Audio device. Empty = the Windows default device.")
    volume: float = Field(1.0, ge=0.0, le=2.0, description="Volume of this track in saved clips (100% = 1.0).")
    offset_ms: int = Field(
        0,
        ge=-1000,
        le=1000,
        description="Shift this track relative to the video, in milliseconds (positive = later). "
        "`jarvis synctest` measures the right value.",
    )


class AudioSettings(_Model):
    desktop: AudioTrackSettings = Field(
        default_factory=AudioTrackSettings, description="Game and desktop sound (what you hear)."
    )
    mic: AudioTrackSettings = Field(default_factory=AudioTrackSettings, description="Your microphone.")
    layout: AudioLayout = Field(
        AudioLayout.MIXED_AND_SEPARATE,
        description="Mixed: one track. Separate: desktop and mic as two tracks. Mixed + separate: the mix "
        "first (what Discord/browsers play) plus both separately for editing.",
    )
    mic_noise_suppression: bool = Field(
        False, description="Reduce background noise on the microphone track of saved clips."
    )
    mute_trigger_phrase: bool = Field(
        True, description="Silence the voice trigger phrase in the microphone track of the saved clip."
    )


class HotkeySettings(_Model):
    backend: HotkeyBackend = Field(
        HotkeyBackend.WIN32,
        description="Win32: system hotkeys, no effect on other keypresses (recommended). pynput: keyboard "
        "hook, the game still receives the keys.",
    )
    save_clip: OptionalHotkey = Field("Alt+F8", description="Save the last clip-length seconds.")
    save_clip_alt: OptionalHotkey = Field("Alt+Shift+F8", description="Save a clip of the alternate length (below).")
    alt_clip_seconds: int = Field(
        60, ge=5, le=600, description="Length of clips saved with the alternate hotkey, in seconds."
    )
    toggle_buffer: OptionalHotkey = Field("Alt+Shift+F7", description="Pause or resume the replay buffer.")
    toggle_voice: OptionalHotkey = Field("Alt+F7", description="Turn voice listening on or off.")
    open_clips_folder: OptionalHotkey = Field(None, description="Open the clips folder.")
    push_to_listen: OptionalHotkey = Field(
        None, description="Hold this key to let Jarvis listen for the phrase (when push-to-listen is on)."
    )

    def bindings(self) -> dict[str, str | None]:
        return {
            "save_clip": self.save_clip,
            "save_clip_alt": self.save_clip_alt,
            "toggle_buffer": self.toggle_buffer,
            "toggle_voice": self.toggle_voice,
            "open_clips_folder": self.open_clips_folder,
            "push_to_listen": self.push_to_listen,
        }


class VoicePhrase(_Model):
    text: str = Field(description="Words to say, e.g. 'jarvis clip that'.")
    clip_seconds: int | None = Field(
        None, ge=5, le=600, description="Clip length for this phrase. Empty = the normal clip length."
    )

    @field_validator("text")
    @classmethod
    def _text(cls, value: str) -> str:
        normalized = normalize_phrase(value)
        if not normalized:
            raise ValueError("phrase is empty")
        if len(normalized.split()) > 12:
            raise ValueError("phrase is too long (max 12 words)")
        return normalized


class VoiceSettings(_Model):
    enabled: bool = Field(True, description="Listen for the trigger phrase(s).")
    mic_device: str | None = Field(
        None, description="Microphone for voice triggers. Empty = the same microphone as the recording."
    )
    phrases: tuple[VoicePhrase, ...] = Field(
        (VoicePhrase(text="jarvis clip that"),),
        description="Trigger phrases; each can have its own clip length.",
    )
    confidence_threshold: float = Field(
        0.6,
        ge=0.0,
        le=1.0,
        description="How sure the recogniser must be (0–1). Raise it if clips trigger by accident.",
    )
    whisper_verify: bool = Field(
        False,
        description="Double-check each detected phrase with Whisper before saving (fewer false triggers, "
        "adds about a second and some CPU).",
    )
    whisper_model: str = Field("tiny.en", description="Whisper model for verification (tiny.en or base.en).")
    push_to_listen: bool = Field(False, description="Only listen while the push-to-listen hotkey is held down.")
    model: str = Field("vosk-model-small-en-us-0.15", description="Speech model (downloaded on first use).")
    model_path: Path | None = Field(None, description="Use a Vosk model from this folder instead.")


class NotificationSettings(_Model):
    sound: bool = Field(True, description="Play a sound when a clip is saved.")
    sound_name: str = Field("chime", description="Which sound to play.")
    sound_volume: float = Field(0.6, ge=0.0, le=1.0, description="Volume of the notification sound.")
    toast: bool = Field(True, description="Show a Windows notification when a clip is saved.")
    overlay: bool = Field(
        False,
        description="Show a small 'Clip saved' text over the game (borderless/windowed games only).",
    )
    overlay_position: OverlayPosition = Field(
        OverlayPosition.TOP_RIGHT, description="Corner of the screen for the overlay text."
    )
    tts: bool = Field(False, description="Say 'Clip saved' out loud.")
    tts_text: str = Field("Clip saved", description="What to say when a clip is saved.")


class ProfileOverrides(_Model):
    clip: ClipSettings | None = Field(None, description="Clip settings of this profile.")
    video: VideoSettings | None = Field(None, description="Video settings of this profile.")
    audio: AudioSettings | None = Field(None, description="Audio settings of this profile.")


class AutoSwitchRule(_Model):
    exe: str = Field(description="Program to watch for, e.g. cs2.exe.")
    profile: str = Field(description="Profile to use while that program runs.")


class ProfileSettings(_Model):
    profiles: dict[str, ProfileOverrides] = Field(default_factory=dict, description="Saved profiles.")
    auto_switch: tuple[AutoSwitchRule, ...] = Field(
        (), description="Switch profile automatically while one of these programs is running."
    )
    auto_switch_enabled: bool = Field(True, description="Enable automatic profile switching.")


class ObsSettings(_Model):
    host: str = Field("localhost", description="Computer running OBS.")
    port: int = Field(4455, ge=1, le=65535, description="obs-websocket port (OBS: Tools > WebSocket Server).")
    password: str = Field("", description="obs-websocket password (stored in plain text in config.json).")


class AdvancedSettings(_Model):
    backend: Backend = Field(
        Backend.BUILTIN,
        description="Built-in: Jarvis records with FFmpeg. OBS: Jarvis controls OBS' Replay Buffer instead.",
    )
    obs: ObsSettings = Field(default_factory=ObsSettings, description="OBS connection.")
    buffer_dir: Path | None = Field(
        None,
        description="Folder for the temporary replay buffer (a RAM disk works well). "
        "Empty = %LOCALAPPDATA%\\Jarvis\\buffer.",
    )
    jarvis_priority: Priority = Field(Priority.NORMAL, description="Windows priority of the Jarvis app.")
    recorder_priority: Priority = Field(
        Priority.ABOVE_NORMAL,
        description="Windows priority of the recorder. Above normal avoids dropped frames when a game "
        "uses all CPU cores.",
    )
    log_level: LogLevel = Field(LogLevel.INFO, description="How much detail goes into the log file.")
    ffmpeg_path: Path | None = Field(
        None, description="Use this ffmpeg.exe (or its folder). Empty = find it automatically."
    )


class AppConfig(_Model):
    schema_version: int = Field(CURRENT_SCHEMA_VERSION, description="Settings file format version.")
    first_run_completed: bool = Field(False, description="The first-run wizard has been completed.")
    general: GeneralSettings = Field(default_factory=GeneralSettings)
    clip: ClipSettings = Field(default_factory=ClipSettings)
    video: VideoSettings = Field(default_factory=VideoSettings)
    audio: AudioSettings = Field(default_factory=AudioSettings)
    hotkeys: HotkeySettings = Field(default_factory=HotkeySettings)
    voice: VoiceSettings = Field(default_factory=VoiceSettings)
    notifications: NotificationSettings = Field(default_factory=NotificationSettings)
    profiles: ProfileSettings = Field(default_factory=ProfileSettings)
    advanced: AdvancedSettings = Field(default_factory=AdvancedSettings)


# --------------------------------------------------------------------------- derived values

BUFFER_MARGIN_S = 3.0


def longest_clip_seconds(config: AppConfig) -> float:
    lengths: list[float] = [config.clip.clip_seconds]
    if config.hotkeys.save_clip_alt:
        lengths.append(config.hotkeys.alt_clip_seconds)
    lengths.extend(p.clip_seconds for p in config.voice.phrases if p.clip_seconds)
    return max(lengths)


def effective_buffer_seconds(config: AppConfig) -> float:
    """Seconds of video the buffer must keep: never shorter than the longest clip plus post-trigger time."""
    required = (
        longest_clip_seconds(config)
        + config.clip.post_trigger_seconds
        + config.video.keyframe_interval_s
        + BUFFER_MARGIN_S
    )
    if config.clip.buffer_seconds is None:
        return required
    return max(float(config.clip.buffer_seconds), required)
